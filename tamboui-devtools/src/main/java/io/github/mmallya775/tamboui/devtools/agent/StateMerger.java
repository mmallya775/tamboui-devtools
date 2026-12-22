package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.EnumValue;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Kind;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Node;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.PrimitiveItems;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Ref;
import java.io.ByteArrayInputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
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
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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

    /** Node id in {@link #current} → the node of {@link #last} it stands for (one to one with the above). */
    private final Map<Integer, Integer> lastFor = new HashMap<>();

    /** Object of this run → its node id. */
    private final Map<Object, Integer> currentIds = new java.util.IdentityHashMap<>();

    /** Node id in {@link #current} → the value at the same place in {@link #base}, where they line up. */
    private final Map<Integer, Object> baseFor = new HashMap<>();

    /** Result of merging a node of this run with one of the last run, by pair of ids. */
    private final Map<Long, Object> pairResults = new HashMap<>();

    private final Set<Long> pairsInProgress = new HashSet<>();
    private final Set<Integer> merged = new HashSet<>();
    private final Set<Integer> recordsInProgress = new HashSet<>();
    private final Comparisons equalToLast = new Comparisons();
    private final Comparisons equalToBase = new Comparisons();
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
        int restored = applied; // re-indexing restores no value
        for (Object collection : created) {
            reindex(collection);
        }
        applied = restored;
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
            reindex(live.get(n.id));
            applied = before;
        }
    }

    /** Fills a hashed or sorted collection again with its own elements. */
    private void reindex(Object collection) {
        try {
            if (collection instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<Object, Object> m = (Map<Object, Object>) map;
                List<Object> pairs = new ArrayList<>();
                m.forEach((k, v) -> {
                    pairs.add(k);
                    pairs.add(v);
                });
                refill(m, pairs);
            } else if (collection instanceof Collection<?> c && !(c instanceof List<?>)) {
                @SuppressWarnings("unchecked")
                Collection<Object> items = (Collection<Object>) c;
                refill(items, new ArrayList<>(items));
            }
        } catch (RuntimeException e) {
            // left as it was
        }
    }

    private void plan() {
        for (int i = 0; i < live.size(); i++) {
            currentIds.putIfAbsent(live.get(i), i);
        }
        if (base != null) {
            for (int i = 0; i < Math.min(current.roots.size(), base.roots.size()); i++) {
                pairBase(current.roots.get(i), base.roots.get(i));
            }
        }
        pairByIdentity();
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

    /**
     * Lets an object of this run stand for a node of the last run, unless either already stands for
     * (or is stood for by) another: a reference that points elsewhere than the code's must not merge
     * one object into another.
     */
    private boolean tryPair(Node c, Node l) {
        Integer paired = lastFor.get(c.id);
        Object existing = objectFor.get(l.id);
        Object target = live.get(c.id);
        if (paired != null || existing != null) {
            return paired != null && paired == l.id && existing == target;
        }
        if (!sameShape(c, l)) {
            return false;
        }
        lastFor.put(c.id, l.id);
        objectFor.put(l.id, target);
        return true;
    }

    /** Whether the two stand for other objects than each other, so they are not the same object. */
    private boolean pairedElsewhere(Node c, Node l) {
        Integer paired = lastFor.get(c.id);
        Object existing = objectFor.get(l.id);
        return (paired != null && paired != l.id) || (existing != null && existing != live.get(c.id));
    }

    /**
     * The objects of the last run that were already there when it started (captured with their
     * {@link Node#origin} in the base) stand for the object of this run at the same place as that
     * base object: the code created both.
     */
    private void pairByIdentity() {
        if (base == null || baseFor.isEmpty()) {
            return;
        }
        Map<Integer, Integer> currentForBase = new HashMap<>();
        baseFor.forEach((c, b) -> currentForBase.putIfAbsent(((Ref) b).id(), c));
        for (Node l : last.nodes) {
            Integer c = l.origin >= 0 ? currentForBase.get(l.origin) : null;
            if (c != null) {
                tryPair(current.nodes.get(c), l);
            }
        }
    }

    /** Records which object of this run stands for which node of the last run, where they line up. */
    private void pair(Object cv, Object lv) {
        walk(last, cv, lv, equalToLast, this::tryPair);
    }

    private final Set<Integer> baseTaken = new HashSet<>();

    /** Records which node of the base stands at the same place as each node of this run (one to one). */
    private void pairBase(Object cv, Object bv) {
        walk(base, cv, bv, equalToBase, (c, b) -> {
            if (baseFor.containsKey(c.id) || !sameShape(c, b) || !baseTaken.add(b.id)) {
                return false;
            }
            baseFor.put(c.id, new Ref(b.id));
            return true;
        });
    }

    /**
     * Walks two graphs side by side, breadth first (the shortest path to an object decides), and
     * offers each pair of nodes found at the same place to {@code accept}; the walk goes on below
     * the pairs it accepts. Fields correspond by name, items of lists and arrays by position,
     * elements of sets and keys of maps by position where the order is kept and by content where it
     * is not, values of maps by key.
     */
    private void walk(
            StateSnapshot other,
            Object cv,
            Object ov,
            Comparisons memo,
            java.util.function.BiPredicate<Node, Node> accept) {
        ArrayDeque<Object[]> work = new ArrayDeque<>();
        work.add(new Object[] {cv, ov});
        Set<Long> seen = new HashSet<>();
        Object[] w;
        while ((w = work.poll()) != null) {
            if (!(w[0] instanceof Ref cr) || !(w[1] instanceof Ref or)) {
                continue;
            }
            Node c = current.node(cr);
            Node o = other.node(or);
            if (!seen.add(((long) c.id << 32) | o.id) || c.kind != o.kind || !accept.test(c, o)) {
                continue;
            }
            switch (c.kind) {
                case OBJECT, RECORD, LAMBDA -> {
                    for (Map.Entry<String, Object> f : c.fields.entrySet()) {
                        if (o.fields.containsKey(f.getKey())) {
                            work.add(new Object[] {f.getValue(), o.fields.get(f.getKey())});
                        }
                    }
                }
                case LIST, ARRAY, ATOMIC, OPTIONAL, SET -> {
                    if (c.items instanceof PrimitiveItems) {
                        continue; // no objects below
                    }
                    if (unordered(c)) {
                        for (int[] m : matchByContent(c, other, o, 1, memo)) {
                            work.add(new Object[] {c.items.get(m[0]), o.items.get(m[1])});
                        }
                    } else {
                        for (int i = 0; i < Math.min(c.items.size(), o.items.size()); i++) {
                            work.add(new Object[] {c.items.get(i), o.items.get(i)});
                        }
                    }
                }
                case MAP -> {
                    Map<Object, Object> values = leafKeyed(c);
                    for (int i = 0; i + 1 < o.items.size(); i += 2) {
                        Object key = o.items.get(i);
                        if (!(key instanceof Ref) && values.containsKey(key)) {
                            work.add(new Object[] {values.get(key), o.items.get(i + 1)});
                        }
                    }
                    List<int[]> keys = new ArrayList<>();
                    if (unordered(c)) {
                        keys = matchByContent(c, other, o, 2, memo);
                    } else {
                        for (int i = 0; i + 1 < Math.min(c.items.size(), o.items.size()); i += 2) {
                            keys.add(new int[] {i, i});
                        }
                    }
                    for (int[] m : keys) {
                        if (c.items.get(m[0]) instanceof Ref && o.items.get(m[1]) instanceof Ref) {
                            work.add(new Object[] {c.items.get(m[0]), o.items.get(m[1])});
                            work.add(new Object[] {c.items.get(m[0] + 1), o.items.get(m[1] + 1)});
                        }
                    }
                }
                default -> {}
            }
        }
    }

    /**
     * Positions of equal items (map: keys) holding objects in two collections whose order isn't
     * kept, each matched at most once.
     */
    private List<int[]> matchByContent(Node c, StateSnapshot other, Node o, int step, Comparisons memo) {
        List<int[]> matches = new ArrayList<>();
        List<Integer> candidates = new ArrayList<>();
        for (int j = 0; j < o.items.size(); j += step) {
            if (o.items.get(j) instanceof Ref) {
                candidates.add(j);
            }
        }
        long budget = MAX_UNORDERED_PAIRS;
        for (int i = 0; i < c.items.size() && !candidates.isEmpty(); i += step) {
            if (!(c.items.get(i) instanceof Ref)) {
                continue;
            }
            for (int k = 0; k < candidates.size() && budget-- > 0; k++) {
                if (equal(current, c.items.get(i), other, o.items.get(candidates.get(k)), memo)) {
                    matches.add(new int[] {i, candidates.remove(k)});
                    break;
                }
            }
        }
        return matches;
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
        if (!(cv instanceof Ref cr) || !(lv instanceof Ref lr)) {
            return mergeValues(cv, lv, bv);
        }
        // Once per pair of objects, also when reached on several paths; a pair reached again while
        // it is being merged (a cycle) is the object being updated in place.
        long key = ((long) cr.id() << 32) | (lr.id() & 0xffffffffL);
        Object known = pairResults.get(key);
        if (known != null) {
            return known;
        }
        if (!pairsInProgress.add(key)) {
            // Usually the object being updated in place. But an object moved here that refers to
            // itself from where the same other object was: that one stands for it here too.
            Object standsFor = objectFor.get(lr.id());
            return standsFor == null || standsFor == live.get(cr.id()) || (bv != ABSENT && !sameAsBase(cv, bv))
                    ? KEEP
                    : standsFor;
        }
        try {
            Object r = mergeValues(cv, lv, bv);
            pairResults.put(key, r);
            return r;
        } finally {
            pairsInProgress.remove(key);
        }
    }

    private Object mergeValues(Object cv, Object lv, Object bv) {
        if (cv instanceof Ref cr && current.node(cr).kind == Kind.OPAQUE) {
            // Infrastructure of this run (a runner, a thread...) stays, whatever the last run had
            // there: often null, as frameworks clear such fields when their run ends.
            return KEEP;
        }
        boolean otherObject = false;
        if (cv instanceof Ref cr && lv instanceof Ref lr) {
            Node c = current.node(cr);
            Node l = last.node(lr);
            otherObject = pairedElsewhere(c, l);
            if (!otherObject && sameShape(c, l) && (c.kind == Kind.OPAQUE || tryPair(c, l))) {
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
        if (!otherObject && equal(current, cv, last, lv, equalToLast) && sameObjects(cv, lv)) {
            if (cv instanceof Ref cr && lv instanceof Ref lr) {
                tryPair(current.node(cr), last.node(lr));
            }
            return KEEP;
        }
        if (bv != ABSENT && !sameAsBase(cv, bv)) {
            return KEEP; // the edited code produces something else now: the code wins
        }
        try {
            return replace(cv, lv, bv);
        } catch (Unrestorable e) {
            return KEEP;
        }
    }

    /** Pairs of equal values known to hold {@link #sameObjects}. */
    private final Set<Long> sameObjects = new HashSet<>();

    /**
     * Whether two equal values also hold objects that can stand for each other: where the app put an
     * equal copy in place of an object it moved, the moved one must not end up in both places.
     */
    private boolean sameObjects(Object cv, Object lv) {
        Set<Long> seen = new HashSet<>();
        ArrayDeque<Object[]> work = new ArrayDeque<>();
        work.add(new Object[] {cv, lv});
        Object[] w;
        while ((w = work.poll()) != null) {
            if (!(w[0] instanceof Ref cr) || !(w[1] instanceof Ref lr)) {
                continue;
            }
            long key = ((long) cr.id() << 32) | (lr.id() & 0xffffffffL);
            if (sameObjects.contains(key) || !seen.add(key)) {
                continue;
            }
            Node c = current.node(cr);
            Node l = last.node(lr);
            if (pairedElsewhere(c, l)) {
                return false;
            }
            for (Map.Entry<String, Object> f : c.fields.entrySet()) {
                work.add(new Object[] {f.getValue(), l.fields.get(f.getKey())});
            }
            if (!(c.items instanceof PrimitiveItems) && !unordered(c)) {
                for (int i = 0; i < Math.min(c.items.size(), l.items.size()); i++) {
                    work.add(new Object[] {c.items.get(i), l.items.get(i)});
                }
            }
        }
        sameObjects.addAll(seen);
        return true;
    }

    /**
     * Whether a value of this run is what the base had at the same place, so the code didn't change
     * it: equal, and not an object that stands for another object of the base.
     */
    private boolean sameAsBase(Object cv, Object bv) {
        if (cv instanceof Ref cr
                && bv instanceof Ref br
                && baseFor.get(cr.id()) instanceof Ref paired
                && paired.id() != br.id()) {
            return false;
        }
        return equal(current, cv, base, bv, equalToBase);
    }

    private static Object item(Node n, int i) {
        return i < n.items.size() ? n.items.get(i) : null;
    }

    private void mergeObject(Node c, Node l, Node b) {
        if (!merged.add(c.id)) {
            return;
        }
        Object target = live.get(c.id);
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
            if (keyedByIdentity(l)) {
                throw new Unrestorable();
            }
            if (c.kind == l.kind && c.type.equals(l.type) && !isUnmodifiable(c.type) && tryPair(c, l)) {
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
                        List<Object> items = mergedMapItems(c, l, b != null && sameShape(c, b) ? b : null);
                        objectFor.put(l.id, target);
                        @SuppressWarnings("unchecked")
                        Map<Object, Object> map = (Map<Object, Object>) target;
                        refills.add(() -> refill(map, items));
                        return KEEP;
                    }
                    case ARRAY -> {
                        if (c.items.size() == l.items.size() && l.items instanceof PrimitiveItems values) {
                            objectFor.put(l.id, target);
                            actions.add(() -> {
                                values.copyInto(target);
                                applied++;
                            });
                            return KEEP;
                        }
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
            if (l.kind == Kind.RECORD && sameShape(c, l)) {
                replacedRecords.putIfAbsent(l.id, live.get(c.id));
            }
        }
        return materialize(lv);
    }

    /**
     * By node of the last run, the record of this run it takes the place of: components that can't
     * be restored keep that one's value, as when a record is updated.
     */
    private final Map<Integer, Object> replacedRecords = new HashMap<>();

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
        if (type.equals(StateCapture.CONCURRENT_SET)) {
            return n.fields.containsKey(StateCapture.VIEW);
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
                Object bi = b != null && i < b.items.size() ? b.items.get(i) : ABSENT;
                Object item = mergeItem(cr, lr, bi);
                if (item != ABSENT) {
                    items.add(item);
                    continue;
                }
            }
            items.add(materialize(lv));
        }
        return items;
    }

    /**
     * An element of this run's collection updated to the element of the last run at the same place
     * (in place, or replaced by the merge), or {@link #ABSENT} when they don't correspond.
     */
    private Object mergeItem(Ref cr, Ref lr, Object bv) {
        Node ci = current.node(cr);
        Node li = last.node(lr);
        Object target = live.get(ci.id);
        if (!tryPair(ci, li)) {
            if (li.kind == Kind.RECORD && sameShape(ci, li)) {
                replacedRecords.putIfAbsent(li.id, target);
            }
            return ABSENT;
        }
        Object r = merge(cr, lr, bv);
        return r == KEEP ? target : r;
    }

    private List<Object> mergedMapItems(Node c, Node l, Node b) throws Unrestorable {
        Map<Object, Object> currentValues = leafKeyed(c);
        Map<Object, Object> baseValues = b == null ? Map.of() : leafKeyed(b);
        List<Object> items = new ArrayList<>(l.items.size());
        for (int i = 0; i + 1 < l.items.size(); i += 2) {
            Object key = l.items.get(i);
            Object lv = l.items.get(i + 1);
            items.add(materialize(key));
            Object cv = key instanceof Ref ? null : currentValues.get(key);
            if (cv instanceof Ref cr && lv instanceof Ref lr) {
                Object item = mergeItem(cr, lr, baseValues.getOrDefault(key, ABSENT));
                if (item != ABSENT) {
                    items.add(item);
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

    /**
     * Results of comparing pairs of nodes. A pair met again while it is being compared (a cycle) is
     * assumed to be equal; what was found equal under such an assumption is forgotten when the
     * assumption turns out wrong, or a changed object would count as unchanged.
     */
    static final class Comparisons {
        private static final int NONE = Integer.MAX_VALUE;

        /** An equal pair resting on assumptions about pairs begun as the {@code low}th to {@code high}th. */
        private record Tentative(long key, int low, int high) {}

        private final Map<Long, Boolean> known = new HashMap<>();
        /** Pairs being compared, with their depth. */
        private final Map<Long, Integer> open = new HashMap<>();

        private final Map<Long, Tentative> tentative = new HashMap<>();
        private final ArrayList<Tentative> trail = new ArrayList<>();

        /** The assumptions used so far by the pair being compared. */
        private int low = NONE;

        private int high = -1;

        /** The result for a pair, assumed or known, or null when it has to be compared. */
        Boolean lookup(long key) {
            Boolean result = known.get(key);
            if (result != null) {
                return result;
            }
            Integer depth = open.get(key);
            if (depth != null) {
                uses(depth, depth);
                return true;
            }
            Tentative t = tentative.get(key);
            if (t != null) {
                uses(t.low, t.high);
                return true;
            }
            return null;
        }

        private void uses(int from, int to) {
            low = Math.min(low, from);
            high = Math.max(high, to);
        }

        boolean compare(long key, java.util.function.BooleanSupplier comparison) {
            int depth = open.size();
            int mark = trail.size();
            int outerLow = low;
            int outerHigh = high;
            low = NONE;
            high = -1;
            open.put(key, depth);
            boolean equal = comparison.getAsBoolean();
            open.remove(key);
            if (!equal) {
                known.put(key, false);
                forget(mark, depth);
            } else if (low >= depth) {
                // Rests on nothing still open: this pair, and all that assumed it, are equal.
                known.put(key, true);
                List<Tentative> settled = trail.subList(mark, trail.size());
                for (Tentative t : settled) {
                    tentative.remove(t.key);
                    known.put(t.key, true);
                }
                settled.clear();
            } else {
                Tentative t = new Tentative(key, low, Math.min(high, depth - 1));
                tentative.put(key, t);
                trail.add(t);
                outerLow = Math.min(outerLow, t.low);
                outerHigh = Math.max(outerHigh, t.high);
            }
            low = outerLow;
            high = outerHigh;
            return equal;
        }

        /** Forgets the pairs found equal since {@code mark} that may rest on the one begun at {@code depth}. */
        private void forget(int mark, int depth) {
            int kept = mark;
            for (int i = mark; i < trail.size(); i++) {
                Tentative t = trail.get(i);
                if (t.high >= depth) {
                    tentative.remove(t.key);
                } else {
                    trail.set(kept++, t);
                }
            }
            trail.subList(kept, trail.size()).clear();
        }
    }

    static boolean equal(StateSnapshot sa, Object a, StateSnapshot sb, Object b, Comparisons memo) {
        if (!(a instanceof Ref ra) || !(b instanceof Ref rb)) {
            return Objects.equals(a, b);
        }
        // Multiplying by an odd constant is a bijection that spreads the bits: the pair itself would
        // hash to ra ^ rb, the same value for every pair of equal ids, and degrade the memo.
        long key = (((long) ra.id() << 32) | (rb.id() & 0xffffffffL)) * 0x9E3779B97F4A7C15L;
        Boolean known = memo.lookup(key);
        if (known != null) {
            return known;
        }
        return memo.compare(key, () -> equalNodes(sa, sa.node(ra), sb, sb.node(rb), memo));
    }

    private static boolean equalNodes(StateSnapshot sa, Node x, StateSnapshot sb, Node y, Comparisons memo) {
        boolean eq = x.kind == y.kind
                && x.type.equals(y.type)
                && Arrays.equals(x.bytes, y.bytes)
                && x.items.size() == y.items.size()
                && x.fields.keySet().equals(y.fields.keySet());
        if (eq) {
            eq = equalItems(sa, x, sb, y, memo) || (unordered(x) && equalUnordered(sa, x, sb, y, memo));
        }
        if (eq) {
            for (Map.Entry<String, Object> f : x.fields.entrySet()) {
                if (!equal(sa, f.getValue(), sb, y.fields.get(f.getKey()), memo)) {
                    eq = false;
                    break;
                }
            }
        }
        return eq;
    }

    private static boolean equalItems(StateSnapshot sa, Node x, StateSnapshot sb, Node y, Comparisons memo) {
        if (x.items instanceof PrimitiveItems p && y.items instanceof PrimitiveItems q) {
            return p.sameValues(q);
        }
        for (int i = 0; i < x.items.size(); i++) {
            if (!equal(sa, x.items.get(i), sb, y.items.get(i), memo)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Collections whose iteration order is not the same in two runs with the same contents: it
     * depends on hash codes (identity hash codes of the elements, of enum constants; the per-JVM salt
     * of {@code Set.of} and {@code Map.of}) or, for priority queues, on the history of the queue.
     */
    static boolean unordered(Node n) {
        String type = n.type;
        if (n.kind == Kind.LIST) {
            return type.endsWith("PriorityQueue") || type.endsWith("PriorityBlockingQueue");
        }
        if (n.kind != Kind.SET && n.kind != Kind.MAP) {
            return false;
        }
        return !type.contains("Linked")
                && !type.contains("Tree")
                && !type.contains("SkipList")
                && !type.contains("Enum")
                && !type.contains("Sorted")
                && !type.contains("Navigable")
                && !type.contains("Singleton")
                && !type.contains("Empty");
    }

    /** Most items compared pairwise in an unordered collection: beyond, it is taken as changed. */
    private static final int MAX_UNORDERED_PAIRS = 1 << 20;

    /**
     * The items (map: entries) of two unordered collections, matched regardless of order. Structural
     * equality is an equivalence, so matching each item with the first equal one left is exact.
     */
    private static boolean equalUnordered(StateSnapshot sa, Node x, StateSnapshot sb, Node y, Comparisons memo) {
        int step = x.kind == Kind.MAP ? 2 : 1;
        int n = x.items.size() / step;
        if ((long) n * n > MAX_UNORDERED_PAIRS) {
            return false;
        }
        boolean[] used = new boolean[n];
        for (int i = 0; i < n; i++) {
            boolean found = false;
            for (int j = 0; j < n && !found; j++) {
                if (used[j]) {
                    continue;
                }
                found = equal(sa, x.items.get(i * step), sb, y.items.get(j * step), memo)
                        && (step == 1 || equal(sa, x.items.get(i * step + 1), sb, y.items.get(j * step + 1), memo));
                used[j] = found;
            }
            if (!found) {
                return false;
            }
        }
        return true;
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
            Integer id = currentIds.get(existing);
            if (id != null) {
                // An object of this run standing for this one (found at the same place in the graph):
                // it gets the last run's contents, as at that place.
                Object r = merge(new Ref(id), v, baseFor.getOrDefault(id, ABSENT));
                return r == KEEP ? existing : r;
            }
            return existing;
        }
        if (n.kind != Kind.OBJECT && n.kind != Kind.RECORD && !restorable(v)) {
            // Containers are registered before their items (cycles through them): one that would
            // fail half-way must not be started, other references would get it half filled.
            throw new Unrestorable();
        }
        try {
            return switch (n.kind) {
                case OBJECT -> materializeObject(n);
                case RECORD -> materializeRecord(n);
                case LIST, SET -> materializeCollection(n);
                case MAP -> materializeMap(n);
                case ARRAY -> materializeArray(n);
                case VALUE -> register(n, deserialize(n.bytes));
                case ATOMIC -> materializeAtomic(n);
                case OPTIONAL -> {
                    enter(n);
                    try {
                        yield register(n, Optional.ofNullable(materialize(item(n, 0))));
                    } finally {
                        materializing.remove(n.id);
                    }
                }
                case LAMBDA, OPAQUE -> throw new Unrestorable();
            };
        } catch (Exception | LinkageError e) {
            objectFor.remove(n.id); // what it may have registered is incomplete
            throw new Unrestorable();
        }
    }

    /** Results of {@link #restorable}; a true one only when known outside of a cycle. */
    private final Map<Integer, Boolean> restorableMemo = new HashMap<>();

    private final Set<Integer> checking = new HashSet<>();

    /**
     * Whether a value of the last run can be had in this run: an object standing for it, or one
     * that can be created with all its contents. Fields of objects aren't required (one that can't
     * be restored keeps its default value); items of collections, arrays and the like are.
     */
    private boolean restorable(Object v) {
        if (StateCapture.isLeaf(v)) {
            return true;
        }
        if (v instanceof EnumValue e) {
            try {
                enumConstant(e);
                return true;
            } catch (Unrestorable u) {
                return false;
            }
        }
        Node n = last.node(v);
        if (objectFor.containsKey(n.id) || checking.contains(n.id)) {
            return true; // a cycle: decided where it started
        }
        Boolean known = restorableMemo.get(n.id);
        if (known != null) {
            return known;
        }
        checking.add(n.id);
        boolean ok;
        try {
            ok = switch (n.kind) {
                case LAMBDA, OPAQUE -> false;
                case OBJECT -> {
                    Class<?> type = load(n.type);
                    yield StateCapture.kindOf(type) == Kind.OBJECT && !type.isAnonymousClass() && !type.isLocalClass();
                }
                case RECORD -> load(n.type).isRecord();
                case VALUE -> true;
                case LIST, SET, MAP ->
                    !n.fields.containsKey(StateCapture.COMPARATOR)
                            && !keyedByIdentity(n)
                            && recreatable(n)
                            && itemsRestorable(n);
                case ARRAY -> load(n.type).isArray() && itemsRestorable(n);
                case ATOMIC, OPTIONAL -> itemsRestorable(n);
            };
        } catch (ClassNotFoundException | RuntimeException | LinkageError e) {
            ok = false;
        } finally {
            checking.remove(n.id);
        }
        if (!ok || checking.isEmpty()) {
            restorableMemo.put(n.id, ok);
        }
        return ok;
    }

    /**
     * An identity map with keys that are values (strings, numbers...): restored keys would be other
     * objects than the ones the app looks them up with.
     */
    private static boolean keyedByIdentity(Node n) {
        if (n.kind != Kind.MAP || !n.type.equals("java.util.IdentityHashMap")) {
            return false;
        }
        for (int i = 0; i < n.items.size(); i += 2) {
            Object key = n.items.get(i);
            if (key != null && !(key instanceof Ref) && !(key instanceof EnumValue)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a collection of this class can be created: what {@link #newInstance} and {@link #rebuild} can. */
    private boolean recreatable(Node n) throws ClassNotFoundException {
        if (n.type.equals(StateCapture.CONCURRENT_SET)) {
            return !n.fields.containsKey(StateCapture.VIEW);
        }
        if (HASHED_ONCE.contains(n.type)) {
            for (int i = 0; i < n.items.size(); i += n.kind == Kind.MAP ? 2 : 1) {
                if (n.items.get(i) instanceof Ref r && hashMayChange(objectFor.get(r.id()))) {
                    return false;
                }
            }
            return true;
        }
        if (REBUILT.contains(n.type)) {
            return true;
        }
        try {
            containerConstructor(load(n.type));
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static final Set<String> HASHED_ONCE = Set.of(
            "java.util.ImmutableCollections$Set12",
            "java.util.ImmutableCollections$SetN",
            "java.util.ImmutableCollections$Map1",
            "java.util.ImmutableCollections$MapN");

    /** The other classes {@link #rebuild} knows. */
    private static final Set<String> REBUILT = Stream.concat(
                    Stream.of(
                            "java.util.Arrays$ArrayList",
                            "java.util.ImmutableCollections$List12",
                            "java.util.ImmutableCollections$ListN"),
                    Stream.of(
                                    "EmptyList",
                                    "EmptySet",
                                    "EmptyMap",
                                    "SingletonList",
                                    "SingletonSet",
                                    "SingletonMap",
                                    "UnmodifiableCollection",
                                    "UnmodifiableList",
                                    "UnmodifiableRandomAccessList",
                                    "UnmodifiableSet",
                                    "UnmodifiableSortedSet",
                                    "UnmodifiableNavigableSet",
                                    "UnmodifiableSequencedCollection",
                                    "UnmodifiableSequencedSet",
                                    "UnmodifiableMap",
                                    "UnmodifiableSortedMap",
                                    "UnmodifiableNavigableMap",
                                    "UnmodifiableSequencedMap",
                                    "SynchronizedCollection",
                                    "SynchronizedList",
                                    "SynchronizedRandomAccessList",
                                    "SynchronizedSet",
                                    "SynchronizedSortedSet",
                                    "SynchronizedNavigableSet",
                                    "SynchronizedMap",
                                    "SynchronizedSortedMap",
                                    "SynchronizedNavigableMap")
                            .map("java.util.Collections$"::concat))
            .collect(Collectors.toUnmodifiableSet());

    private static Constructor<?> containerConstructor(Class<?> type) throws NoSuchMethodException {
        return StateCapture.isJdk(type) ? type.getConstructor() : type.getDeclaredConstructor();
    }

    private boolean itemsRestorable(Node n) {
        if (n.items instanceof PrimitiveItems) {
            return true;
        }
        for (Object item : n.items) {
            if (!restorable(item)) {
                return false;
            }
        }
        return true;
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
        enter(n);
        try {
            return materializeRecord(n, type);
        } finally {
            materializing.remove(n.id);
        }
    }

    private Object materializeRecord(Node n, Class<?> type) throws Exception {
        RecordComponent[] components = type.getRecordComponents();
        Object[] args = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        Object replaced = replacedRecords.get(n.id);
        for (int i = 0; i < components.length; i++) {
            String name = components[i].getName();
            types[i] = components[i].getType();
            Field field = replaced == null
                    ? null
                    : StateCapture.fields(replaced.getClass()).get(name);
            args[i] = defaultValue(types[i]);
            if (field != null && assignable(types[i], field.get(replaced))) {
                args[i] = field.get(replaced);
            }
            if (n.fields.containsKey(name)) {
                try {
                    Object value = materialize(n.fields.get(name));
                    if (assignable(types[i], value)) {
                        args[i] = value;
                    }
                } catch (Unrestorable ignored) {
                    // keeps the value above
                }
            }
        }
        Constructor<?> canonical = type.getDeclaredConstructor(types);
        canonical.setAccessible(true);
        return register(n, canonical.newInstance(args));
    }

    private Object materializeCollection(Node n) throws Exception {
        if (n.fields.containsKey(StateCapture.COMPARATOR)) {
            throw new Unrestorable(); // a new one would sort in natural order
        }
        Collection<Object> target = newInstance(n.type, Collection.class);
        if (target != null) {
            register(n, target);
            target.addAll(materializeItems(n));
            created.add(target);
            return target;
        }
        // No public constructor (unmodifiable, synchronized... JDK collections): an equivalent one.
        return register(n, rebuild(n, materializeItems(n)));
    }

    private Object materializeMap(Node n) throws Exception {
        if (n.fields.containsKey(StateCapture.COMPARATOR)) {
            throw new Unrestorable(); // a new one would sort in natural order
        }
        Map<Object, Object> target = newInstance(n.type, Map.class);
        if (target != null) {
            register(n, target);
            List<Object> items = materializeItems(n);
            for (int i = 0; i + 1 < items.size(); i += 2) {
                target.put(items.get(i), items.get(i + 1));
            }
            created.add(target);
            return target;
        }
        return register(n, rebuild(n, materializeItems(n)));
    }

    private final Set<Integer> materializing = new HashSet<>();

    /**
     * Marks an immutable object (record, optional, unmodifiable collection) as being created. It can
     * only be created after its contents: reached again through them (a cycle), it can't be had, and
     * creating a second one would split what was one object.
     */
    private void enter(Node n) throws Unrestorable {
        if (!materializing.add(n.id)) {
            throw new Unrestorable();
        }
    }

    private List<Object> materializeItems(Node n) throws Unrestorable {
        enter(n);
        try {
            List<Object> items = new ArrayList<>(n.items.size());
            for (Object item : n.items) {
                items.add(materialize(item));
            }
            return items;
        } finally {
            materializing.remove(n.id);
        }
    }

    /**
     * Hashed and sorted collections created by the restore: elements that are objects of this run
     * get their fields written after the collection was filled, so it is filled again then.
     */
    private final List<Object> created = new ArrayList<>();

    /**
     * An equivalent of a JDK collection without a public constructor: the same class, around a new
     * collection of a kind that keeps the order of the items. Anything else is not recreated.
     */
    private Object rebuild(Node n, List<Object> items) throws Unrestorable {
        String type = n.type;
        boolean nulls = items.contains(null);
        if (type.equals("java.util.Arrays$ArrayList")) {
            return Arrays.asList(items.toArray());
        }
        if (type.equals("java.util.ImmutableCollections$List12")
                || type.equals("java.util.ImmutableCollections$ListN")) {
            return nulls ? new ArrayList<>(items).stream().toList() : List.copyOf(items);
        }
        if (HASHED_ONCE.contains(type)) {
            // Hashed once and for all: not with elements whose fields the restore writes later.
            for (int i = 0; i < items.size(); i += n.kind == Kind.MAP ? 2 : 1) {
                if (nulls || hashMayChange(items.get(i))) {
                    throw new Unrestorable();
                }
            }
            return n.kind == Kind.MAP ? Map.copyOf(pairs(items, new LinkedHashMap<>())) : Set.copyOf(items);
        }
        String prefix = "java.util.Collections$";
        if (!type.startsWith(prefix)) {
            throw new Unrestorable();
        }
        String name = type.substring(prefix.length());
        Object result = switch (name) {
            case "EmptyList" -> items.isEmpty() ? Collections.emptyList() : null;
            case "EmptySet" -> items.isEmpty() ? Collections.emptySet() : null;
            case "EmptyMap" -> items.isEmpty() ? Collections.emptyMap() : null;
            case "SingletonList" -> items.size() == 1 ? Collections.singletonList(items.get(0)) : null;
            case "SingletonSet" -> items.size() == 1 ? Collections.singleton(items.get(0)) : null;
            case "SingletonMap" -> items.size() == 2 ? Collections.singletonMap(items.get(0), items.get(1)) : null;
            case "UnmodifiableCollection" -> Collections.unmodifiableCollection(inner(new ArrayList<>(), items));
            case "UnmodifiableList" -> Collections.unmodifiableList(inner(new java.util.LinkedList<>(), items));
            case "UnmodifiableRandomAccessList" -> Collections.unmodifiableList(inner(new ArrayList<>(), items));
            case "UnmodifiableSet" -> Collections.unmodifiableSet(inner(new LinkedHashSet<>(), items));
            case "UnmodifiableSortedSet" -> Collections.unmodifiableSortedSet(inner(new TreeSet<>(), items));
            case "UnmodifiableNavigableSet" -> Collections.unmodifiableNavigableSet(inner(new TreeSet<>(), items));
            case "UnmodifiableSequencedCollection" ->
                Collections.unmodifiableSequencedCollection(inner(new ArrayList<>(), items));
            case "UnmodifiableSequencedSet" ->
                Collections.unmodifiableSequencedSet(inner(new LinkedHashSet<>(), items));
            case "UnmodifiableMap" -> Collections.unmodifiableMap(inner(new LinkedHashMap<>(), items));
            case "UnmodifiableSortedMap" -> Collections.unmodifiableSortedMap(inner(new TreeMap<>(), items));
            case "UnmodifiableNavigableMap" -> Collections.unmodifiableNavigableMap(inner(new TreeMap<>(), items));
            case "UnmodifiableSequencedMap" ->
                Collections.unmodifiableSequencedMap(inner(new LinkedHashMap<>(), items));
            case "SynchronizedCollection" -> Collections.synchronizedCollection(inner(new ArrayList<>(), items));
            case "SynchronizedList" -> Collections.synchronizedList(inner(new java.util.LinkedList<>(), items));
            case "SynchronizedRandomAccessList" -> Collections.synchronizedList(inner(new ArrayList<>(), items));
            case "SynchronizedSet" -> Collections.synchronizedSet(inner(new LinkedHashSet<>(), items));
            case "SynchronizedSortedSet" -> Collections.synchronizedSortedSet(inner(new TreeSet<>(), items));
            case "SynchronizedNavigableSet" -> Collections.synchronizedNavigableSet(inner(new TreeSet<>(), items));
            case "SynchronizedMap" -> Collections.synchronizedMap(inner(new LinkedHashMap<>(), items));
            case "SynchronizedSortedMap" -> Collections.synchronizedSortedMap(inner(new TreeMap<>(), items));
            case "SynchronizedNavigableMap" -> Collections.synchronizedNavigableMap(inner(new TreeMap<>(), items));
            default -> null; // checked collections, views, queues as stacks...
        };
        if (result == null) {
            throw new Unrestorable();
        }
        return result;
    }

    /** Whether the hash code of an object of this run may change when the restore writes its fields. */
    private boolean hashMayChange(Object o) {
        if (o == null || !currentIds.containsKey(o)) {
            return false; // a value, or created by the restore with its final contents
        }
        try {
            if (o.getClass().getMethod("hashCode").getDeclaringClass() == Object.class) {
                return false; // identity hash code
            }
            if (o instanceof Record) {
                for (Field f : StateCapture.fields(o.getClass()).values()) {
                    Object v = f.get(o);
                    if (!StateCapture.isLeaf(v) && !(v instanceof Enum<?>)) {
                        return true;
                    }
                }
                return false;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            return true;
        }
        return true;
    }

    private <C extends Collection<Object>> C inner(C collection, List<Object> items) {
        collection.addAll(items);
        created.add(collection);
        return collection;
    }

    private <M extends Map<Object, Object>> M inner(M map, List<Object> items) {
        created.add(pairs(items, map));
        return map;
    }

    private static <M extends Map<Object, Object>> M pairs(List<Object> items, M map) {
        for (int i = 0; i + 1 < items.size(); i += 2) {
            map.put(items.get(i), items.get(i + 1));
        }
        return map;
    }

    /** A new empty container of the named class through its no-arg constructor, or null if it has none. */
    @SuppressWarnings("unchecked")
    private <T> T newInstance(String typeName, Class<?> expected) throws ClassNotFoundException {
        Class<?> type = load(typeName);
        if (!expected.isAssignableFrom(type)) {
            return null;
        }
        if (typeName.equals(StateCapture.CONCURRENT_SET)) {
            return (T) ConcurrentHashMap.newKeySet();
        }
        try {
            Constructor<?> ctor = containerConstructor(type);
            ctor.setAccessible(true);
            return (T) ctor.newInstance();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private Object materializeArray(Node n) throws Exception {
        if (n.items instanceof PrimitiveItems values) {
            return register(n, values.toPrimitiveArray());
        }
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
            // No array larger than the bytes could hold either: a damaged length would allocate
            // gigabytes.
            in.setObjectInputFilter(info -> info.arrayLength() > Math.max(bytes.length, 1 << 16) || info.depth() > 20
                    ? ObjectInputFilter.Status.REJECTED
                    : info.serialClass() == null
                            ? ObjectInputFilter.Status.UNDECIDED
                            : StateCapture.isValueClass(info.serialClass())
                                    ? ObjectInputFilter.Status.ALLOWED
                                    : ObjectInputFilter.Status.REJECTED);
            return in.readObject();
        }
    }

    private Object materializeAtomic(Node n) throws Unrestorable {
        if (n.type.equals(AtomicReference.class.getName())) {
            // Registered before its value, which may lead back to it (a cycle).
            AtomicReference<Object> reference = new AtomicReference<>();
            register(n, reference);
            reference.set(materialize(item(n, 0)));
            return reference;
        }
        return register(n, newAtomic(n.type, item(n, 0)));
    }

    private static Object newAtomic(String type, Object value) throws Unrestorable {
        return switch (type) {
            case "java.util.concurrent.atomic.AtomicInteger" -> new AtomicInteger((Integer) value);
            case "java.util.concurrent.atomic.AtomicLong" -> new AtomicLong((Long) value);
            case "java.util.concurrent.atomic.AtomicBoolean" -> new AtomicBoolean((Boolean) value);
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
