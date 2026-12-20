package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.EnumValue;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Kind;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Node;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Ref;
import java.io.ByteArrayInputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Restores the state of the previous run into the objects of a freshly started app, as a three-way
 * merge per field:
 * <ul>
 *   <li><b>base</b>: the previous run's objects as its code created them (captured when its UI
 *       loop started),
 *   <li><b>final</b>: the previous run's objects when it stopped for the restart,
 *   <li><b>current</b>: this run's objects as the (possibly edited) code created them.
 * </ul>
 * A value is taken from <i>final</i> only where <i>current</i> still equals <i>base</i>, that is
 * where the edit did not change what the code produces. So a count the user raised from 0 to 5 is
 * restored, while a title the developer changed in the code keeps its new text. Fields added since
 * keep their new value, removed fields are ignored, and values whose type changed are skipped.
 * <p>
 * Objects are updated in place, so references held elsewhere stay valid. Records are rebuilt
 * through their canonical constructor. Everything is planned first and applied at the end, so a
 * failure while planning leaves the app untouched.
 */
final class StateMerger {

    private static final Object KEEP = new Object();
    private static final Object ABSENT = new Object();

    private final StateSnapshot current;
    private final List<Object> live;
    private final StateSnapshot base;
    private final StateSnapshot last;
    private final ClassLoader loader;

    /** Node id in {@link #last} → the object that stands for it in this run. */
    private final Map<Integer, Object> objectFor = new HashMap<>();

    private final Set<Integer> merged = new HashSet<>();
    private final Set<Integer> recordsInProgress = new HashSet<>();
    private final Map<Long, Boolean> equalToLast = new HashMap<>();
    private final Map<Long, Boolean> equalToBase = new HashMap<>();
    /** Writes into fields, arrays and atomics, applied first. */
    private final List<Runnable> actions = new ArrayList<>();

    /** Collection refills, applied after the writes, so hash codes of their elements are final. */
    private final List<Runnable> refills = new ArrayList<>();

    /** Objects whose fields were written: hashed or sorted collections holding them are re-indexed. */
    private final Set<Object> written = Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private int applied;

    private StateMerger(StateCapture current, StateSnapshot base, StateSnapshot last, ClassLoader loader) {
        this.current = current.snapshot;
        this.live = current.live;
        this.base = base;
        this.last = last;
        this.loader = loader;
    }

    /**
     * Merges {@code last} into the live objects captured in {@code current}.
     *
     * @param current the objects of this run, captured before anything was changed
     * @param base    how the previous run started, or null if unknown (then {@code last} wins)
     * @param last    how the previous run ended
     * @param loader  class loader of the app
     * @return the number of values written into the app's objects
     */
    static int merge(StateCapture current, StateSnapshot base, StateSnapshot last, ClassLoader loader) {
        StateMerger m = new StateMerger(current, base, last, loader);
        onLargeStack(m::plan);
        m.run(m.actions);
        m.run(m.refills);
        if (!m.written.isEmpty()) {
            m.reindex();
        }
        return m.applied;
    }

    /**
     * Stack size of the planning thread. Planning recurses once per level of the object graph, so a
     * linked structure of 100,000 objects needs some 50 MB; the memory is only reserved, not used,
     * for ordinary graphs.
     */
    private static final long PLANNING_STACK = 1L << 30;

    /** Runs the task on a thread with a large stack and waits for it, rethrowing what it threw. */
    private static void onLargeStack(Runnable task) {
        Throwable[] failure = new Throwable[1];
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        task.run();
                    } catch (Throwable t) {
                        failure[0] = t;
                    }
                },
                "tamboui-dev-restore",
                PLANNING_STACK);
        thread.setDaemon(true);
        thread.start();
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (failure[0] instanceof RuntimeException e) {
            throw e;
        }
        if (failure[0] instanceof Error e) {
            throw e;
        }
    }

    private void run(List<Runnable> list) {
        for (Runnable action : list) {
            try {
                action.run();
            } catch (RuntimeException e) {
                // e.g. a collection whose add() refuses the old element: that one keeps its value
            }
        }
    }

    /**
     * Hash-based and sorted collections of this run that hold an object whose fields were written
     * keep it in the bucket (or position) of its old hash code (or order), where lookups no longer
     * find it. They are filled again from their own elements.
     */
    private void reindex() {
        for (Node n : current.nodes) {
            boolean ordered = n.kind == Kind.SET
                    || n.kind == Kind.MAP
                    || n.type.equals("java.util.PriorityQueue")
                    || n.type.equals("java.util.concurrent.PriorityBlockingQueue");
            if (!ordered || isView(n, false) || isUnmodifiable(n.type) || isUnmodifiableWrapper(n.type)) {
                continue;
            }
            boolean affected = false;
            for (int i = 0; !affected && i < n.items.size(); i += n.kind == Kind.MAP ? 2 : 1) {
                affected = n.items.get(i) instanceof Ref r && written.contains(live.get(r.id()));
            }
            if (!affected) {
                continue;
            }
            int before = applied; // not a restored value
            try {
                if (live.get(n.id) instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<Object, Object> m = (Map<Object, Object>) map;
                    List<Object> pairs = new ArrayList<>();
                    m.forEach((k, v) -> {
                        pairs.add(k);
                        pairs.add(v);
                    });
                    refill(m, pairs);
                } else if (live.get(n.id) instanceof Collection<?> collection) {
                    @SuppressWarnings("unchecked")
                    Collection<Object> c = (Collection<Object>) collection;
                    refill(c, new ArrayList<>(c));
                }
            } catch (RuntimeException e) {
                // left as it was
            }
            applied = before;
        }
    }

    private void plan() {
        int roots = Math.min(current.roots.size(), last.roots.size());
        for (int i = 0; i < roots; i++) {
            pair(current.roots.get(i), last.roots.get(i));
        }
        for (int i = 0; i < roots; i++) {
            Object b = base != null && i < base.roots.size() ? base.roots.get(i) : ABSENT;
            // A root itself can't be replaced (it is a parameter of the run loop); its insides can.
            merge(current.roots.get(i), last.roots.get(i), b);
        }
    }

    // ---- matching ----------------------------------------------------------------------------

    private static boolean sameShape(Node a, Node b) {
        return a.kind == b.kind
                && a.type.equals(b.type)
                && (a.kind != Kind.LAMBDA || a.fields.keySet().equals(b.fields.keySet()));
    }

    /** Records which object of this run stands for which node of the last run, where they line up. */
    private void pair(Object cv, Object lv) {
        if (!(cv instanceof Ref cr) || !(lv instanceof Ref lr)) {
            return;
        }
        Node c = current.node(cr);
        Node l = last.node(lr);
        if (c.kind == Kind.OPAQUE || !sameShape(c, l) || objectFor.containsKey(l.id)) {
            return;
        }
        objectFor.put(l.id, live.get(c.id));
        switch (c.kind) {
            case OBJECT, RECORD, LAMBDA -> {
                for (Map.Entry<String, Object> f : c.fields.entrySet()) {
                    if (l.fields.containsKey(f.getKey())) {
                        pair(f.getValue(), l.fields.get(f.getKey()));
                    }
                }
            }
            case LIST, ARRAY, ATOMIC, OPTIONAL -> {
                for (int i = 0; i < Math.min(c.items.size(), l.items.size()); i++) {
                    pair(c.items.get(i), l.items.get(i));
                }
            }
            case MAP -> {
                Map<Object, Object> values = leafKeyed(c);
                for (int i = 0; i + 1 < l.items.size(); i += 2) {
                    Object key = l.items.get(i);
                    if (!(key instanceof Ref) && values.containsKey(key)) {
                        pair(values.get(key), l.items.get(i + 1));
                    }
                }
            }
            default -> {}
        }
    }

    private static Map<Object, Object> leafKeyed(Node map) {
        Map<Object, Object> values = new HashMap<>();
        for (int i = 0; i + 1 < map.items.size(); i += 2) {
            if (!(map.items.get(i) instanceof Ref)) {
                values.put(map.items.get(i), map.items.get(i + 1));
            }
        }
        return values;
    }

    // ---- merging -----------------------------------------------------------------------------

    /**
     * @return {@link #KEEP} when the current value stays (possibly updated in place), otherwise the
     *     value to store instead
     */
    private Object merge(Object cv, Object lv, Object bv) {
        if (cv instanceof Ref cr && lv instanceof Ref lr) {
            Node c = current.node(cr);
            Node l = last.node(lr);
            if (sameShape(c, l)) {
                Node b = bv instanceof Ref br && base != null ? base.node(br) : null;
                if (b != null && !sameShape(c, b)) {
                    b = null;
                }
                switch (c.kind) {
                    case OBJECT, LAMBDA -> {
                        mergeObject(c, l, b);
                        return KEEP;
                    }
                    case RECORD -> {
                        return mergeRecord(c, l, b);
                    }
                    case ATOMIC -> {
                        Object r = merge(item(c, 0), item(l, 0), b == null ? ABSENT : item(b, 0));
                        if (r != KEEP) {
                            Object atomic = live.get(c.id);
                            actions.add(() -> atomicSet(atomic, r));
                        }
                        return KEEP;
                    }
                    case OPAQUE -> {
                        return KEEP;
                    }
                    default -> {
                        // collections, arrays, values: compared as a whole below
                    }
                }
            }
        }
        if (equal(current, cv, last, lv, equalToLast)) {
            return KEEP;
        }
        if (bv != ABSENT && !equal(current, cv, base, bv, equalToBase)) {
            return KEEP; // the edited code produces something else now: the code wins
        }
        try {
            return replace(cv, lv, bv);
        } catch (Unrestorable e) {
            return KEEP;
        }
    }

    private static Object item(Node n, int i) {
        return i < n.items.size() ? n.items.get(i) : null;
    }

    private void mergeObject(Node c, Node l, Node b) {
        if (!merged.add(c.id)) {
            return;
        }
        Object target = live.get(c.id);
        objectFor.putIfAbsent(l.id, target);
        // Captured values of lambdas are final fields of a hidden class: only their insides change.
        Map<String, Field> table = c.kind == Kind.LAMBDA ? null : StateCapture.fields(target.getClass());
        for (Map.Entry<String, Object> f : c.fields.entrySet()) {
            String key = f.getKey();
            if (!l.fields.containsKey(key)) {
                continue; // added since the last run: keeps its new value
            }
            Object bv = b != null && b.fields.containsKey(key) ? b.fields.get(key) : ABSENT;
            Object r = merge(f.getValue(), l.fields.get(key), bv);
            if (r != KEEP && table != null && table.get(key) != null) {
                Field field = table.get(key);
                actions.add(() -> set(field, target, r));
            }
        }
    }

    private Object mergeRecord(Node c, Node l, Node b) {
        if (!recordsInProgress.add(c.id)) {
            return KEEP;
        }
        try {
            Object target = live.get(c.id);
            Class<?> type = target.getClass();
            Map<String, Field> table = StateCapture.fields(type);
            RecordComponent[] components = type.getRecordComponents();
            Object[] args = new Object[components.length];
            Class<?>[] types = new Class<?>[components.length];
            boolean changed = false;
            for (int i = 0; i < components.length; i++) {
                String name = components[i].getName();
                types[i] = components[i].getType();
                Field field = table.get(name);
                args[i] = field == null ? null : field.get(target);
                if (field == null || !c.fields.containsKey(name) || !l.fields.containsKey(name)) {
                    continue;
                }
                Object bv = b != null && b.fields.containsKey(name) ? b.fields.get(name) : ABSENT;
                Object r = merge(c.fields.get(name), l.fields.get(name), bv);
                if (r != KEEP && assignable(types[i], r)) {
                    args[i] = r;
                    changed = true;
                }
            }
            if (!changed) {
                return KEEP;
            }
            Constructor<?> canonical = type.getDeclaredConstructor(types);
            canonical.setAccessible(true);
            Object rebuilt = canonical.newInstance(args);
            objectFor.put(l.id, rebuilt);
            return rebuilt;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return KEEP; // e.g. the compact constructor rejects the old values
        } finally {
            recordsInProgress.remove(c.id);
        }
    }

    /**
     * Produces the last run's value for a slot whose current value differs from it. Collections and
     * arrays are refilled in place when possible, reusing this run's element objects where they line
     * up.
     */
    private Object replace(Object cv, Object lv, Object bv) throws Unrestorable {
        if (cv instanceof Ref cr && lv instanceof Ref lr) {
            Node c = current.node(cr);
            Node l = last.node(lr);
            Node b = bv instanceof Ref br && base != null ? base.node(br) : null;
            if (isView(c, false) || isView(l, true)) {
                // keySet(), values(), subList()... or an unmodifiable view of a collection that is
                // restored itself: replacing it would detach it from what it shows.
                throw new Unrestorable();
            }
            if (c.kind == l.kind && c.type.equals(l.type) && !isUnmodifiable(c.type)) {
                Object target = live.get(c.id);
                switch (c.kind) {
                    case LIST, SET -> {
                        List<Object> items = mergedItems(c, l, b);
                        objectFor.put(l.id, target);
                        @SuppressWarnings("unchecked")
                        Collection<Object> collection = (Collection<Object>) target;
                        refills.add(() -> refill(collection, items));
                        return KEEP;
                    }
                    case MAP -> {
                        List<Object> items = mergedMapItems(c, l);
                        objectFor.put(l.id, target);
                        @SuppressWarnings("unchecked")
                        Map<Object, Object> map = (Map<Object, Object>) target;
                        refills.add(() -> refill(map, items));
                        return KEEP;
                    }
                    case ARRAY -> {
                        if (c.items.size() == l.items.size()) {
                            List<Object> items = mergedItems(c, l, b);
                            Class<?> component = target.getClass().getComponentType();
                            for (Object item : items) {
                                if (!assignable(component, item)) {
                                    throw new Unrestorable();
                                }
                            }
                            objectFor.put(l.id, target);
                            actions.add(() -> {
                                for (int i = 0; i < items.size(); i++) {
                                    Array.set(target, i, items.get(i));
                                }
                                applied++;
                            });
                            return KEEP;
                        }
                    }
                    default -> {}
                }
            }
            if (objectFor.get(l.id) == live.get(c.id)) {
                objectFor.remove(l.id); // paired with the object being replaced: create a new one
            }
        }
        return materialize(lv);
    }

    /** Writable JDK wrappers: refilling them writes through to what they wrap, which is fine. */
    private static boolean isWritableWrapper(String type) {
        return type.startsWith("java.util.Collections$Synchronized")
                || type.startsWith("java.util.Collections$Checked")
                || type.equals("java.util.Collections$SetFromMap")
                || type.equals("java.util.Collections$AsLIFOQueue");
    }

    private static boolean isUnmodifiableWrapper(String type) {
        return type.startsWith("java.util.Collections$Unmodifiable");
    }

    /**
     * Whether a collection node is a view of another collection, which must be neither refilled
     * (that would write into, or empty, the collection behind it) nor replaced (that would detach
     * it). Views are left alone: the collection behind them is restored on its own.
     */
    private boolean isView(Node n, boolean ofLastRun) {
        if (n.kind != Kind.LIST && n.kind != Kind.SET && n.kind != Kind.MAP) {
            return false;
        }
        String type = n.type;
        if (!type.startsWith("java.") || type.indexOf('$') < 0) {
            return false;
        }
        if (isUnmodifiableWrapper(type)) {
            // Only when it showed the same elements as a modifiable collection when the last run
            // ended (that one is restored itself); an unmodifiable list that is the only owner of
            // its elements is replaced by a copy. A view that was empty is never replaced anyway.
            return ofLastRun && !n.items.isEmpty() && mirrorsCollection(n);
        }
        return !isWritableWrapper(type) && !isUnmodifiable(type);
    }

    private Set<List<Object>> modifiableContents;

    private boolean mirrorsCollection(Node wrapper) {
        if (modifiableContents == null) {
            modifiableContents = new HashSet<>();
            for (Node n : last.nodes) {
                if ((n.kind == Kind.LIST || n.kind == Kind.SET || n.kind == Kind.MAP)
                        && !isUnmodifiableWrapper(n.type)
                        && !isUnmodifiable(n.type)) {
                    modifiableContents.add(contents(n));
                }
            }
        }
        return modifiableContents.contains(contents(wrapper));
    }

    private static List<Object> contents(Node n) {
        return List.of(n.kind == Kind.MAP, n.items);
    }

    /** JDK collections that can't be refilled in place: a new one is stored in the field instead. */
    private static boolean isUnmodifiable(String type) {
        return type.startsWith("java.util.ImmutableCollections$")
                || type.startsWith("java.util.Collections$Unmodifiable")
                || type.startsWith("java.util.Collections$Empty")
                || type.startsWith("java.util.Collections$Singleton")
                || type.equals("java.util.Arrays$ArrayList");
    }

    /** Items of the last run, using this run's object at the same position where it has the same class. */
    private List<Object> mergedItems(Node c, Node l, Node b) throws Unrestorable {
        List<Object> items = new ArrayList<>(l.items.size());
        for (int i = 0; i < l.items.size(); i++) {
            Object lv = l.items.get(i);
            Object cv = i < c.items.size() ? c.items.get(i) : null;
            if (c.kind != Kind.SET && cv instanceof Ref cr && lv instanceof Ref lr) {
                Node ci = current.node(cr);
                Node li = last.node(lr);
                Object paired = objectFor.get(li.id);
                boolean inPlace = ci.kind == Kind.OBJECT || ci.kind == Kind.RECORD;
                if (inPlace && sameShape(ci, li) && (paired == null || paired == live.get(ci.id))) {
                    Node bi =
                            b != null && i < b.items.size() && b.items.get(i) instanceof Ref br ? base.node(br) : null;
                    items.add(mergeElement(ci, li, bi != null && sameShape(ci, bi) ? bi : null));
                    continue;
                }
            }
            items.add(materialize(lv));
        }
        return items;
    }

    /**
     * This run's element merged with the last run's: an object is updated in place, a record (which
     * can't be) is rebuilt with the merged components where they differ.
     */
    private Object mergeElement(Node c, Node l, Node b) {
        if (c.kind == Kind.RECORD) {
            Object r = mergeRecord(c, l, b);
            return r == KEEP ? live.get(c.id) : r;
        }
        mergeObject(c, l, b);
        return live.get(c.id);
    }

    private List<Object> mergedMapItems(Node c, Node l) throws Unrestorable {
        Map<Object, Object> currentValues = leafKeyed(c);
        List<Object> items = new ArrayList<>(l.items.size());
        for (int i = 0; i + 1 < l.items.size(); i += 2) {
            Object key = l.items.get(i);
            Object lv = l.items.get(i + 1);
            items.add(materialize(key));
            Object cv = key instanceof Ref ? null : currentValues.get(key);
            if (cv instanceof Ref cr && lv instanceof Ref lr) {
                Node ci = current.node(cr);
                Node li = last.node(lr);
                if ((ci.kind == Kind.OBJECT || ci.kind == Kind.RECORD) && sameShape(ci, li)) {
                    items.add(mergeElement(ci, li, null));
                    continue;
                }
            }
            items.add(materialize(lv));
        }
        return items;
    }

    private void refill(Collection<Object> collection, List<Object> items) {
        List<Object> before = new ArrayList<>(collection);
        if (collection instanceof List<Object> list && list.size() == items.size()) {
            // Same size: set the elements, a change that keeps subList() views of the list valid.
            try {
                for (int i = 0; i < items.size(); i++) {
                    list.set(i, items.get(i));
                }
                applied++;
                return;
            } catch (RuntimeException e) {
                for (int i = 0; i < before.size(); i++) {
                    list.set(i, before.get(i));
                }
                throw e;
            }
        }
        try {
            collection.clear();
            collection.addAll(items);
            applied++;
        } catch (RuntimeException e) {
            try {
                collection.clear();
                collection.addAll(before);
            } catch (RuntimeException ignored) {
                // unmodifiable: clear() already failed and nothing changed
            }
        }
    }

    private void refill(Map<Object, Object> map, List<Object> items) {
        Map<Object, Object> before = new LinkedHashMap<>(map);
        try {
            map.clear();
            for (int i = 0; i + 1 < items.size(); i += 2) {
                map.put(items.get(i), items.get(i + 1));
            }
            applied++;
        } catch (RuntimeException e) {
            try {
                map.clear();
                map.putAll(before);
            } catch (RuntimeException ignored) {
                // unmodifiable: clear() already failed and nothing changed
            }
        }
    }

    // ---- equality across snapshots -------------------------------------------------------------

    private static boolean equal(StateSnapshot sa, Object a, StateSnapshot sb, Object b, Map<Long, Boolean> memo) {
        if (!(a instanceof Ref ra) || !(b instanceof Ref rb)) {
            return Objects.equals(a, b);
        }
        // Multiplying by an odd constant is a bijection that spreads the bits: the pair itself would
        // hash to ra ^ rb, the same value for every pair of equal ids, and degrade the memo.
        long key = (((long) ra.id() << 32) | (rb.id() & 0xffffffffL)) * 0x9E3779B97F4A7C15L;
        Boolean known = memo.get(key);
        if (known != null) {
            return known;
        }
        memo.put(key, true); // assumed while comparing, so cycles terminate
        Node x = sa.node(ra);
        Node y = sb.node(rb);
        boolean eq = x.kind == y.kind
                && x.type.equals(y.type)
                && Arrays.equals(x.bytes, y.bytes)
                && x.items.size() == y.items.size()
                && x.fields.keySet().equals(y.fields.keySet());
        for (int i = 0; eq && i < x.items.size(); i++) {
            eq = equal(sa, x.items.get(i), sb, y.items.get(i), memo);
        }
        if (eq) {
            for (Map.Entry<String, Object> f : x.fields.entrySet()) {
                if (!equal(sa, f.getValue(), sb, y.fields.get(f.getKey()), memo)) {
                    eq = false;
                    break;
                }
            }
        }
        memo.put(key, eq);
        return eq;
    }

    // ---- creating objects from the last run ------------------------------------------------------

    private static final class Unrestorable extends Exception {
        Unrestorable() {
            super(null, null, false, false);
        }
    }

    private Object materialize(Object v) throws Unrestorable {
        if (StateCapture.isLeaf(v)) {
            return v;
        }
        if (v instanceof EnumValue e) {
            return enumConstant(e);
        }
        Node n = last.node(v);
        Object existing = objectFor.get(n.id);
        if (existing != null) {
            return existing;
        }
        try {
            return switch (n.kind) {
                case OBJECT -> materializeObject(n);
                case RECORD -> materializeRecord(n);
                case LIST, SET -> materializeCollection(n);
                case MAP -> materializeMap(n);
                case ARRAY -> materializeArray(n);
                case VALUE -> register(n, deserialize(n.bytes));
                case ATOMIC -> register(n, newAtomic(n.type, materialize(item(n, 0))));
                case OPTIONAL -> register(n, Optional.ofNullable(materialize(item(n, 0))));
                case LAMBDA, OPAQUE -> throw new Unrestorable();
            };
        } catch (Unrestorable e) {
            throw e;
        } catch (Exception | LinkageError e) {
            throw new Unrestorable();
        }
    }

    private Object register(Node n, Object o) {
        objectFor.put(n.id, o);
        return o;
    }

    private Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private Object enumConstant(EnumValue e) throws Unrestorable {
        try {
            Class<?> type = load(e.type());
            for (Object constant : type.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals(e.name())) {
                    return constant;
                }
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            // fall through
        }
        throw new Unrestorable(); // constant or enum removed
    }

    private Object materializeObject(Node n) throws Exception {
        Class<?> type = load(n.type);
        if (StateCapture.kindOf(type) != Kind.OBJECT || type.isAnonymousClass() || type.isLocalClass()) {
            // Anonymous and local classes are numbered in source order: after an edit, the name may
            // stand for another class. Like lambdas, they are only updated in place.
            throw new Unrestorable();
        }
        Object o = register(n, allocate(type));
        for (Map.Entry<String, Field> f : StateCapture.fields(type).entrySet()) {
            if (!n.fields.containsKey(f.getKey())) {
                continue; // added since: default value, as constructors don't run
            }
            try {
                setNow(f.getValue(), o, materialize(n.fields.get(f.getKey())));
            } catch (Unrestorable ignored) {
                // leave the default value
            }
        }
        return o;
    }

    /** Creates an instance without running any constructor of the class, as deserialization does. */
    private static Object allocate(Class<?> type) throws ReflectiveOperationException {
        Constructor<?> ctor = sun.reflect.ReflectionFactory.getReflectionFactory()
                .newConstructorForSerialization(type, Object.class.getDeclaredConstructor());
        return ctor.newInstance();
    }

    private Object materializeRecord(Node n) throws Exception {
        Class<?> type = load(n.type);
        if (!type.isRecord()) {
            throw new Unrestorable();
        }
        RecordComponent[] components = type.getRecordComponents();
        Object[] args = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            Object value = null;
            if (n.fields.containsKey(components[i].getName())) {
                try {
                    value = materialize(n.fields.get(components[i].getName()));
                } catch (Unrestorable ignored) {
                    value = null;
                }
            }
            args[i] = assignable(types[i], value) ? value : defaultValue(types[i]);
        }
        Constructor<?> canonical = type.getDeclaredConstructor(types);
        canonical.setAccessible(true);
        return register(n, canonical.newInstance(args));
    }

    private Object materializeCollection(Node n) throws Exception {
        if (n.fields.containsKey(StateCapture.COMPARATOR)) {
            throw new Unrestorable(); // a new one would sort in natural order
        }
        List<Object> items = new ArrayList<>(n.items.size());
        Collection<Object> target = newInstance(n.type, Collection.class);
        if (target != null) {
            register(n, target);
        }
        for (Object item : n.items) {
            items.add(materialize(item));
        }
        if (target != null) {
            target.addAll(items);
            return target;
        }
        // Unmodifiable JDK collections have no public constructor: rebuild an equivalent one.
        boolean set = n.kind == Kind.SET;
        Set<Object> asSet = new LinkedHashSet<>(items);
        Object result;
        if (n.type.startsWith("java.util.ImmutableCollections$") && !items.contains(null)) {
            result = set ? Set.copyOf(asSet) : List.copyOf(items);
        } else if (n.type.equals("java.util.Arrays$ArrayList")) {
            result = Arrays.asList(items.toArray());
        } else if (n.type.startsWith("java.util.Collections$")) {
            result = set ? Collections.unmodifiableSet(asSet) : Collections.unmodifiableList(items);
        } else {
            throw new Unrestorable();
        }
        return register(n, result);
    }

    private Object materializeMap(Node n) throws Exception {
        if (n.fields.containsKey(StateCapture.COMPARATOR)) {
            throw new Unrestorable(); // a new one would sort in natural order
        }
        Map<Object, Object> target = newInstance(n.type, Map.class);
        if (target != null) {
            register(n, target);
        }
        Map<Object, Object> copy = target != null ? target : new LinkedHashMap<>();
        for (int i = 0; i + 1 < n.items.size(); i += 2) {
            copy.put(materialize(n.items.get(i)), materialize(n.items.get(i + 1)));
        }
        if (target != null) {
            return target;
        }
        Object result;
        if (n.type.startsWith("java.util.ImmutableCollections$")
                && !copy.containsKey(null)
                && !copy.containsValue(null)) {
            result = Map.copyOf(copy);
        } else if (n.type.startsWith("java.util.Collections$")) {
            result = Collections.unmodifiableMap(copy);
        } else {
            throw new Unrestorable();
        }
        return register(n, result);
    }

    /** A new empty container of the named class through its no-arg constructor, or null if it has none. */
    @SuppressWarnings("unchecked")
    private <T> T newInstance(String typeName, Class<?> expected) throws ClassNotFoundException {
        Class<?> type = load(typeName);
        if (!expected.isAssignableFrom(type)) {
            return null;
        }
        try {
            Constructor<?> ctor = StateCapture.isJdk(type) ? type.getConstructor() : type.getDeclaredConstructor();
            ctor.setAccessible(true);
            return (T) ctor.newInstance();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private Object materializeArray(Node n) throws Exception {
        Class<?> type = load(n.type);
        Class<?> component = type.getComponentType();
        Object array = register(n, Array.newInstance(component, n.items.size()));
        for (int i = 0; i < n.items.size(); i++) {
            Object item = materialize(n.items.get(i));
            if (!assignable(component, item)) {
                throw new Unrestorable();
            }
            Array.set(array, i, item);
        }
        return array;
    }

    private Object deserialize(byte[] bytes) throws Exception {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            // The bytes come from a file: only JDK value classes (see StateCapture) may be created.
            in.setObjectInputFilter(info -> info.serialClass() == null
                    ? ObjectInputFilter.Status.UNDECIDED
                    : StateCapture.isValueClass(info.serialClass())
                            ? ObjectInputFilter.Status.ALLOWED
                            : ObjectInputFilter.Status.REJECTED);
            return in.readObject();
        }
    }

    private static Object newAtomic(String type, Object value) throws Unrestorable {
        return switch (type) {
            case "java.util.concurrent.atomic.AtomicInteger" -> new AtomicInteger((Integer) value);
            case "java.util.concurrent.atomic.AtomicLong" -> new AtomicLong((Long) value);
            case "java.util.concurrent.atomic.AtomicBoolean" -> new AtomicBoolean((Boolean) value);
            case "java.util.concurrent.atomic.AtomicReference" -> new AtomicReference<>(value);
            default -> throw new Unrestorable();
        };
    }

    @SuppressWarnings("unchecked")
    private void atomicSet(Object atomic, Object value) {
        try {
            switch (atomic) {
                case AtomicInteger a -> a.set((Integer) value);
                case AtomicLong a -> a.set((Long) value);
                case AtomicBoolean a -> a.set((Boolean) value);
                case AtomicReference<?> a -> ((AtomicReference<Object>) a).set(value);
                default -> {
                    return;
                }
            }
            applied++;
        } catch (RuntimeException ignored) {
            // type changed: keep the current value
        }
    }

    // ---- writing fields ------------------------------------------------------------------------

    private void set(Field field, Object target, Object value) {
        try {
            setNow(field, target, value);
            written.add(target);
            applied++;
        } catch (Unrestorable ignored) {
            // type changed, or a field that can't be written: keep the current value
        }
    }

    private static void setNow(Field field, Object target, Object value) throws Unrestorable {
        if (!assignable(field.getType(), value) || !FinalFields.mayWrite(field)) {
            throw new Unrestorable();
        }
        try {
            field.set(target, value);
        } catch (IllegalAccessException | RuntimeException e) {
            throw new Unrestorable();
        }
    }

    private static final Map<Class<?>, Class<?>> BOXES = Map.of(
            int.class, Integer.class,
            long.class, Long.class,
            boolean.class, Boolean.class,
            double.class, Double.class,
            float.class, Float.class,
            char.class, Character.class,
            short.class, Short.class,
            byte.class, Byte.class);

    /** Exact types only: an int value is not written into a field that became a long. */
    static boolean assignable(Class<?> type, Object value) {
        if (type.isPrimitive()) {
            return value != null && BOXES.get(type) == value.getClass();
        }
        return value == null || type.isInstance(value);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        return Array.get(Array.newInstance(type, 1), 0);
    }
}
