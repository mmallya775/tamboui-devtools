package io.github.mmallya775.tamboui.devtools.agent;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

/**
 * A copy of an object graph that does not depend on the classes it was taken from: every object
 * becomes a {@link Node} holding class name and field values by name. It can be written to a file
 * in one JVM and compared with, or applied to, the objects of the next JVM after the classes
 * changed.
 * <p>
 * Values inside a snapshot are {@code null}, a boxed primitive, a {@link String}, an
 * {@link EnumValue} or a {@link Ref} to a node of the same snapshot. Shared references and cycles
 * are preserved through the node ids.
 */
final class StateSnapshot {

    /** How a node is represented. */
    enum Kind {
        /** Ordinary object: field name → value. */
        OBJECT,
        /** Record: component name → value (immutable, recreated through its canonical constructor). */
        RECORD,
        /** Lambda or method reference: captured values as fields {@code arg$1...}; type is the host class. */
        LAMBDA,
        /** {@link java.util.Collection} other than a set: items in iteration order. */
        LIST,
        /** {@link java.util.Set}: items in iteration order. */
        SET,
        /** {@link java.util.Map}: items are key, value, key, value... */
        MAP,
        /** Array: type is the array class name, items are the elements. */
        ARRAY,
        /** Immutable JDK value (java.time, BigDecimal...): Java-serialized bytes. */
        VALUE,
        /** AtomicInteger/Long/Boolean/Reference: one item. */
        ATOMIC,
        /** Optional: zero or one item. */
        OPTIONAL,
        /** Not captured (infrastructure, or not reachable by reflection). Never restored. */
        OPAQUE
    }

    /** An enum constant, by class and constant name. */
    record EnumValue(String type, String name) {}

    /** A reference to the node with this id. */
    record Ref(int id) {}

    static final class Node {
        final int id;
        Kind kind;
        String type;
        /**
         * In a capture taken when the run ends: the id of the node of the same object in the capture
         * taken when it started (the base), or -1.
         */
        int origin = -1;

        final Map<String, Object> fields = new LinkedHashMap<>();
        /** The items of a collection or array; a {@link PrimitiveItems} for a primitive array. */
        List<Object> items = new ArrayList<>();

        byte[] bytes;

        Node(int id, Kind kind, String type) {
            this.id = id;
            this.kind = kind;
            this.type = type;
        }

        @Override
        public String toString() {
            return kind + " " + type + "#" + id;
        }
    }

    /**
     * The values of a primitive array, seen as a list. They are kept in an array of the same type:
     * boxed, they would take many times the memory for as long as the app runs.
     */
    static final class PrimitiveItems extends AbstractList<Object> implements RandomAccess {
        private final Object array;

        private PrimitiveItems(Object array) {
            this.array = array;
        }

        /** A copy of the values of a primitive array. */
        static PrimitiveItems copyOf(Object array) {
            return new PrimitiveItems(copy(array, Array.getLength(array)));
        }

        private static Object copy(Object array, int length) {
            Object copy = Array.newInstance(array.getClass().getComponentType(), length);
            System.arraycopy(array, 0, copy, 0, Math.min(length, Array.getLength(array)));
            return copy;
        }

        @Override
        public Object get(int index) {
            return Array.get(array, index);
        }

        @Override
        public int size() {
            return Array.getLength(array);
        }

        /** Whether both hold the same values, as if compared one by one with {@code equals}. */
        boolean sameValues(PrimitiveItems other) {
            return Arrays.deepEquals(new Object[] {array}, new Object[] {other.array});
        }

        /** A new array with these values. */
        Object toPrimitiveArray() {
            return copy(array, size());
        }

        /** Writes the values into an array of the same type and length. */
        void copyInto(Object target) {
            System.arraycopy(array, 0, target, 0, size());
        }
    }

    /** The component type of a primitive array class name such as {@code [I}, or null. */
    private static Class<?> primitiveComponent(String arrayType) {
        return switch (arrayType) {
            case "[Z" -> boolean.class;
            case "[B" -> byte.class;
            case "[C" -> char.class;
            case "[S" -> short.class;
            case "[I" -> int.class;
            case "[J" -> long.class;
            case "[F" -> float.class;
            case "[D" -> double.class;
            default -> null;
        };
    }

    final List<Node> nodes = new ArrayList<>();
    final List<Object> roots = new ArrayList<>();

    Node node(Object ref) {
        return nodes.get(((Ref) ref).id());
    }

    Node newNode(Kind kind, String type) {
        Node n = new Node(nodes.size(), kind, type);
        nodes.add(n);
        return n;
    }

    // ---- binary form -------------------------------------------------------------------------

    private static final int T_NULL = 0;
    private static final int T_BOOLEAN = 1;
    private static final int T_CHAR = 2;
    private static final int T_BYTE = 3;
    private static final int T_SHORT = 4;
    private static final int T_INT = 5;
    private static final int T_LONG = 6;
    private static final int T_FLOAT = 7;
    private static final int T_DOUBLE = 8;
    private static final int T_STRING = 9;
    private static final int T_ENUM = 10;
    private static final int T_REF = 11;

    void write(DataOutputStream out) throws IOException {
        out.writeInt(nodes.size());
        for (Node n : nodes) {
            out.writeByte(n.kind.ordinal());
            writeString(out, n.type);
            out.writeInt(n.origin);
            out.writeInt(n.fields.size());
            for (Map.Entry<String, Object> e : n.fields.entrySet()) {
                writeString(out, e.getKey());
                writeValue(out, e.getValue());
            }
            out.writeInt(n.items.size());
            for (Object item : n.items) {
                writeValue(out, item);
            }
            if (n.bytes == null) {
                out.writeInt(-1);
            } else {
                out.writeInt(n.bytes.length);
                out.write(n.bytes);
            }
        }
        out.writeInt(roots.size());
        for (Object root : roots) {
            writeValue(out, root);
        }
    }

    static StateSnapshot read(DataInputStream in) throws IOException {
        StateSnapshot s = new StateSnapshot();
        int count = in.readInt();
        Kind[] kinds = Kind.values();
        for (int i = 0; i < count; i++) {
            int kind = in.readUnsignedByte();
            if (kind >= kinds.length) {
                throw new IOException("corrupt snapshot: kind " + kind);
            }
            Node n = s.newNode(kinds[kind], readString(in));
            n.origin = in.readInt();
            if (n.origin < -1) {
                throw new IOException("corrupt snapshot: origin " + n.origin);
            }
            int fields = in.readInt();
            for (int f = 0; f < fields; f++) {
                n.fields.put(readString(in), readValue(in));
            }
            int items = in.readInt();
            Class<?> component = n.kind == Kind.ARRAY ? primitiveComponent(n.type) : null;
            if (component != null) {
                n.items = readPrimitives(in, component, items);
            } else {
                for (int f = 0; f < items; f++) {
                    n.items.add(readValue(in));
                }
            }
            int len = in.readInt();
            if (len >= 0) {
                n.bytes = in.readNBytes(len);
            }
        }
        int roots = in.readInt();
        for (int i = 0; i < roots; i++) {
            s.roots.add(readValue(in));
        }
        for (Node n : s.nodes) {
            checkRefs(s, n.fields.values());
            if (!(n.items instanceof PrimitiveItems)) {
                checkRefs(s, n.items);
            }
        }
        checkRefs(s, s.roots);
        return s;
    }

    /** The array grows with the values read: a damaged length must not allocate gigabytes. */
    private static PrimitiveItems readPrimitives(DataInputStream in, Class<?> component, int length)
            throws IOException {
        if (length < 0) {
            throw new IOException("corrupt snapshot: array length " + length);
        }
        Object array = Array.newInstance(component, Math.min(length, 1 << 12));
        for (int i = 0; i < length; i++) {
            int capacity = Array.getLength(array);
            if (i == capacity) {
                array = PrimitiveItems.copy(array, (int) Math.min(length, 2L * capacity));
            }
            Object value = readValue(in);
            if (!StateMerger.assignable(component, value)) {
                throw new IOException("corrupt snapshot: " + component + " array with another value");
            }
            Array.set(array, i, value);
        }
        return new PrimitiveItems(array);
    }

    private static void checkRefs(StateSnapshot s, Iterable<Object> values) throws IOException {
        for (Object v : values) {
            if (v instanceof Ref r && (r.id() < 0 || r.id() >= s.nodes.size())) {
                throw new IOException("corrupt snapshot: dangling reference " + r.id());
            }
        }
    }

    private static void writeValue(DataOutputStream out, Object v) throws IOException {
        switch (v) {
            case null -> out.writeByte(T_NULL);
            case Boolean b -> {
                out.writeByte(T_BOOLEAN);
                out.writeBoolean(b);
            }
            case Character c -> {
                out.writeByte(T_CHAR);
                out.writeChar(c);
            }
            case Byte b -> {
                out.writeByte(T_BYTE);
                out.writeByte(b);
            }
            case Short sh -> {
                out.writeByte(T_SHORT);
                out.writeShort(sh);
            }
            case Integer i -> {
                out.writeByte(T_INT);
                out.writeInt(i);
            }
            case Long l -> {
                out.writeByte(T_LONG);
                out.writeLong(l);
            }
            case Float f -> {
                out.writeByte(T_FLOAT);
                out.writeFloat(f);
            }
            case Double d -> {
                out.writeByte(T_DOUBLE);
                out.writeDouble(d);
            }
            case String str -> {
                out.writeByte(T_STRING);
                writeString(out, str);
            }
            case EnumValue e -> {
                out.writeByte(T_ENUM);
                writeString(out, e.type());
                writeString(out, e.name());
            }
            case Ref r -> {
                out.writeByte(T_REF);
                out.writeInt(r.id());
            }
            default -> throw new IOException("not a snapshot value: " + v.getClass());
        }
    }

    private static Object readValue(DataInputStream in) throws IOException {
        int tag = in.readUnsignedByte();
        return switch (tag) {
            case T_NULL -> null;
            case T_BOOLEAN -> in.readBoolean();
            case T_CHAR -> in.readChar();
            case T_BYTE -> in.readByte();
            case T_SHORT -> in.readShort();
            case T_INT -> in.readInt();
            case T_LONG -> in.readLong();
            case T_FLOAT -> in.readFloat();
            case T_DOUBLE -> in.readDouble();
            case T_STRING -> readString(in);
            case T_ENUM -> new EnumValue(readString(in), readString(in));
            case T_REF -> new Ref(in.readInt());
            default -> throw new IOException("corrupt snapshot: tag " + tag);
        };
    }

    /** Unlike {@code writeUTF}, not limited to 64 KB. */
    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > (1 << 26)) {
            throw new IOException("corrupt snapshot: string length " + len);
        }
        return new String(in.readNBytes(len), StandardCharsets.UTF_8);
    }
}
