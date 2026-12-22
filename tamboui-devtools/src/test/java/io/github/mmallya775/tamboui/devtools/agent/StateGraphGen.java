package io.github.mmallya775.tamboui.devtools.agent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.Stack;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Seeded random object graphs for the state restore fuzz tests, and random runtime changes to them.
 * <p>
 * {@link #build} is deterministic: the same seed gives a graph of the same shape (the "code" of the
 * app), so a second call stands for the next run's fresh objects. {@link #mutate} then plays the
 * user: it changes fields, collections and arrays, makes objects shared, adds cycles.
 * <p>
 * In strict mode only things the restore can recreate are generated, so the restored graph must be
 * the same as the last one. Otherwise also things it must leave alone: instances of anonymous and
 * local classes, lambdas, threads, views, collections with a comparator, enum maps and sets.
 */
final class StateGraphGen {

    enum Color {
        RED,
        GREEN,
        BLUE {
            @Override
            public String toString() {
                return "blue"; // a constant with a body: its class is an anonymous subclass
            }
        }
    }

    record Pair(Object left, Object right) {}

    /** Hash-safe record: only leaves. */
    record Rec(int i, String s, Color c) {}

    /** Every app object carries an id, which tells objects apart where order doesn't. */
    static class Box {
        int id;
        Object a;
        Object b;
        Object c;
    }

    /** Shadowed, final, transient and static fields. */
    static class Sub extends Box {
        static Object STATIC = new Object();

        Object a; // shadows Box.a
        final Object fin;
        transient Object skipped = "transient";
        long n;

        Sub(Object fin) {
            this.fin = fin;
        }
    }

    static class Prims {
        int id;
        boolean z;
        byte b;
        short s;
        char ch;
        int i;
        long l;
        float f;
        double d;
        Integer bi;
        Long bl;
        Double bd;
        Character bc;
        Boolean bz;
    }

    /** Equal by its (mutable) name, ordered by it: what breaks hashed and sorted collections. */
    static final class Key implements Comparable<Key> {
        int id;
        String name;

        Key(int id, String name) {
            this.id = id;
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && k.name.equals(name);
        }

        @Override
        public int hashCode() {
            return name.hashCode();
        }

        @Override
        public int compareTo(Key o) {
            return name.compareTo(o.name);
        }

        @Override
        public String toString() {
            return "Key#" + id + "(" + name + ")";
        }
    }

    /** Typed fields: the restore checks the value against the field type. */
    static class Typed {
        int id;
        List<String> names = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        int[] grid = new int[3];
        long[][] matrix = new long[2][2];
        Color color = Color.RED;
        Optional<String> note = Optional.empty();
        final AtomicInteger clicks = new AtomicInteger();
        Rec rec = new Rec(0, "r", Color.GREEN);
    }

    interface Shape {
        int area();
    }

    final Random random;
    final boolean strict;
    /** Objects created so far, in creation order (deterministic): targets of aliasing and mutation. */
    final List<Object> pool = new ArrayList<>();

    final List<Key> keys = new ArrayList<>();
    private int ids;
    private int names;
    private int budget;

    StateGraphGen(long seed, boolean strict, int budget) {
        this.random = new Random(seed);
        this.strict = strict;
        this.budget = budget;
    }

    /** A root: a Box holding a random graph. */
    Box build() {
        Box root = box();
        root.a = value(0);
        root.b = value(0);
        root.c = value(0);
        Typed typed = new Typed();
        typed.id = ++ids;
        pool.add(typed);
        if (random.nextBoolean()) {
            root.c = typed;
        }
        return root;
    }

    private Box box() {
        Box b;
        if (random.nextInt(4) == 0) {
            b = new Sub(random.nextBoolean() ? leaf() : null);
        } else {
            b = new Box();
        }
        b.id = ++ids;
        pool.add(b);
        budget--;
        return b;
    }

    private boolean chance(int percent) {
        return random.nextInt(100) < percent;
    }

    private <T> T pick(List<T> list) {
        return list.get(random.nextInt(list.size()));
    }

    Object leaf() {
        return switch (random.nextInt(14)) {
            case 0 -> null;
            case 1 -> random.nextInt(100) - 50;
            case 2 -> random.nextLong();
            case 3 -> "s" + random.nextInt(1000);
            case 4 -> random.nextBoolean();
            case 5 -> (char) ('a' + random.nextInt(26));
            case 6 -> (byte) random.nextInt();
            case 7 -> (short) random.nextInt();
            case 8 -> random.nextFloat();
            case 9 -> random.nextBoolean() ? random.nextDouble() : Double.NaN;
            case 10 -> pick(Arrays.asList(Color.values()));
            case 11 -> "";
            case 12 -> "\u00e9\u4e2d\ud83d\ude00" + random.nextInt(9);
            default -> Integer.MIN_VALUE;
        };
    }

    /** Values safe in hashed and sorted collections of mixed content: no cycles through hashCode. */
    Object hashSafe() {
        return switch (random.nextInt(5)) {
            case 0 -> "h" + random.nextInt(50);
            case 1 -> random.nextInt(50);
            case 2 -> pick(Arrays.asList(Color.values()));
            case 3 -> new Rec(random.nextInt(9), "r" + random.nextInt(9), pick(Arrays.asList(Color.values())));
            default -> pool.isEmpty() || chance(50) ? box() : existingBox();
        };
    }

    private Object existingBox() {
        for (int tries = 0; tries < 5; tries++) {
            Object o = pick(pool);
            if (o instanceof Box) {
                return o;
            }
        }
        return box();
    }

    Key key() {
        if (!keys.isEmpty() && chance(30)) {
            return pick(keys);
        }
        Key k = new Key(++ids, "k" + names++);
        keys.add(k);
        pool.add(k);
        return k;
    }

    Object value(int depth) {
        if (budget <= 0 || depth > 5) {
            return leaf();
        }
        int choice = random.nextInt(strict ? 30 : 38);
        if (choice < 6) {
            return leaf();
        }
        if (choice < 8 && !pool.isEmpty()) {
            return pick(pool); // shared reference, maybe a cycle
        }
        budget--;
        Object v = switch (choice) {
            case 8, 9 -> {
                Box b = box();
                b.a = value(depth + 1);
                b.b = value(depth + 1);
                if (b instanceof Sub s) {
                    s.a = value(depth + 1);
                    s.n = random.nextLong();
                }
                yield b;
            }
            case 10 -> prims();
            case 11 -> new Pair(value(depth + 1), value(depth + 1));
            case 12 -> new Rec(random.nextInt(), "r" + random.nextInt(9), Color.BLUE);
            case 13 -> array(depth);
            case 14, 15 -> list(depth);
            case 16 -> set();
            case 17, 18 -> map(depth);
            case 19 -> sorted();
            case 20 -> immutable(depth);
            case 21 -> optionalOrAtomic(depth);
            case 22 -> jdkValue();
            case 23 -> key();
            case 24 -> {
                Typed t = new Typed();
                t.id = ++ids;
                yield t;
            }
            case 25 -> {
                Object[] a = new Object[random.nextInt(4)];
                for (int i = 0; i < a.length; i++) {
                    a[i] = value(depth + 1);
                }
                yield a;
            }
            case 26 -> {
                List<Object> self = new ArrayList<>();
                self.add(self);
                self.add(value(depth + 1));
                yield self;
            }
            case 27 -> new Box[] {box(), null};
            case 28 -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("self", m);
                yield m;
            }
            case 29 -> new LinkedList<>(List.of(hashSafe()));
            // ---- below: things the restore must leave alone or can only update in place
            case 30 -> anonymous(depth);
            case 31 -> local(depth);
            case 32 -> lambda(depth);
            case 33 -> new Thread(() -> {});
            case 34 -> view();
            case 35 -> withComparator();
            case 36 -> enumCollection(depth);
            default -> {
                IdentityHashMap<Object, Object> m = new IdentityHashMap<>();
                m.put("id" + random.nextInt(3), value(depth + 1));
                yield m;
            }
        };
        if (!strict || !builtAfterContents(v)) {
            pool.add(v);
        }
        return v;
    }

    /**
     * Objects that can only be created after their contents: a cycle back through them can't be
     * restored (a documented skip), so strict mode doesn't share them.
     */
    static boolean builtAfterContents(Object v) {
        if (v instanceof Record || v instanceof Optional) {
            return true;
        }
        String name = v == null ? "" : v.getClass().getName();
        return name.startsWith("java.util.ImmutableCollections")
                || name.startsWith("java.util.Collections$")
                || name.equals("java.util.Arrays$ArrayList");
    }

    private Prims prims() {
        Prims p = new Prims();
        p.id = ++ids;
        randomize(p);
        return p;
    }

    void randomize(Prims p) {
        p.z = random.nextBoolean();
        p.b = (byte) random.nextInt();
        p.s = (short) random.nextInt();
        p.ch = (char) random.nextInt(0x10000);
        p.i = random.nextInt();
        p.l = random.nextLong();
        p.f = random.nextBoolean() ? random.nextFloat() : Float.NaN;
        p.d = random.nextBoolean() ? -0.0 : random.nextDouble();
        p.bi = random.nextBoolean() ? null : random.nextInt();
        p.bl = random.nextBoolean() ? null : random.nextLong();
        p.bd = random.nextBoolean() ? null : random.nextDouble();
        p.bc = random.nextBoolean() ? null : (char) random.nextInt(128);
        p.bz = random.nextBoolean() ? null : random.nextBoolean();
    }

    private Object array(int depth) {
        int n = random.nextInt(4);
        return switch (random.nextInt(8)) {
            case 0 -> {
                int[] a = new int[n];
                for (int i = 0; i < n; i++) {
                    a[i] = random.nextInt();
                }
                yield a;
            }
            case 1 -> {
                long[][] a = new long[n][];
                for (int i = 0; i < n; i++) {
                    a[i] = random.nextBoolean() ? null : new long[random.nextInt(3)];
                }
                yield a;
            }
            case 2 -> new String[] {"x" + random.nextInt(9), null};
            case 3 -> new char[] {'a', (char) random.nextInt(128)};
            case 4 -> new boolean[n];
            case 5 -> new double[] {random.nextDouble(), Double.NaN, -0.0};
            case 6 -> {
                Object[][] a = new Object[n][2];
                for (Object[] row : a) {
                    row[0] = value(depth + 1);
                }
                yield a;
            }
            default -> new Color[] {Color.GREEN, null};
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Collection<Object> list(int depth) {
        Collection c = switch (random.nextInt(7)) {
            case 0 -> new LinkedList<>();
            case 1 -> new ArrayDeque<>();
            case 2 -> new Vector<>();
            case 3 -> new Stack<>();
            case 4 -> new CopyOnWriteArrayList<>();
            case 5 -> new ConcurrentLinkedQueue<>();
            default -> new ArrayList<>();
        };
        boolean noNulls = c instanceof ArrayDeque || c instanceof ConcurrentLinkedQueue;
        int n = random.nextInt(5);
        for (int i = 0; i < n; i++) {
            Object v = value(depth + 1);
            if (v != null || !noNulls) {
                c.add(v);
            }
        }
        return c;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Set<Object> set() {
        Set s = switch (random.nextInt(4)) {
            case 0 -> new LinkedHashSet<>();
            case 1 -> ConcurrentHashMap.newKeySet();
            case 2 -> Collections.synchronizedSet(new HashSet<>());
            default -> new HashSet<>();
        };
        int n = random.nextInt(5);
        for (int i = 0; i < n; i++) {
            s.add(chance(30) ? key() : hashSafe());
        }
        return s;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Map<Object, Object> map(int depth) {
        Map m = switch (random.nextInt(4)) {
            case 0 -> new LinkedHashMap<>();
            case 1 -> new ConcurrentHashMap<>();
            case 2 -> Collections.synchronizedMap(new HashMap<>());
            default -> new HashMap<>();
        };
        int n = random.nextInt(5);
        for (int i = 0; i < n; i++) {
            Object k = chance(30) ? key() : hashSafe();
            Object v = value(depth + 1);
            if (m instanceof ConcurrentHashMap && v == null) {
                v = "null";
            }
            m.put(k, v);
        }
        return m;
    }

    /** Natural order only (no comparator): these can be recreated. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object sorted() {
        int n = random.nextInt(5);
        return switch (random.nextInt(5)) {
            case 0 -> {
                TreeSet s = new TreeSet();
                for (int i = 0; i < n; i++) {
                    s.add("t" + random.nextInt(20));
                }
                yield s;
            }
            case 1 -> {
                TreeMap m = new TreeMap();
                for (int i = 0; i < n; i++) {
                    m.put(key(), random.nextInt());
                }
                yield m;
            }
            case 2 -> {
                PriorityQueue q = new PriorityQueue();
                for (int i = 0; i < n; i++) {
                    q.add(random.nextBoolean() ? key() : key());
                }
                yield q;
            }
            case 3 -> {
                ConcurrentSkipListMap m = new ConcurrentSkipListMap();
                for (int i = 0; i < n; i++) {
                    m.put(random.nextInt(20), "v" + i);
                }
                yield m;
            }
            default -> {
                ConcurrentSkipListSet s = new ConcurrentSkipListSet();
                for (int i = 0; i < n; i++) {
                    s.add(random.nextInt(20));
                }
                yield s;
            }
        };
    }

    private Object immutable(int depth) {
        Object v = value(depth + 1);
        Object nonNull = v == null ? "nn" : v;
        return switch (random.nextInt(9)) {
            case 0 -> List.of(nonNull, "x");
            case 1 -> Set.of(hashSafe());
            case 2 -> Map.of("k" + random.nextInt(9), nonNull);
            case 3 -> Collections.unmodifiableList(new ArrayList<>(Arrays.asList(v, "y")));
            case 4 -> Collections.synchronizedList(new ArrayList<>(Arrays.asList(v)));
            case 5 -> Collections.emptyList();
            case 6 -> Collections.singletonList(v);
            case 7 -> Arrays.asList(v, "z");
            default -> Collections.unmodifiableMap(new HashMap<>(Map.of("u", nonNull)));
        };
    }

    private Object optionalOrAtomic(int depth) {
        return switch (random.nextInt(6)) {
            case 0 -> Optional.ofNullable(value(depth + 1));
            case 1 -> new AtomicInteger(random.nextInt());
            case 2 -> new AtomicLong(random.nextLong());
            case 3 -> new AtomicBoolean(random.nextBoolean());
            case 4 -> new AtomicReference<>(value(depth + 1));
            default -> Optional.empty();
        };
    }

    private Object jdkValue() {
        return switch (random.nextInt(5)) {
            case 0 -> LocalDate.of(2000 + random.nextInt(50), 1 + random.nextInt(12), 1);
            case 1 -> new BigDecimal(random.nextInt() + "." + random.nextInt(100));
            case 2 -> new UUID(random.nextLong(), random.nextLong());
            case 3 -> {
                BitSet b = new BitSet();
                b.set(random.nextInt(200));
                yield b;
            }
            default -> new StringBuilder("sb" + random.nextInt(9));
        };
    }

    // ---- what the restore must not recreate ------------------------------------------------------

    private Object anonymous(int depth) {
        Object held = value(depth + 1);
        return new Shape() {
            Object inside = held;

            @Override
            public int area() {
                return inside == null ? 0 : 1;
            }
        };
    }

    private Object local(int depth) {
        class Local {
            Object inside;
        }
        Local l = new Local();
        l.inside = value(depth + 1);
        return l;
    }

    private Object lambda(int depth) {
        Box captured = box();
        captured.a = value(depth + 1);
        Supplier<Object> s = () -> captured.a;
        return s;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object view() {
        return switch (random.nextInt(7)) {
            case 0 -> {
                List l = new ArrayList<>(List.of("a", "b", "c"));
                pool.add(l);
                yield l.subList(0, 1 + random.nextInt(2));
            }
            case 1 -> {
                Map m = new HashMap<>(Map.of("a", 1));
                pool.add(m);
                yield m.keySet();
            }
            case 2 -> {
                Map m = new LinkedHashMap<>(Map.of("a", 1));
                pool.add(m);
                yield m.values();
            }
            case 3 -> {
                List l = new ArrayList<>(List.of(1, 2));
                pool.add(l);
                yield Collections.unmodifiableList(l);
            }
            case 4 -> {
                Map m = new ConcurrentHashMap<>(Map.of("a", 1));
                pool.add(m);
                yield m.keySet();
            }
            case 5 -> {
                List l = new ArrayList<>(List.of("a"));
                pool.add(l);
                yield Collections.checkedList(l, Object.class);
            }
            default -> {
                TreeMap m = new TreeMap<>(Map.of("a", 1, "b", 2));
                pool.add(m);
                yield m.headMap("b");
            }
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object withComparator() {
        if (random.nextBoolean()) {
            TreeSet s = new TreeSet<>(Comparator.reverseOrder());
            s.add("c" + random.nextInt(9));
            return s;
        }
        PriorityQueue q = new PriorityQueue<>(Comparator.reverseOrder());
        q.add(random.nextInt(9));
        return q;
    }

    private Object enumCollection(int depth) {
        if (random.nextBoolean()) {
            EnumSet<Color> s = EnumSet.noneOf(Color.class);
            if (random.nextBoolean()) {
                s.add(Color.BLUE);
            }
            return s;
        }
        EnumMap<Color, Object> m = new EnumMap<>(Color.class);
        m.put(Color.RED, value(depth + 1));
        return m;
    }

    private boolean indexed(Key k) {
        for (Object o : pool) {
            Collection<?> c = o instanceof Map<?, ?> m ? m.keySet() : o instanceof Collection<?> col ? col : null;
            if (c != null && !(c instanceof List<?>) && c.stream().anyMatch(e -> e == k)) {
                return true;
            }
        }
        return false;
    }

    // ---- the user at work --------------------------------------------------------------------------

    /** Applies {@code count} random runtime changes to objects of the pool. */
    void mutate(int count) {
        budget = Math.max(budget, 50);
        for (int i = 0; i < count && !pool.isEmpty(); i++) {
            Object target = pick(pool);
            try {
                mutate(target);
            } catch (UnsupportedOperationException
                    | IllegalArgumentException
                    | NullPointerException
                    | ClassCastException
                    | java.util.ConcurrentModificationException e) {
                // unmodifiable, or refused the element: like an app, try something else next
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void mutate(Object target) {
        switch (target) {
            case Sub s
            when chance(30) -> {
                s.a = value(2);
                s.n++;
            }
            case Box b -> {
                Object v = chance(30) && !pool.isEmpty() ? pick(pool) : value(2);
                switch (random.nextInt(3)) {
                    case 0 -> b.a = v;
                    case 1 -> b.b = v;
                    default -> b.c = v;
                }
            }
            case Prims p -> randomize(p);
            case Key k -> {
                // unique: never two equal keys in one set; and not while it is in a hashed or sorted
                // collection, which an app can't do without breaking it (rarely, to test that too)
                if (!indexed(k) || chance(5)) {
                    k.name = "m" + names++;
                }
            }
            case Typed t -> {
                switch (random.nextInt(8)) {
                    case 0 -> t.names.add("n" + random.nextInt(9));
                    case 1 -> t.counts.merge("c" + random.nextInt(3), 1, Integer::sum);
                    case 2 -> t.grid[random.nextInt(3)] = random.nextInt();
                    case 3 -> t.matrix[random.nextInt(2)][random.nextInt(2)] = random.nextLong();
                    case 4 -> t.color = pick(Arrays.asList(Color.values()));
                    case 5 -> t.note = Optional.of("note" + random.nextInt(9));
                    case 6 -> t.clicks.incrementAndGet();
                    default -> t.rec = new Rec(random.nextInt(), "r", Color.RED);
                }
            }
            case int[] a when a.length > 0 -> a[random.nextInt(a.length)] = random.nextInt();
            case Object[] a
            when a.length > 0 -> {
                Object v = random.nextBoolean() ? leaf() : value(3);
                if (a.getClass().getComponentType().isInstance(v) || v == null) {
                    a[random.nextInt(a.length)] = v;
                }
            }
            case List l
            when !(l instanceof CopyOnWriteArrayList) || chance(50) -> {
                switch (random.nextInt(4)) {
                    case 0 -> l.add(value(3));
                    case 1 -> {
                        if (!l.isEmpty()) {
                            l.remove(random.nextInt(l.size()));
                        }
                    }
                    case 2 -> {
                        if (!l.isEmpty()) {
                            l.set(random.nextInt(l.size()), value(3));
                        }
                    }
                    default -> Collections.reverse(l);
                }
            }
            case PriorityQueue q -> {
                if (q.comparator() == null) {
                    q.add(key());
                } else {
                    q.add(random.nextInt(9));
                }
            }
            case TreeSet s -> {
                if (s.isEmpty() || s.first() instanceof String) {
                    s.add("t" + random.nextInt(20));
                } else {
                    s.pollFirst();
                }
            }
            case ConcurrentSkipListSet s -> s.add(random.nextInt(20));
            case TreeMap m -> {
                if (m.isEmpty()) {
                    return; // which kind of keys it holds is unknown
                }
                if (m.firstKey() instanceof Key) {
                    m.put(key(), random.nextInt());
                } else {
                    m.pollFirstEntry();
                }
            }
            case ConcurrentSkipListMap m -> m.put(random.nextInt(20), "w");
            case EnumMap m -> m.put(Color.GREEN, value(3));
            case EnumSet s -> s.add(Color.RED);
            case Set s -> {
                if (random.nextBoolean() || s.isEmpty()) {
                    s.add(chance(30) ? key() : hashSafe());
                } else {
                    s.clear();
                }
            }
            case Map m -> {
                if (m instanceof IdentityHashMap) {
                    m.put("id" + random.nextInt(3), 1);
                    return;
                }
                Object k = chance(30) ? key() : hashSafe();
                Object v = value(3);
                m.put(k, v == null && m instanceof ConcurrentHashMap ? "null" : v);
            }
            case Collection c -> {
                Object v = value(3);
                c.add(v == null ? "nn" : v);
            }
            case AtomicInteger a -> a.addAndGet(random.nextInt(9) + 1);
            case AtomicLong a -> a.incrementAndGet();
            case AtomicBoolean a -> a.set(!a.get());
            case AtomicReference a -> a.set(value(3));
            case StringBuilder sb -> sb.append('!');
            case BitSet b -> b.flip(random.nextInt(64));
            default -> {}
        }
    }
}
