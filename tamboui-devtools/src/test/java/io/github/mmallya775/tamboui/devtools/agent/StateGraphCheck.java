package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Kind;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Node;
import io.github.mmallya775.tamboui.devtools.agent.StateSnapshot.Ref;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.concurrent.PriorityBlockingQueue;

/** Checks for the state restore fuzz tests. Each returns null when fine, else what is wrong. */
final class StateGraphCheck {

    private StateGraphCheck() {}

    /**
     * Whether two snapshots describe the same graph: same values, and the same sharing of objects
     * (a one-to-one mapping between their nodes). Items of collections without a defined order are
     * matched by content.
     */
    static String isomorphic(StateSnapshot expected, StateSnapshot actual) {
        if (expected.roots.size() != actual.roots.size()) {
            return "root count " + expected.roots.size() + " vs " + actual.roots.size();
        }
        Map<Integer, Integer> e2a = new HashMap<>();
        Map<Integer, Integer> a2e = new HashMap<>();
        ArrayDeque<Object[]> work = new ArrayDeque<>();
        for (int i = 0; i < expected.roots.size(); i++) {
            work.add(new Object[] {"root" + i, expected.roots.get(i), actual.roots.get(i)});
        }
        Object[] w;
        while ((w = work.poll()) != null) {
            String path = (String) w[0];
            Object ev = w[1];
            Object av = w[2];
            if (!(ev instanceof Ref er) || !(av instanceof Ref ar)) {
                if (!Objects.equals(ev, av)) {
                    return path + ": expected " + show(ev) + " but was " + show(av);
                }
                continue;
            }
            Integer mapped = e2a.get(er.id());
            Integer back = a2e.get(ar.id());
            if (mapped != null || back != null) {
                if (!Objects.equals(mapped, ar.id()) || !Objects.equals(back, er.id())) {
                    return path + ": sharing differs (expected node " + er.id() + " maps to " + mapped
                            + ", actual node " + ar.id() + " maps back to " + back + ")";
                }
                continue;
            }
            e2a.put(er.id(), ar.id());
            a2e.put(ar.id(), er.id());
            Node e = expected.node(er);
            Node a = actual.node(ar);
            if (e.kind != a.kind || !e.type.equals(a.type)) {
                return path + ": expected " + e + " but was " + a;
            }
            if (!Arrays.equals(e.bytes, a.bytes)) {
                return path + ": serialized value differs (" + e + ")";
            }
            if (!e.fields.keySet().equals(a.fields.keySet())) {
                return path + ": fields " + e.fields.keySet() + " vs " + a.fields.keySet();
            }
            for (String f : e.fields.keySet()) {
                work.add(new Object[] {path + "." + f, e.fields.get(f), a.fields.get(f)});
            }
            if (e.items.size() != a.items.size()) {
                return path + ": " + e + " has " + e.items.size() + " items but " + a.items.size() + " were restored";
            }
            int step = e.kind == Kind.MAP ? 2 : 1;
            List<Integer> eo = order(expected, e, step);
            List<Integer> ao = order(actual, a, step);
            for (int i = 0; i < eo.size(); i++) {
                for (int j = 0; j < step; j++) {
                    work.add(new Object[] {
                        path + "[" + i + (j == 1 ? "=" : "") + "]",
                        e.items.get(eo.get(i) + j),
                        a.items.get(ao.get(i) + j)
                    });
                }
            }
        }
        return null;
    }

    /** Item (or key) positions, in iteration order, or sorted by content where the order is undefined. */
    private static List<Integer> order(StateSnapshot s, Node n, int step) {
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < n.items.size(); i += step) {
            positions.add(i);
        }
        if (unordered(n)) {
            Map<Integer, String> prints = new HashMap<>();
            for (int i : positions) {
                String print = fingerprint(s, n.items.get(i), 3);
                prints.put(i, step == 2 ? print + "=" + fingerprint(s, n.items.get(i + 1), 3) : print);
            }
            positions.sort(Comparator.comparing(prints::get));
        }
        return positions;
    }

    /**
     * Collections whose iteration order isn't kept: hashed ones (identity hash codes differ between
     * runs), and sorted ones, whose order the restore must re-establish (checked by {@link
     * #invariants}).
     */
    static boolean unordered(Node n) {
        if (n.kind == Kind.LIST) {
            return n.type.contains("PriorityQueue") || n.type.contains("PriorityBlockingQueue");
        }
        return (n.kind == Kind.SET || n.kind == Kind.MAP) && !n.type.contains("Linked");
    }

    static String fingerprint(StateSnapshot s, Object v, int depth) {
        if (!(v instanceof Ref r)) {
            return v == null ? "null" : v.getClass().getSimpleName() + ":" + v;
        }
        Node n = s.node(r);
        StringBuilder b = new StringBuilder(n.kind + " " + n.type);
        if (n.fields.containsKey("id")) {
            b.append(" #").append(n.fields.get("id"));
        }
        if (n.bytes != null) {
            b.append(" bytes").append(Arrays.hashCode(n.bytes));
        }
        if (depth > 0) {
            b.append('{');
            n.fields.forEach((k, f) ->
                    b.append(k).append('=').append(fingerprint(s, f, depth - 1)).append(','));
            List<String> items = new ArrayList<>();
            for (Object item : n.items) {
                items.add(fingerprint(s, item, depth - 1));
            }
            if (unordered(n)) {
                items.sort(null);
            }
            b.append(items).append('}');
        }
        return b.toString();
    }

    /** Tells items apart without looking into what may differ: objects by id, records by their values. */
    private static String shallow(StateSnapshot s, Object v) {
        return v instanceof Ref r && s.node(r).kind == Kind.RECORD ? fingerprint(s, v, 1) : fingerprint(s, v, 0);
    }

    private static String show(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName() + " " + v;
    }

    /** The value a slot of an object created by the restore keeps when its value is skipped. */
    private static final Object DEFAULT = new Object();

    /**
     * The relaxed check, where some objects can't be restored: every slot of the merged graph holds
     * either what it held in the last run, or (a skip) what it held before the merge, or for objects
     * the restore created, the default value. Objects and collections are compared slot by slot.
     *
     * @param before the capture of this run before the merge
     * @param after  the capture of this run after the merge
     * @param skips  receives the paths of skipped slots
     */
    static String restoredOrKept(
            StateSnapshot base, StateSnapshot last, StateCapture before, StateCapture after, List<String> skips) {
        Map<Object, Integer> beforeIds = new IdentityHashMap<>();
        for (int i = 0; i < before.live.size(); i++) {
            beforeIds.putIfAbsent(before.live.get(i), i);
        }
        StateSnapshot b = before.snapshot;
        StateSnapshot a = after.snapshot;
        Map<Long, Boolean> memo = new HashMap<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        ArrayDeque<Object[]> work = new ArrayDeque<>();
        for (int i = 0; i < Math.min(last.roots.size(), a.roots.size()); i++) {
            work.add(new Object[] {"root" + i, last.roots.get(i), a.roots.get(i), b.roots.get(i)});
        }
        Object[] w;
        while ((w = work.poll()) != null) {
            String path = (String) w[0];
            Object lv = w[1];
            Object av = w[2];
            Object kept = w[3];
            if (equal(last, lv, a, av, memo)) {
                continue;
            }
            if (lv instanceof Ref lr && av instanceof Ref ar) {
                Node l = last.node(lr);
                Node an = a.node(ar);
                if (l.kind == an.kind && l.type.equals(an.type) && l.kind != Kind.OPAQUE) {
                    if (!seen.add(((long) lr.id() << 32) | ar.id())) {
                        continue;
                    }
                    if (existing(after, ar, beforeIds) != null
                            && identity(a, an) == null
                            && sameAsKept(av, kept, after, before)
                            && standsForAnother(last, l, a, ar)) {
                        skips.add(path);
                        continue;
                    }
                    // what this object's own slots hold when skipped
                    Integer existed = beforeIds.get(after.live.get(ar.id()));
                    Ref other = existed == null ? null : sameObject(b, b.nodes.get(existed), base, last);
                    if (other != null && other.id() == lr.id()) {
                        other = null;
                    }
                    if (other != null && sameAsKept(av, kept, after, before)) {
                        // The slot kept its object, which is another one of the last run: it is
                        // compared with that one.
                        skips.add(path);
                        work.add(new Object[] {path, other, av, kept});
                        continue;
                    }
                    Node keptNode = existed != null
                            ? b.nodes.get(existed)
                            : an.kind == Kind.RECORD
                                            && kept instanceof Ref kr
                                            && b.node(kr).type.equals(an.type)
                                    ? b.node(kr) // a record rebuilt from the one it replaces
                                    : null;
                    switch (l.kind) {
                        case OBJECT, RECORD, LAMBDA -> {
                            for (String f : an.fields.keySet()) {
                                if (l.fields.containsKey(f)) {
                                    Object k = keptNode != null ? keptNode.fields.get(f) : DEFAULT;
                                    if (existed == null
                                            && an.kind == Kind.RECORD
                                            && !equal(last, l.fields.get(f), a, an.fields.get(f), memo)
                                            && heldByARecord(before, an.type, f, after, an.fields.get(f))) {
                                        // of the record it took the place of, maybe at another place
                                        skips.add(path + "." + f);
                                        continue;
                                    }
                                    work.add(new Object[] {path + "." + f, l.fields.get(f), an.fields.get(f), k});
                                }
                            }
                            continue;
                        }
                        default -> {
                            if (l.items.size() == an.items.size() && unordered(l)) {
                                // items (map: entries) matched by a shallow fingerprint of the item (key)
                                int step = l.kind == Kind.MAP ? 2 : 1;
                                Map<String, Integer> keptAt = new HashMap<>();
                                Map<String, Integer> afterAt = new HashMap<>();
                                for (int i = 0; keptNode != null && i < keptNode.items.size(); i += step) {
                                    keptAt.put(shallow(b, keptNode.items.get(i)), i);
                                }
                                for (int i = 0; i < an.items.size(); i += step) {
                                    afterAt.put(shallow(a, an.items.get(i)), i);
                                }
                                boolean matched = afterAt.size() * step == an.items.size();
                                for (int i = 0; matched && i < l.items.size(); i += step) {
                                    String print = shallow(last, l.items.get(i));
                                    Integer j = afterAt.get(print);
                                    Integer k = keptAt.get(print);
                                    if (j == null) {
                                        matched = false;
                                        break;
                                    }
                                    for (int x = 0; x < step; x++) {
                                        work.add(new Object[] {
                                            path + "{" + print + "}" + (x == 1 ? "=" : ""),
                                            l.items.get(i + x),
                                            an.items.get(j + x),
                                            k != null ? keptNode.items.get(k + x) : DEFAULT
                                        });
                                    }
                                }
                                if (matched) {
                                    continue;
                                }
                            }
                            if (l.items.size() == an.items.size() && !unordered(l)) {
                                for (int i = 0; i < l.items.size(); i++) {
                                    Object k = keptNode != null && i < keptNode.items.size()
                                            ? keptNode.items.get(i)
                                            : DEFAULT;
                                    work.add(new Object[] {path + "[" + i + "]", l.items.get(i), an.items.get(i), k});
                                }
                                continue;
                            }
                        }
                    }
                }
            }
            if (sameAsKept(av, kept, after, before)) {
                skips.add(path);
                continue;
            }
            if (av instanceof Ref ar
                    && a.node(ar).kind == Kind.OPAQUE
                    && a.node(ar).type.contains("SubList")) {
                skips.add(path); // a view of a list whose size the restore changed: Java refuses it
                continue;
            }
            Integer existed = av instanceof Ref ar0 ? beforeIds.get(after.live.get(ar0.id())) : null;
            if (existed != null
                    && lv instanceof Ref lr0
                    && last.node(lr0).type.equals(b.nodes.get(existed).type)
                    && (equal(b, new Ref(existed), a, av, new HashMap<>())
                            || sameItems(b.nodes.get(existed), a.node((Ref) av), before, after))) {
                // the right object, its contents left as the code made them
                skips.add(path + " (contents)");
                continue;
            }
            if (av instanceof Ref ar && kept instanceof Ref kr && equal(b, kr, a, ar, new HashMap<>())) {
                // the same contents as before the merge: a collection left as the code made it
                skips.add(path);
                continue;
            }
            return path + ": neither the last run's value " + describe(last, lv) + " nor the kept "
                    + (kept == DEFAULT ? "default" : describe(b, kept)) + " but " + describe(a, av);
        }
        return null;
    }

    /**
     * The object of the last run that the code created as it created this one: told by the ids,
     * as the order of nodes differs between runs (identity hash codes). Null when it isn't known.
     */
    private static Ref sameObject(StateSnapshot before, Node node, StateSnapshot base, StateSnapshot last) {
        String identity = identity(before, node);
        for (Node n : last.nodes) {
            if (identity != null && n.origin >= 0 && identity.equals(identity(base, base.nodes.get(n.origin)))) {
                return new Ref(n.id);
            }
        }
        return null;
    }

    private static Integer existing(StateCapture after, Ref ref, Map<Object, Integer> beforeIds) {
        return beforeIds.get(after.live.get(ref.id()));
    }

    /** Whether an object without an id was restored as another one that existed when the last run started. */
    private static boolean standsForAnother(StateSnapshot last, Node l, StateSnapshot a, Ref ar) {
        for (Node n : last.nodes) {
            if (n != l
                    && n.origin >= 0
                    && n.type.equals(l.type)
                    && n.items.size() == a.node(ar).items.size()) {
                return true;
            }
        }
        return false;
    }

    /** The class and id of an object, for a lambda those of what it captured. */
    private static String identity(StateSnapshot s, Node n) {
        if (n.kind == Kind.LAMBDA) {
            for (Object captured : n.fields.values()) {
                if (captured instanceof Ref r && s.node(r).fields.containsKey("id")) {
                    return n.type + " of " + identity(s, s.node(r));
                }
            }
            return null;
        }
        return n.fields.containsKey("id") ? n.type + "#" + n.fields.get("id") : null;
    }

    private static boolean heldByARecord(
            StateCapture before, String type, String component, StateCapture after, Object value) {
        for (Node n : before.snapshot.nodes) {
            if (n.kind == Kind.RECORD
                    && n.type.equals(type)
                    && sameAsKept(value, n.fields.get(component), after, before)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a collection holds the same objects (by identity) as before the merge. */
    private static boolean sameItems(Node before, Node after, StateCapture b, StateCapture a) {
        if (before.items.size() != after.items.size() || !before.fields.keySet().equals(after.fields.keySet())) {
            return false;
        }
        List<Object> left = new ArrayList<>();
        List<Object> right = new ArrayList<>();
        for (int i = 0; i < before.items.size(); i++) {
            left.add(before.items.get(i) instanceof Ref r ? b.live.get(r.id()) : before.items.get(i));
            right.add(after.items.get(i) instanceof Ref r ? a.live.get(r.id()) : after.items.get(i));
        }
        if (!unordered(before)) {
            for (int i = 0; i < left.size(); i++) {
                if (!(left.get(i) == right.get(i)
                        || (isLeafValue(left.get(i)) && Objects.equals(left.get(i), right.get(i))))) {
                    return false;
                }
            }
            return true;
        }
        for (Object o : left) {
            boolean found = false;
            for (int j = 0; j < right.size() && !found; j++) {
                if (right.get(j) == o || (isLeafValue(o) && Objects.equals(o, right.get(j)))) {
                    right.remove(j);
                    found = true;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLeafValue(Object o) {
        return StateCapture.isLeaf(o) || o instanceof StateSnapshot.EnumValue;
    }

    private static boolean sameAsKept(Object av, Object kept, StateCapture after, StateCapture before) {
        if (kept == DEFAULT) {
            return av == null
                    || av.equals(0)
                    || av.equals(0L)
                    || av.equals(false)
                    || av.equals(0.0)
                    || av.equals(0.0f)
                    || av.equals('\0')
                    || av.equals((byte) 0)
                    || av.equals((short) 0);
        }
        if (av instanceof Ref ar && kept instanceof Ref kr) {
            return after.live.get(ar.id()) == before.live.get(kr.id());
        }
        return Objects.equals(av, kept);
    }

    private static String describe(StateSnapshot s, Object v) {
        return v instanceof Ref r ? s.node(r) + fingerprint(s, v, 2) : show(v);
    }

    /** Structural equality across snapshots (sharing ignored), unordered collections by content. */
    static boolean equal(StateSnapshot sa, Object a, StateSnapshot sb, Object b, Map<Long, Boolean> memo) {
        if (!(a instanceof Ref ra) || !(b instanceof Ref rb)) {
            return Objects.equals(a, b);
        }
        long key = ((long) ra.id() << 32) | (rb.id() & 0xffffffffL);
        Boolean known = memo.get(key);
        if (known != null) {
            return known;
        }
        Map<Long, Boolean> before = new HashMap<>(memo);
        memo.put(key, true);
        Node x = sa.node(ra);
        Node y = sb.node(rb);
        boolean eq = x.kind == y.kind
                && x.type.equals(y.type)
                && Arrays.equals(x.bytes, y.bytes)
                && x.items.size() == y.items.size()
                && x.fields.keySet().equals(y.fields.keySet());
        if (eq) {
            int step = x.kind == Kind.MAP ? 2 : 1;
            List<Integer> xo = order(sa, x, step);
            List<Integer> yo = order(sb, y, step);
            for (int i = 0; eq && i < xo.size(); i++) {
                for (int j = 0; eq && j < step; j++) {
                    eq = equal(sa, x.items.get(xo.get(i) + j), sb, y.items.get(yo.get(i) + j), memo);
                }
            }
        }
        if (eq) {
            for (Map.Entry<String, Object> f : x.fields.entrySet()) {
                if (!equal(sa, f.getValue(), sb, y.fields.get(f.getKey()), memo)) {
                    eq = false;
                    break;
                }
            }
        }
        if (!eq) {
            // what was found equal in between may rest on this pair being equal
            memo.entrySet().removeIf(e -> e.getValue() && !before.containsKey(e.getKey()));
        }
        memo.put(key, eq);
        return eq;
    }

    /**
     * Hashed collections find each of their elements, sorted ones iterate in order, priority queues
     * are heaps: what a restore that wrote into elements after adding them would break.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static String invariants(List<Object> objects) {
        for (Object o : objects) {
            try {
                switch (o) {
                    case IdentityHashMap<?, ?> m -> {}
                    case SortedMap m -> {
                        String r = sorted(m.keySet(), m.comparator(), o);
                        if (r != null) {
                            return r;
                        }
                        for (Object k : m.keySet()) {
                            if (!m.containsKey(k)) {
                                return "sorted map doesn't find its key " + k + ": " + o;
                            }
                        }
                        if (new java.util.HashSet<>(m.keySet()).size() != m.size()) {
                            return "sorted map holds equal keys: " + m.keySet();
                        }
                    }
                    case Map m -> {
                        int count = 0;
                        for (Object k : m.keySet()) {
                            count++;
                            if (!m.containsKey(k)) {
                                return "map doesn't find its key " + k + " ("
                                        + o.getClass().getName() + ")";
                            }
                        }
                        if (count != m.size()) {
                            return "map size " + m.size() + " but " + count + " keys";
                        }
                        if (new java.util.HashSet<>(m.keySet()).size() != m.size()) {
                            return "map holds equal keys: " + m.keySet();
                        }
                    }
                    case SortedSet s -> {
                        String r = sorted(s, s.comparator(), o);
                        if (r != null) {
                            return r;
                        }
                        for (Object e : s) {
                            if (!s.contains(e)) {
                                return "sorted set doesn't find its element " + e;
                            }
                        }
                    }
                    case PriorityQueue q -> {
                        String r = heap(q.toArray(), q.comparator());
                        if (r != null) {
                            return r;
                        }
                    }
                    case PriorityBlockingQueue q -> {
                        String r = heap(q.toArray(), q.comparator());
                        if (r != null) {
                            return r;
                        }
                    }
                    case java.util.Set s -> {
                        if (new java.util.HashSet<>(s).size() != s.size()) {
                            return "set holds equal elements: " + s;
                        }
                        for (Object e : s) {
                            if (!s.contains(e)) {
                                return "set doesn't find its element " + e + " ("
                                        + o.getClass().getName() + ")";
                            }
                        }
                    }
                    default -> {}
                }
            } catch (ClassCastException e) {
                if (!o.getClass().getName().contains("SubMap")) {
                    return "checking " + o.getClass().getName() + " threw " + e;
                }
                // a range of a map that now has keys of another class: no typed app does that
            } catch (RuntimeException e) {
                return "checking " + o.getClass().getName() + " threw " + e;
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String sorted(Collection<?> items, Comparator c, Object owner) {
        Comparator cmp = c != null ? c : Comparator.naturalOrder();
        Iterator<?> it = items.iterator();
        Object prev = null;
        boolean first = true;
        while (it.hasNext()) {
            Object next = it.next();
            if (!first && cmp.compare(prev, next) >= 0) {
                return "out of order: " + prev + " before " + next + " in "
                        + owner.getClass().getName();
            }
            prev = next;
            first = false;
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String heap(Object[] a, Comparator c) {
        Comparator cmp = c != null ? c : Comparator.naturalOrder();
        for (int i = 1; i < a.length; i++) {
            if (cmp.compare(a[(i - 1) / 2], a[i]) > 0) {
                return "priority queue is not a heap at " + i + ": " + Arrays.toString(a);
            }
        }
        return null;
    }

    /** Every node, one per line (debugging a failing seed). */
    static String dump(StateSnapshot s) {
        StringBuilder b = new StringBuilder("roots " + s.roots + "\n");
        for (Node n : s.nodes) {
            b.append(n.id).append(' ').append(n.kind).append(' ').append(n.type);
            if (!n.fields.isEmpty()) {
                b.append(' ').append(n.fields);
            }
            if (!n.items.isEmpty()) {
                b.append(' ').append(n.items);
            }
            b.append('\n');
        }
        return b.toString().replaceAll("[\\p{Cntrl}&&[^\n]]|[\\p{Cs}]", "?");
    }
}
