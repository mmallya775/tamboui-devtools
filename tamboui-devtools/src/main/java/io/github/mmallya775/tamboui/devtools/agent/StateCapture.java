package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.EnumValue;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Kind;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Node;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Ref;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Takes a {@link StateSnapshot} of everything reachable from some root objects, by reflection.
 * <p>
 * Application objects are copied field by field (static and {@code transient} fields are left
 * out). Lambdas and method references are entered through the values they captured. JDK
 * collections, arrays, records, enums, strings, boxed primitives and a few immutable JDK value
 * types are copied by content. Infrastructure is not entered: the terminal and the runner, threads,
 * executors, streams, locks, class loaders, references, other JDK internals, CSS and per-frame
 * registries of TamboUI, and DevTools itself. Those become {@link Kind#OPAQUE} nodes, which are
 * never restored.
 */
final class StateCapture {

    /** Graphs larger than this are not captured at all (restoring them would not be quick). */
    static final int MAX_NODES = 250_000;

    /**
     * States with more values than this in primitive arrays are not captured. Copying an array is
     * quick, but writing and restoring it take time per value, which the time budget doesn't see.
     */
    static final int MAX_PRIMITIVES = 1 << 22;

    /** The state is too large, or takes too long, to be captured. */
    static final class TooLarge extends RuntimeException {
        TooLarge(String message) {
            super(message);
        }
    }

    /** Class names (exact, or prefix when ending in '.') whose objects are infrastructure. */
    private static final List<String> EXCLUDED_NAMES = List.of(
            "dev.tamboui.tui.TuiRunner",
            "dev.tamboui.tui.InlineTuiRunner",
            "dev.tamboui.tui.RenderClock",
            "dev.tamboui.tui.bindings.",
            "dev.tamboui.terminal.",
            "dev.tamboui.backend.",
            "dev.tamboui.buffer.",
            "dev.tamboui.css.",
            "dev.tamboui.tfx.",
            "dev.tamboui.style.DefaultStyledAreaRegistry",
            "dev.tamboui.style.NoopStyledAreaRegistry",
            "dev.tamboui.toolkit.element.ElementRegistry",
            "dev.tamboui.toolkit.element.DefaultRenderContext",
            "dev.tamboui.toolkit.event.EventRouter");

    /** Interfaces / classes whose instances are infrastructure, wherever they come from. */
    private static final List<Class<?>> EXCLUDED_TYPES = List.of(
            Thread.class,
            ThreadGroup.class,
            ClassLoader.class,
            Class.class,
            java.util.concurrent.Executor.class,
            java.util.concurrent.Future.class,
            java.util.concurrent.locks.Lock.class,
            java.util.concurrent.locks.ReadWriteLock.class,
            java.util.concurrent.locks.Condition.class,
            java.io.Closeable.class,
            java.lang.ref.Reference.class,
            java.util.WeakHashMap.class,
            Process.class,
            ProcessHandle.class,
            java.util.Timer.class,
            java.lang.reflect.AccessibleObject.class,
            java.lang.invoke.MethodHandle.class);

    /** Immutable JDK classes (outside java.time) copied as serialized values. */
    private static final Set<String> JDK_VALUES = Set.of(
            "java.math.BigDecimal",
            "java.math.BigInteger",
            "java.util.UUID",
            "java.util.Locale",
            "java.util.Currency",
            "java.util.Date",
            "java.util.BitSet",
            "java.net.URI",
            "java.io.File",
            "java.lang.StringBuilder",
            "java.lang.StringBuffer");

    /**
     * Whether a class may appear in the serialized bytes of a {@link Kind#VALUE} node: the value
     * classes themselves, and what their serial forms contain.
     */
    static boolean isValueClass(Class<?> type) {
        while (type.isArray()) {
            type = type.getComponentType();
        }
        if (type.isPrimitive()) {
            return true;
        }
        if (!isJdk(type)) {
            return false;
        }
        String name = type.getName();
        return name.startsWith("java.time.")
                || JDK_VALUES.contains(name)
                || name.equals("java.lang.Number")
                || name.equals("java.lang.Enum")
                || name.equals("java.lang.String");
    }

    private static final ClassValue<Kind> KINDS = new ClassValue<>() {
        @Override
        protected Kind computeValue(Class<?> type) {
            return classify(type);
        }
    };

    private static final ClassValue<Map<String, Field>> FIELDS = new ClassValue<>() {
        @Override
        protected Map<String, Field> computeValue(Class<?> type) {
            return fieldTable(type);
        }
    };

    final StateSnapshot snapshot = new StateSnapshot();

    /** The captured object of every node, by node id. */
    final List<Object> live = new ArrayList<>();

    private final IdentityHashMap<Object, Ref> ids = new IdentityHashMap<>();
    /** Objects of an earlier capture → their node id there, or null. */
    private final Map<Object, Integer> origins;

    private final ArrayDeque<Node> pending = new ArrayDeque<>();
    private final long deadline;
    private int visited;
    /** Values copied from primitive arrays so far. */
    private long primitives;

    private StateCapture(long budgetNanos, Map<Object, Integer> origins) {
        this.deadline = System.nanoTime() + budgetNanos;
        this.origins = origins;
    }

    /**
     * The objects of a capture, held weakly (they are not kept alive for it): a later capture of the
     * same objects records which node each of its nodes was in this one ({@link Node#origin}).
     */
    static final class Identities {
        private final List<java.lang.ref.WeakReference<Object>> objects;

        private Identities(List<Object> live) {
            objects = new ArrayList<>(live.size());
            for (Object o : live) {
                objects.add(new java.lang.ref.WeakReference<>(o));
            }
        }

        Map<Object, Integer> resolve() {
            Map<Object, Integer> map = new IdentityHashMap<>(objects.size());
            for (int i = 0; i < objects.size(); i++) {
                Object o = objects.get(i).get();
                if (o != null) {
                    map.putIfAbsent(o, i);
                }
            }
            return map;
        }
    }

    Identities identities() {
        return new Identities(live);
    }

    /**
     * Captures everything reachable from the roots.
     *
     * @throws TooLarge if the graph is larger than {@link #MAX_NODES}
     */
    static StateCapture capture(List<?> roots) {
        return capture(roots, Long.MAX_VALUE / 2);
    }

    /**
     * Captures everything reachable from the roots, giving up after the time budget.
     *
     * @throws TooLarge if the graph is larger than {@link #MAX_NODES}, or capturing it
     *     takes longer than the budget
     */
    static StateCapture capture(List<?> roots, long budgetNanos) {
        return capture(roots, budgetNanos, null);
    }

    /**
     * Captures everything reachable from the roots, giving up after the time budget, and records
     * which node of an earlier capture each object had.
     *
     * @param earlier the objects of the earlier capture, or null
     */
    static StateCapture capture(List<?> roots, long budgetNanos, Identities earlier) {
        StateCapture c = new StateCapture(budgetNanos, earlier == null ? null : earlier.resolve());
        for (Object root : roots) {
            c.snapshot.roots.add(c.value(root));
        }
        Node n;
        while ((n = c.pending.poll()) != null) {
            c.fill(n, c.live.get(n.id));
        }
        return c;
    }

    /** The field table used for both capture and restore, or null when the class can't be entered. */
    static Map<String, Field> fields(Class<?> type) {
        return FIELDS.get(type);
    }

    static Kind kindOf(Class<?> type) {
        return KINDS.get(type);
    }

    /** Host class name of a lambda class: {@code com.acme.App$$Lambda/0x...} → {@code com.acme.App}. */
    static String lambdaHost(Class<?> lambda) {
        String name = lambda.getName();
        int i = name.indexOf("$$Lambda");
        return i < 0 ? name : name.substring(0, i);
    }

    static boolean isLeaf(Object o) {
        return o == null
                || o instanceof String
                || o instanceof Integer
                || o instanceof Long
                || o instanceof Boolean
                || o instanceof Double
                || o instanceof Character
                || o instanceof Float
                || o instanceof Short
                || o instanceof Byte;
    }

    private Object value(Object o) {
        if ((visited++ & 0xFFF) == 0 && System.nanoTime() - deadline > 0) {
            throw new TooLarge("capturing the state took more than the time budget (" + snapshot.nodes.size()
                    + " objects and " + visited + " values so far)");
        }
        if (isLeaf(o)) {
            return o;
        }
        if (o instanceof Enum<?> e) {
            return new EnumValue(e.getDeclaringClass().getName(), e.name());
        }
        Ref ref = ids.get(o);
        if (ref != null) {
            return ref;
        }
        if (snapshot.nodes.size() >= MAX_NODES) {
            throw new TooLarge("state graph has more than " + MAX_NODES + " objects");
        }
        Class<?> type = o.getClass();
        Kind kind = kindOf(type);
        Node n = snapshot.newNode(kind, kind == Kind.LAMBDA ? lambdaHost(type) : type.getName());
        ref = new Ref(n.id);
        ids.put(o, ref);
        if (origins != null) {
            n.origin = origins.getOrDefault(o, -1);
        }
        live.add(o);
        if (kind != Kind.OPAQUE) {
            pending.add(n);
        }
        return ref;
    }

    private void fill(Node n, Object o) {
        try {
            switch (n.kind) {
                case OBJECT, RECORD, LAMBDA -> {
                    for (Map.Entry<String, Field> f : fields(o.getClass()).entrySet()) {
                        n.fields.put(f.getKey(), value(f.getValue().get(o)));
                    }
                }
                case ARRAY -> {
                    int len = Array.getLength(o);
                    if (o.getClass().getComponentType().isPrimitive()) {
                        primitives += len;
                        if (primitives > MAX_PRIMITIVES) {
                            throw new TooLarge(
                                    "primitive arrays hold more than " + MAX_PRIMITIVES + " values in total");
                        }
                        n.items = StateSnapshot.PrimitiveItems.copyOf(o);
                        return;
                    }
                    for (int i = 0; i < len; i++) {
                        n.items.add(value(Array.get(o, i)));
                    }
                }
                case LIST, SET -> {
                    markComparator(n, o);
                    markKeySetView(n, o);
                    for (Object item : ((Collection<?>) o).toArray()) {
                        n.items.add(value(item));
                    }
                }
                case MAP -> {
                    markComparator(n, o);
                    for (Map.Entry<?, ?> e : new ArrayList<>(((Map<?, ?>) o).entrySet())) {
                        n.items.add(value(e.getKey()));
                        n.items.add(value(e.getValue()));
                    }
                }
                case ATOMIC -> n.items.add(value(atomicGet(o)));
                case OPTIONAL -> ((Optional<?>) o).ifPresent(v -> n.items.add(value(v)));
                case VALUE -> n.bytes = serialize(o);
                case OPAQUE -> {}
            }
        } catch (TooLarge e) {
            throw e;
        } catch (Exception | LinkageError e) {
            // Changed concurrently, or not readable after all: never restore this one.
            n.kind = Kind.OPAQUE;
            n.fields.clear();
            n.items.clear();
            n.bytes = null;
        }
    }

    /** Field name marking a sorted collection with its own comparator, which can't be recreated. */
    static final String COMPARATOR = "comparator";

    /** Field name marking the {@code keySet()} of a concurrent map, see {@link #markKeySetView}. */
    static final String VIEW = "view";

    static final String CONCURRENT_SET = "java.util.concurrent.ConcurrentHashMap$KeySetView";

    /**
     * {@code ConcurrentHashMap.newKeySet()}, a set of its own, has the same class as the
     * {@code keySet()} of a map, which only shows that map: they are told apart by what they map
     * their elements to (true for all, in a set of its own).
     */
    private static void markKeySetView(Node n, Object set) {
        if (set instanceof ConcurrentHashMap.KeySetView<?, ?> keys
                && !(Boolean.TRUE.equals(keys.getMappedValue())
                        && keys.getMap().values().stream().allMatch(Boolean.TRUE::equals))) {
            n.fields.put(VIEW, Boolean.TRUE);
        }
    }

    private static void markComparator(Node n, Object collection) {
        Object comparator = switch (collection) {
            case java.util.SortedMap<?, ?> m -> m.comparator();
            case java.util.SortedSet<?> set -> set.comparator();
            case java.util.PriorityQueue<?> q -> q.comparator();
            case java.util.concurrent.PriorityBlockingQueue<?> q -> q.comparator();
            default -> null;
        };
        if (comparator != null) {
            n.fields.put(COMPARATOR, Boolean.TRUE);
        }
    }

    static Object atomicGet(Object o) {
        return switch (o) {
            case AtomicInteger a -> a.get();
            case AtomicLong a -> a.get();
            case AtomicBoolean a -> a.get();
            case AtomicReference<?> a -> a.get();
            default -> throw new IllegalArgumentException(o.getClass().getName());
        };
    }

    private static byte[] serialize(Object o) throws java.io.IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(o);
        }
        return bytes.toByteArray();
    }

    private static Kind classify(Class<?> type) {
        if (isExcluded(type)) {
            return Kind.OPAQUE;
        }
        if (type.isArray()) {
            return Kind.ARRAY;
        }
        if (type.isHidden()) {
            return type.getName().contains("$$Lambda") && fields(type) != null ? Kind.LAMBDA : Kind.OPAQUE;
        }
        if (Proxy.isProxyClass(type)) {
            return Kind.OPAQUE;
        }
        if (type == AtomicInteger.class
                || type == AtomicLong.class
                || type == AtomicBoolean.class
                || type == AtomicReference.class) {
            return Kind.ATOMIC;
        }
        if (type == Optional.class) {
            return Kind.OPTIONAL;
        }
        if (Map.class.isAssignableFrom(type)) {
            return Kind.MAP;
        }
        if (Set.class.isAssignableFrom(type)) {
            return Kind.SET;
        }
        if (Collection.class.isAssignableFrom(type)) {
            return Kind.LIST;
        }
        if (isJdk(type)) {
            boolean value = Serializable.class.isAssignableFrom(type)
                    && (type.getPackageName().startsWith("java.time") || JDK_VALUES.contains(type.getName()));
            return value ? Kind.VALUE : Kind.OPAQUE;
        }
        for (Class<?> s = type.getSuperclass(); s != null; s = s.getSuperclass()) {
            if (s != Object.class && s != Record.class && isJdk(s)) {
                return Kind.OPAQUE; // state partly inside JDK internals
            }
        }
        if (fields(type) == null) {
            return Kind.OPAQUE;
        }
        return type.isRecord() ? Kind.RECORD : Kind.OBJECT;
    }

    static boolean isJdk(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return loader == null || loader == ClassLoader.getPlatformClassLoader();
    }

    private static boolean isExcluded(Class<?> type) {
        Class<?> named = type.isArray() ? type.getComponentType() : type;
        String name = named.getName();
        if (isExcludedName(name)) {
            return true;
        }
        if (name.startsWith("io.github.mmallya775.tamboui.devtools.") && isOwn(named)) {
            return true; // DevTools itself, e.g. the status badge
        }
        for (Class<?> excluded : EXCLUDED_TYPES) {
            if (excluded.isAssignableFrom(type)) {
                return true;
            }
        }
        return false;
    }

    static boolean isExcludedName(String name) {
        for (String excluded : EXCLUDED_NAMES) {
            if (excluded.endsWith(".") ? name.startsWith(excluded) : name.equals(excluded)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOwn(Class<?> type) {
        try {
            var own = StateCapture.class.getProtectionDomain().getCodeSource();
            var other = type.getProtectionDomain().getCodeSource();
            return own == null || other == null || own.getLocation().equals(other.getLocation());
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static Map<String, Field> fieldTable(Class<?> type) {
        Map<String, Field> table = new LinkedHashMap<>();
        try {
            for (Class<?> c = type; c != null && c != Object.class && c != Record.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    int mod = f.getModifiers();
                    if (Modifier.isStatic(mod) || Modifier.isTransient(mod)) {
                        continue;
                    }
                    f.setAccessible(true);
                    String key = table.containsKey(f.getName()) ? c.getName() + "." + f.getName() : f.getName();
                    table.put(key, f);
                }
            }
        } catch (RuntimeException e) {
            return null; // InaccessibleObjectException: a class of a module that isn't open
        }
        return table;
    }
}
