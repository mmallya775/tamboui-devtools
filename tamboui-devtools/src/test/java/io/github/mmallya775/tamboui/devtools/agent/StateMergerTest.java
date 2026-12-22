package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * The three-way restore: base (how the last run started), last (how it ended) and the current run's
 * fresh objects. Snapshots always go through the binary form, as they do between two JVMs.
 */
class StateMergerTest {

    enum Mode {
        BROWSE,
        EDIT
    }

    record Point(int x, int y) {}

    static class Item {
        String name;
        boolean done;

        Item(String name) {
            this.name = name;
        }
    }

    static class AppState {
        int count;
        long total;
        double ratio = 0.5;
        char key = 'a';
        String filter = "";
        String title = "Todo";
        Mode mode = Mode.BROWSE;
        Integer boxed;
        int[] scores = new int[3];
        String[] tags = {"a", "b"};
        List<Item> items = new ArrayList<>();
        Map<String, Integer> visits = new HashMap<>();
        Set<String> selected = new LinkedHashSet<>();
        List<String> fixed = List.of("x");
        Point cursor = new Point(0, 0);
        List<Point> marks = new ArrayList<>();
        final AtomicInteger clicks = new AtomicInteger();
        Optional<String> note = Optional.empty();
        LocalDate day = LocalDate.of(2026, 1, 1);
        BigDecimal amount = BigDecimal.ZERO;
        final int finalCount;
        Item current;
        Item alsoCurrent;
        AppState self;

        AppState() {
            this.finalCount = Integer.parseInt("0");
        }
    }

    private static StateSnapshot snap(Object... roots) {
        return roundTrip(StateCapture.capture(Arrays.asList(roots)).snapshot);
    }

    /** A capture of the run's start, as AutoRestore takes it: {@link #snapLast} matches objects with it. */
    private static StateCapture start(Object... roots) {
        return StateCapture.capture(Arrays.asList(roots));
    }

    private static StateSnapshot snapLast(StateCapture start, Object... roots) {
        return roundTrip(StateCapture.capture(Arrays.asList(roots), Long.MAX_VALUE / 2, start.identities()).snapshot);
    }

    private static StateSnapshot roundTrip(StateSnapshot s) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            s.write(new DataOutputStream(bytes));
            return StateSnapshot.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static int restore(StateSnapshot base, StateSnapshot last, Object... roots) {
        return StateMerger.merge(
                StateCapture.capture(Arrays.asList(roots)), base, last, StateMergerTest.class.getClassLoader());
    }

    /** Simulates "the last run used another version of the class" by renaming it in the snapshot. */
    private static StateSnapshot renamed(StateSnapshot s, Class<?> from, Class<?> to) {
        for (StateSnapshot.Node n : s.nodes) {
            if (n.type.equals(from.getName())) {
                n.type = to.getName();
            }
        }
        return s;
    }

    @Test
    void restoresValuesChangedAtRuntimeIntoTheNewObjects() {
        AppState old = new AppState();
        StateSnapshot base = snap(old);
        old.count = 5;
        old.total = 1L << 40;
        old.ratio = 0.25;
        old.key = 'z';
        old.filter = "milk";
        old.mode = Mode.EDIT;
        old.boxed = 7;
        old.scores[1] = 9;
        old.tags = new String[] {"c"};
        old.items.add(new Item("buy milk"));
        old.items.get(0).done = true;
        old.visits.put("home", 3);
        old.selected.add("row-2");
        old.fixed = List.of("y", "z");
        old.cursor = new Point(4, 2);
        old.marks.add(new Point(1, 1));
        old.clicks.set(11);
        old.note = Optional.of("hi");
        old.day = LocalDate.of(2026, 12, 20);
        old.amount = new BigDecimal("12.50");
        StateSnapshot last = snap(old);

        AppState fresh = new AppState();
        int[] scores = fresh.scores;
        List<Item> items = fresh.items;
        AtomicInteger clicks = fresh.clicks;
        assertTrue(restore(base, last, fresh) > 0);

        assertEquals(5, fresh.count);
        assertEquals(1L << 40, fresh.total);
        assertEquals(0.25, fresh.ratio);
        assertEquals('z', fresh.key);
        assertEquals("milk", fresh.filter);
        assertEquals(Mode.EDIT, fresh.mode);
        assertEquals(7, fresh.boxed);
        assertSame(scores, fresh.scores, "arrays of the same length are refilled in place");
        assertArrayEquals(new int[] {0, 9, 0}, fresh.scores);
        assertArrayEquals(new String[] {"c"}, fresh.tags);
        assertSame(items, fresh.items, "collections are refilled in place");
        assertEquals(1, fresh.items.size());
        assertEquals("buy milk", fresh.items.get(0).name);
        assertTrue(fresh.items.get(0).done);
        assertEquals(Map.of("home", 3), fresh.visits);
        assertEquals(Set.of("row-2"), fresh.selected);
        assertEquals(List.of("y", "z"), fresh.fixed);
        assertEquals(new Point(4, 2), fresh.cursor);
        assertEquals(List.of(new Point(1, 1)), fresh.marks);
        assertSame(clicks, fresh.clicks);
        assertEquals(11, fresh.clicks.get());
        assertEquals(Optional.of("hi"), fresh.note);
        assertEquals(LocalDate.of(2026, 12, 20), fresh.day);
        assertEquals(new BigDecimal("12.50"), fresh.amount);
    }

    @Test
    void valuesTheEditedCodeChangedKeepTheirNewValue() {
        AppState old = new AppState();
        StateSnapshot base = snap(old);
        old.count = 5;
        StateSnapshot last = snap(old);

        AppState fresh = new AppState();
        fresh.title = "Shopping"; // the developer changed the initial title
        fresh.marks.add(new Point(9, 9)); // ...and the initial list
        restore(base, last, fresh);

        assertEquals("Shopping", fresh.title);
        assertEquals(List.of(new Point(9, 9)), fresh.marks);
        assertEquals(5, fresh.count, "unrelated runtime state is still restored");
    }

    @Test
    void recordsReplacedInAListAreRestored() {
        // A record can't change, so the app replaces it: tasks.set(i, task.toggled()). The new
        // run's record at that position is the same as the old one was at the start; it must not
        // stand in for the replacement.
        AppState old = new AppState();
        old.marks.addAll(List.of(new Point(0, 0), new Point(1, 0), new Point(2, 0)));
        Map<String, Point> oldByName = new HashMap<>(Map.of("a", new Point(0, 0), "b", new Point(0, 0)));
        StateSnapshot base = snap(old, oldByName);
        old.marks.set(1, new Point(1, 1));
        oldByName.put("b", new Point(2, 2));
        StateSnapshot last = snap(old, oldByName);

        AppState fresh = new AppState();
        fresh.marks.addAll(List.of(new Point(0, 0), new Point(1, 0), new Point(2, 0)));
        Map<String, Point> byName = new HashMap<>(Map.of("a", new Point(0, 0), "b", new Point(0, 0)));
        restore(base, last, fresh, byName);

        assertEquals(List.of(new Point(0, 0), new Point(1, 1), new Point(2, 0)), fresh.marks);
        assertEquals(Map.of("a", new Point(0, 0), "b", new Point(2, 2)), byName);
    }

    @Test
    void withoutBaseTheLastRunWins() {
        AppState old = new AppState();
        old.title = "Old";
        old.count = 2;
        StateSnapshot last = snap(old);
        AppState fresh = new AppState();
        restore(null, last, fresh);
        assertEquals("Old", fresh.title);
        assertEquals(2, fresh.count);
    }

    @Test
    void finalFieldsAreWritten() {
        AppState old = new AppState();
        StateSnapshot base = snap(old);
        setFinal(old, 42);
        StateSnapshot last = snap(old);
        AppState fresh = new AppState();
        restore(base, last, fresh);
        assertEquals(42, fresh.finalCount);
    }

    private static void setFinal(AppState s, int value) {
        try {
            var f = AppState.class.getDeclaredField("finalCount");
            f.setAccessible(true);
            f.setInt(s, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void sharedReferencesAndCyclesSurvive() {
        AppState old = new AppState();
        StateSnapshot base = snap(old);
        Item item = new Item("shared");
        old.current = item;
        old.alsoCurrent = item;
        old.items.add(item);
        old.self = old;
        StateSnapshot last = snap(old);

        AppState fresh = new AppState();
        restore(base, last, fresh);
        assertEquals("shared", fresh.current.name);
        assertSame(fresh.current, fresh.alsoCurrent);
        assertSame(fresh.current, fresh.items.get(0));
        assertSame(fresh, fresh.self, "a reference to a restored object points at the new object");
    }

    @Test
    void lambdasAreEnteredThroughWhatTheyCaptured() {
        AppState old = new AppState();
        Runnable oldHandler = () -> old.count++;
        Supplier<String> oldRenderer = () -> old.filter;
        StateSnapshot base = snap(oldHandler, oldRenderer);
        oldHandler.run();
        oldHandler.run();
        StateSnapshot last = snap(oldHandler, oldRenderer);

        AppState fresh = new AppState();
        Runnable handler = () -> fresh.count++;
        Supplier<String> renderer = () -> fresh.filter;
        restore(base, last, handler, renderer);
        assertEquals(2, fresh.count);
    }

    static class Infra {
        int count;
        Thread thread = new Thread(() -> {});
        Closeable resource = () -> {};
        transient int cache;
        Runnable callback = () -> {};
        List<Runnable> listeners = new ArrayList<>();
    }

    @Test
    void infrastructureTransientFieldsAndLambdasAreNotRestored() {
        Infra old = new Infra();
        StateSnapshot base = snap(old);
        old.count = 1;
        old.thread = new Thread(() -> {});
        old.cache = 99;
        old.callback = () -> {};
        old.listeners.add(() -> {});
        StateSnapshot last = snap(old);

        Infra fresh = new Infra();
        Thread thread = fresh.thread;
        Runnable callback = fresh.callback;
        restore(base, last, fresh);
        assertEquals(1, fresh.count);
        assertSame(thread, fresh.thread);
        assertEquals(0, fresh.cache);
        assertSame(callback, fresh.callback);
        assertTrue(fresh.listeners.isEmpty(), "a lambda can't be recreated, so the list stays as the code made it");
        assertTrue(
                last.nodes.stream().anyMatch(n -> n.kind == StateSnapshot.Kind.OPAQUE && n.type.contains("Thread")),
                "threads are not entered");
    }

    static class StateV1 {
        int count;
        int removed;
        int retyped;
        Item item = new Item("a");
    }

    static class StateV2 {
        int count;
        String retyped = "new";
        int added = 3;
        Item item = new Item("a");
    }

    @Test
    void toleratesAddedRemovedAndRetypedFields() {
        StateV1 old = new StateV1();
        StateSnapshot base = renamed(snap(old), StateV1.class, StateV2.class);
        old.count = 4;
        old.removed = 8;
        old.retyped = 6;
        old.item.done = true;
        StateSnapshot last = renamed(snap(old), StateV1.class, StateV2.class);

        StateV2 fresh = new StateV2();
        restore(base, last, fresh);
        assertEquals(4, fresh.count);
        assertEquals("new", fresh.retyped);
        assertEquals(3, fresh.added);
        assertTrue(fresh.item.done);
    }

    @Test
    void anIntIsNotWrittenIntoAFieldThatBecameALong() {
        assertTrue(StateMerger.assignable(int.class, 1));
        assertTrue(!StateMerger.assignable(long.class, 1));
        assertTrue(!StateMerger.assignable(int.class, null));
        assertTrue(StateMerger.assignable(String.class, null));
    }

    static class Holder {
        Object value;
    }

    @Test
    void removedEnumConstantsAndClassesAreSkipped() {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        old.value = Mode.EDIT;
        StateSnapshot last = snap(old);
        for (StateSnapshot.Node n : last.nodes) {
            n.fields.replaceAll((k, v) ->
                    v instanceof StateSnapshot.EnumValue e ? new StateSnapshot.EnumValue(e.type(), "GONE") : v);
        }
        Holder fresh = new Holder();
        restore(base, last, fresh);
        assertNull(fresh.value);

        old.value = new Item("x");
        StateSnapshot last2 = snap(old);
        for (StateSnapshot.Node n : last2.nodes) {
            if (n.type.equals(Item.class.getName())) {
                n.type = "com.acme.Deleted";
            }
        }
        restore(base, last2, fresh);
        assertNull(fresh.value);
    }

    @Test
    void sortedCollectionsKeepTheirComparator() {
        Holder old = new Holder();
        old.value = new TreeMap<String, Integer>(java.util.Comparator.reverseOrder());
        StateSnapshot base = snap(old);
        @SuppressWarnings("unchecked")
        Map<String, Integer> oldMap = (Map<String, Integer>) old.value;
        oldMap.put("a", 1);
        oldMap.put("b", 2);
        StateSnapshot last = snap(old);

        Holder fresh = new Holder();
        TreeMap<String, Integer> map = new TreeMap<>(java.util.Comparator.reverseOrder());
        fresh.value = map;
        restore(base, last, fresh);
        assertSame(map, fresh.value);
        assertEquals(List.of("b", "a"), new ArrayList<>(map.keySet()));
    }

    @Test
    void newObjectsAreCreatedWithoutRunningConstructors() {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        old.value = new AppState();
        ((AppState) old.value).count = 3;
        StateSnapshot last = snap(old);
        Holder fresh = new Holder();
        restore(base, last, fresh);
        AppState created = (AppState) fresh.value;
        assertNotSame(old.value, created);
        assertEquals(3, created.count);
        assertEquals("Todo", created.title);
    }

    @Test
    void tooLargeGraphsAreRefused() {
        Object[] chain = new Object[1];
        Object[] head = chain;
        for (int i = 0; i < StateCapture.MAX_NODES; i++) {
            Object[] next = new Object[1];
            chain[0] = next;
            chain = next;
        }
        Object[] root = head;
        assertThrows(
                StateCapture.TooLarge.class, () -> StateCapture.capture(java.util.Collections.singletonList(root)));
    }

    @Test
    void primitiveArraysAreCapturedWithoutBoxing() {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        int[] pixels = new int[1 << 20]; // 4 MB
        java.util.Arrays.setAll(pixels, i -> i * 31);
        long before = threads.getCurrentThreadAllocatedBytes();
        StateCapture capture = StateCapture.capture(List.of(pixels));
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(allocated < 6 << 20, allocated + " bytes for a 4 MB array");
        assertEquals(31, capture.snapshot.nodes.get(0).items.get(1));
    }

    @Test
    void primitiveArraysOfEveryTypeComeBack() {
        List<Object> starts = List.of(
                new boolean[] {true, false},
                new byte[] {1, -2},
                new char[] {'a', '\uffff'},
                new short[] {1, Short.MIN_VALUE},
                new int[] {1, Integer.MIN_VALUE},
                new long[] {1, Long.MIN_VALUE},
                new float[] {1, -0.0f},
                new double[] {1, Double.NaN});
        for (Object start : starts) {
            Class<?> type = start.getClass().getComponentType();
            for (int length : new int[] {0, 2, 3, 100_000}) {
                Object changed = java.lang.reflect.Array.newInstance(type, length);
                if (length > 0) {
                    java.lang.reflect.Array.set(changed, length - 1, java.lang.reflect.Array.get(start, 1));
                }
                Holder old = new Holder();
                old.value = start;
                StateSnapshot base = snap(old);
                old.value = changed;
                StateSnapshot last = snap(old);
                Holder fresh = new Holder();
                Object current = java.lang.reflect.Array.newInstance(type, 2);
                System.arraycopy(start, 0, current, 0, 2);
                fresh.value = current;
                restore(base, last, fresh);
                assertTrue(
                        java.util.Arrays.deepEquals(new Object[] {changed}, new Object[] {fresh.value}),
                        type + "[" + length + "]");
                assertNotSame(changed, fresh.value);
                assertEquals(length == 2, current == fresh.value, "updated in place when the length is the same");
            }
        }
    }

    @Test
    void aSnapshotOfAPrimitiveArrayDoesNotFollowLaterWrites() {
        Holder old = new Holder();
        int[] cells = {1, 2};
        old.value = cells;
        StateSnapshot base = StateCapture.capture(List.of(old)).snapshot;
        cells[0] = 9;
        StateSnapshot last = StateCapture.capture(List.of(old)).snapshot;
        Holder fresh = new Holder();
        fresh.value = new int[] {1, 2};
        restore(base, last, fresh);
        assertEquals(9, ((int[]) fresh.value)[0]);
        cells[1] = 5; // the previous run's array isn't shared with this one either
        assertEquals(2, ((int[]) fresh.value)[1]);
    }

    @Test
    void tooManyPrimitiveValuesAreRefused() {
        byte[] half = new byte[StateCapture.MAX_PRIMITIVES / 2 + 1];
        StateCapture.capture(List.of(half));
        assertThrows(StateCapture.TooLarge.class, () -> StateCapture.capture(List.of(half, half.clone())));
    }

    /** A damaged length may not allocate more than the file could hold, nor other values get in. */
    @Test
    void damagedPrimitiveArraysAreRejected() throws IOException {
        for (int length : new int[] {Integer.MAX_VALUE, 1000, -1}) {
            assertThrows(IOException.class, () -> StateSnapshot.read(primitiveArrayFile(length, 5)));
        }
        assertThrows(IOException.class, () -> StateSnapshot.read(primitiveArrayFile(2, 9)));
    }

    /** One int[] with two items of the given tag, claiming another length. */
    private static DataInputStream primitiveArrayFile(int length, int tag) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(bytes);
        out.writeInt(1);
        out.writeByte(StateSnapshot.Kind.ARRAY.ordinal());
        out.writeInt(2);
        out.writeBytes("[I");
        out.writeInt(-1); // origin
        out.writeInt(0); // fields
        out.writeInt(length);
        for (int i = 0; i < 2; i++) {
            out.writeByte(tag);
            out.writeInt(0); // an int, or the length of an empty string
        }
        out.writeInt(-1); // bytes
        out.writeInt(0); // roots
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }

    @Test
    void corruptFilesAreRejected() {
        byte[] garbage = {0, 0, 0, 1, 42, 0, 0};
        assertThrows(
                IOException.class, () -> StateSnapshot.read(new DataInputStream(new ByteArrayInputStream(garbage))));
    }

    static class Link {
        int value;
        Link next;
    }

    static class Chain {
        Link head;

        Chain(int length) {
            for (int i = 0; i < length; i++) {
                Link l = new Link();
                l.next = head;
                head = l;
            }
        }

        Link tail() {
            Link t = head;
            while (t.next != null) {
                t = t.next;
            }
            return t;
        }
    }

    @Test
    void deepGraphsAreRestored() {
        Chain old = new Chain(100_000);
        StateSnapshot base = snap(old);
        old.tail().value = 7;
        StateSnapshot last = snap(old);
        Chain fresh = new Chain(100_000);
        assertEquals(1, restore(base, last, fresh));
        assertEquals(7, fresh.tail().value);
    }

    static class Views {
        final List<String> items = new ArrayList<>();
        final List<String> readOnly = java.util.Collections.unmodifiableList(items);
        final Map<String, Integer> visits = new HashMap<>();
        final Set<String> pages = visits.keySet();
        final java.util.Collection<Integer> counts = visits.values();
        final List<String> letters = new ArrayList<>(List.of("a", "b", "c"));
        final List<String> firstTwo = letters.subList(0, 2);
        List<String> copy = java.util.Collections.unmodifiableList(new ArrayList<>());
    }

    @Test
    void viewsOfCollectionsStayViewsOfTheRestoredCollections() {
        Views old = new Views();
        StateSnapshot base = snap(old);
        old.items.add("milk");
        old.visits.put("home", 3);
        old.letters.set(0, "z");
        old.copy = java.util.Collections.unmodifiableList(new ArrayList<>(List.of("q")));
        StateSnapshot last = snap(old);

        Views fresh = new Views();
        restore(base, last, fresh);
        assertEquals(List.of("milk"), fresh.items);
        assertEquals(Map.of("home", 3), fresh.visits);
        assertEquals(List.of("z", "b", "c"), fresh.letters);
        assertEquals(List.of("q"), fresh.copy, "an unmodifiable list of its own is still restored");
        fresh.items.add("eggs");
        fresh.visits.put("about", 1);
        assertEquals(List.of("milk", "eggs"), fresh.readOnly, "the view still shows the live list");
        assertEquals(Set.of("home", "about"), fresh.pages);
        assertEquals(List.of(1, 3), fresh.counts.stream().sorted().toList());
        assertEquals(List.of("z", "b"), fresh.firstTwo);
    }

    /** A key whose hash code depends on a field the restore writes. */
    static class Tag implements Comparable<Tag> {
        String name;

        @Override
        public String toString() {
            return name;
        }

        Tag(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Tag t && t.name.equals(name);
        }

        @Override
        public int hashCode() {
            return name.hashCode();
        }

        @Override
        public int compareTo(Tag o) {
            return name.compareTo(o.name);
        }
    }

    static class Tagged {
        // declared before the tags, so they are merged before the tags' names are written
        final Set<Tag> starred = new java.util.HashSet<>();
        final Map<Tag, Integer> uses = new HashMap<>();
        final java.util.TreeSet<Tag> sorted = new java.util.TreeSet<>();
        final java.util.PriorityQueue<Tag> queue = new java.util.PriorityQueue<>();
        final Tag a = new Tag("a");
        final Tag b = new Tag("b");

        Tagged() {
            starred.add(a);
            uses.put(a, 1);
            sorted.addAll(List.of(a, b));
            queue.addAll(List.of(a, b));
        }
    }

    @Test
    void hashedAndSortedCollectionsStayConsistentWhenTheirElementsChange() {
        Tagged old = new Tagged();
        StateSnapshot base = snap(old);
        old.a.name = "z";
        StateSnapshot last = snap(old);

        Tagged fresh = new Tagged();
        restore(base, last, fresh);
        assertEquals("z", fresh.a.name);
        assertTrue(fresh.starred.contains(fresh.a), "the set finds its element by the new hash code");
        assertEquals(1, fresh.uses.get(fresh.a));
        assertEquals(List.of(fresh.b, fresh.a), new ArrayList<>(fresh.sorted), "sorted by the new name");
        assertSame(fresh.b, fresh.queue.peek());
    }

    static final class Gadget implements java.io.Serializable {
        static volatile boolean readObjectRan;

        private void readObject(java.io.ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            readObjectRan = true;
        }
    }

    @Test
    void valuesFromTheFileAreOnlyDeserializedAsJdkValueClasses() throws IOException {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        old.value = LocalDate.of(2026, 1, 2);
        StateSnapshot last = snap(old);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(bytes)) {
            out.writeObject(new Gadget());
        }
        // a tampered file: the value's bytes are replaced by another serialized class
        last.nodes.stream().filter(n -> n.kind == StateSnapshot.Kind.VALUE).forEach(n -> n.bytes = bytes.toByteArray());

        Holder fresh = new Holder();
        restore(base, last, fresh);
        assertNull(fresh.value);
        assertTrue(!Gadget.readObjectRan, "no readObject of a class outside the JDK value classes runs");

        for (Object value : List.of(
                new StringBuilder("abc"),
                java.util.BitSet.valueOf(new long[] {5}),
                java.util.Locale.CANADA_FRENCH,
                java.time.ZonedDateTime.of(2026, 1, 2, 3, 4, 5, 0, java.time.ZoneId.of("Europe/Paris")),
                new java.math.BigInteger("123456789012345678901234567890"),
                java.net.URI.create("https://example.com/a"),
                java.util.UUID.randomUUID())) {
            old.value = value;
            Holder restored = new Holder();
            restore(base, snap(old), restored);
            assertEquals(value.toString(), String.valueOf(restored.value), "JDK value classes are still restored");
        }
    }

    @Test
    void sortedCollectionsWithAComparatorAreNotRecreatedInNaturalOrder() {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        TreeMap<String, Integer> byLength = new TreeMap<>(java.util.Comparator.reverseOrder());
        byLength.put("a", 1);
        byLength.put("b", 2);
        old.value = byLength;
        StateSnapshot last = snap(old);
        Holder fresh = new Holder();
        restore(base, last, fresh);
        assertNull(fresh.value, "the comparator can't be recreated, so the map isn't either");

        old.value = new TreeMap<>(Map.of("b", 2, "a", 1));
        Holder natural = new Holder();
        restore(base, snap(old), natural);
        assertEquals(Map.of("a", 1, "b", 2), natural.value, "natural ordering is recreated");
    }

    @Test
    void anonymousClassesAreNotRecreated() {
        // javac numbers anonymous classes in source order: after an edit, the same name may stand
        // for another class
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        old.value = new Object() {
            final int n = 4;
        };
        StateSnapshot last = snap(old);
        Holder fresh = new Holder();
        restore(base, last, fresh);
        assertNull(fresh.value);
    }

    static class Screen {
        final dev.tamboui.widgets.list.ListState list = new dev.tamboui.widgets.list.ListState();
        final dev.tamboui.widgets.table.TableState table = new dev.tamboui.widgets.table.TableState();
        final dev.tamboui.widgets.scrollbar.ScrollbarState scrollbar =
                new dev.tamboui.widgets.scrollbar.ScrollbarState(50);
        final dev.tamboui.widgets.input.TextInputState input = new dev.tamboui.widgets.input.TextInputState("hi");
        final dev.tamboui.widgets.tabs.TabsState tabs = new dev.tamboui.widgets.tabs.TabsState();
    }

    @Test
    void tambouiWidgetStatesAreRestored() {
        Screen old = new Screen();
        StateSnapshot base = snap(old);
        old.list.select(3);
        old.table.select(2);
        old.scrollbar.position(7);
        old.input.insert('!');
        old.input.moveCursorLeft();
        old.tabs.select(1);
        StateSnapshot last = snap(old);

        Screen fresh = new Screen();
        restore(base, last, fresh);
        assertEquals(3, fresh.list.selected());
        assertEquals(2, fresh.table.selected());
        assertEquals(7, fresh.scrollbar.position());
        assertEquals("hi!", fresh.input.text());
        assertEquals(2, fresh.input.cursorPosition());
        assertEquals(1, fresh.tabs.selected());
    }

    static class Session {
        long startedAt = System.nanoTime();
        int count;
    }

    @Test
    void valuesThatDifferPerRunKeepTheNewRunsValue() {
        Session old = new Session();
        StateSnapshot base = snap(old);
        old.count = 5;
        old.count = 0; // changed back to the initial value at runtime
        StateSnapshot last = snap(old);

        Session fresh = new Session();
        fresh.startedAt = old.startedAt + 1;
        long started = fresh.startedAt;
        fresh.count = 0;
        restore(base, last, fresh);
        assertEquals(started, fresh.startedAt, "computed differently by this run: not overwritten");
        assertEquals(0, fresh.count);
    }

    record Range(int low, int high) {
        Range {
            if (low > high) {
                throw new IllegalArgumentException();
            }
        }
    }

    static class Bounds {
        Range range = new Range(0, 10);
        int count;
    }

    @Test
    void aRecordWhoseConstructorRejectsTheMergedValuesKeepsItsNewValue() {
        Bounds old = new Bounds();
        StateSnapshot base = snap(old);
        old.range = new Range(5, 10); // the user moved the low end
        old.count = 1;
        StateSnapshot last = snap(old);

        Bounds fresh = new Bounds();
        fresh.range = new Range(0, 3); // the code now creates a smaller range: 5..3 is invalid
        restore(base, last, fresh);
        assertEquals(new Range(0, 3), fresh.range);
        assertEquals(1, fresh.count);
    }

    static class Picks {
        final Set<Item> picked = new java.util.HashSet<>();

        Picks() {
            for (int i = 0; i < 20; i++) {
                picked.add(new Item("item" + i));
            }
        }
    }

    @Test
    void hashedCollectionsAreComparedWithTheBaseWhateverTheirIterationOrder() {
        // Identity hash codes (and the salt of Set.of / Map.of) differ between runs: the same
        // elements come in another order, which is not a change of the code.
        Picks old = new Picks();
        StateSnapshot base = snap(old);
        old.picked.removeIf(item -> item.name.equals("item7"));
        StateSnapshot last = snap(old);

        Picks fresh = new Picks();
        restore(base, last, fresh);
        assertEquals(19, fresh.picked.size());
        assertTrue(fresh.picked.stream().noneMatch(item -> item.name.equals("item7")));
    }

    static class Shelf {
        final List<List<String>> rows = new ArrayList<>(List.of(new ArrayList<>(List.of("a"))));
        final List<AtomicInteger> counters = new ArrayList<>(List.of(new AtomicInteger()));
    }

    @Test
    void collectionsInsideARestoredCollectionGetTheirContentsBack() {
        Shelf old = new Shelf();
        StateSnapshot base = snap(old);
        old.rows.get(0).add("b");
        old.rows.add(new ArrayList<>());
        old.counters.get(0).set(4);
        old.counters.add(new AtomicInteger(9));
        StateSnapshot last = snap(old);

        Shelf fresh = new Shelf();
        restore(base, last, fresh);
        assertEquals(List.of(List.of("a", "b"), List.of()), fresh.rows);
        assertEquals(
                List.of(4, 9), fresh.counters.stream().map(AtomicInteger::get).toList());
    }

    @Test
    void jdkWrappersComeBackAsTheSameKindOfCollection() {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        for (Object value : List.<Object>of(
                java.util.Collections.synchronizedList(new ArrayList<>(List.of("a"))),
                java.util.Collections.synchronizedList(new java.util.LinkedList<>(List.of("a"))),
                java.util.Collections.synchronizedSet(new java.util.HashSet<>(Set.of("a"))),
                java.util.Collections.synchronizedMap(new HashMap<>(Map.of("a", 1))),
                java.util.Collections.synchronizedSortedMap(new TreeMap<>(Map.of("a", 1))),
                java.util.Collections.unmodifiableList(new java.util.LinkedList<>(List.of("a"))),
                java.util.Collections.unmodifiableSortedSet(new java.util.TreeSet<>(Set.of("a"))),
                java.util.Collections.singletonList("a"),
                java.util.Collections.singleton("a"),
                java.util.Collections.singletonMap("a", 1),
                java.util.Collections.emptyList(),
                java.util.Collections.emptySet(),
                java.util.Collections.emptyMap(),
                java.util.stream.Stream.of("a", null).toList())) {
            old.value = value;
            Holder fresh = new Holder();
            restore(base, snap(old), fresh);
            assertEquals(value, fresh.value);
            assertEquals(value.getClass(), fresh.value.getClass(), "same kind: modifiable, synchronized, sorted...");
        }
    }

    static class Index {
        final Tag current = new Tag("a");
        Object byTag;
        Object sorted;
        Object queue;
    }

    @Test
    void newHashedAndSortedCollectionsHoldingRestoredObjectsAreIndexedByTheirFinalState() {
        Index old = new Index();
        StateSnapshot base = snap(old);
        old.current.name = "z";
        old.byTag = new HashMap<>(Map.of(old.current, 1));
        old.sorted = new java.util.TreeSet<>(List.of(old.current, new Tag("m")));
        old.queue = new java.util.PriorityQueue<>(List.of(old.current, new Tag("m")));
        StateSnapshot last = snap(old);

        Index fresh = new Index();
        restore(base, last, fresh);
        assertEquals("z", fresh.current.name);
        assertEquals(1, ((Map<?, ?>) fresh.byTag).get(fresh.current), "found by the restored name's hash code");
        assertEquals("m", ((java.util.TreeSet<?>) fresh.sorted).first().toString());
        assertEquals("m", ((java.util.PriorityQueue<?>) fresh.queue).peek().toString());
    }

    static class Selection {
        final List<Item> items = new ArrayList<>(List.of(new Item("a"), new Item("b")));
        Item selected = items.get(0);
    }

    /** The same with the reference declared before what it points into. */
    static class SelectionFirst {
        Item selected;
        final List<Item> items = new ArrayList<>(List.of(new Item("a"), new Item("b")));

        SelectionFirst() {
            selected = items.get(0);
        }
    }

    @Test
    void aReferenceToAnotherObjectThanTheCodesPointsToThatObject() {
        Selection old = new Selection();
        StateCapture start = start(old);
        StateSnapshot base = roundTrip(start.snapshot);
        old.selected = old.items.get(1);
        StateSnapshot last = snapLast(start, old);
        Selection fresh = new Selection();
        restore(base, last, fresh);
        assertSame(fresh.items.get(1), fresh.selected);
        assertEquals(List.of("a", "b"), fresh.items.stream().map(i -> i.name).toList());

        SelectionFirst oldFirst = new SelectionFirst();
        StateCapture startFirst = start(oldFirst);
        StateSnapshot baseFirst = roundTrip(startFirst.snapshot);
        oldFirst.selected = oldFirst.items.get(1);
        StateSnapshot lastFirst = snapLast(startFirst, oldFirst);
        SelectionFirst freshFirst = new SelectionFirst();
        restore(baseFirst, lastFirst, freshFirst);
        assertSame(freshFirst.items.get(1), freshFirst.selected);
        assertEquals(
                List.of("a", "b"), freshFirst.items.stream().map(i -> i.name).toList());
    }

    static class Ring {
        Ring next = this;
        int value;
    }

    @Test
    void aSelfReferenceReplacedAtRuntimeIsRestored() {
        Ring old = new Ring();
        StateSnapshot base = snap(old);
        old.next = new Ring();
        old.next.value = 5;
        StateSnapshot last = snap(old);
        Ring fresh = new Ring();
        restore(base, last, fresh);
        assertNotSame(fresh, fresh.next);
        assertEquals(5, fresh.next.value);
        assertEquals(0, fresh.value);
    }

    static class Back {
        Object owner;
    }

    record Wrapper(Back back) {}

    @Test
    void aCycleThroughAnImmutableObjectNeverDuplicatesIt() {
        // the record can only be created after its contents, which point back at it
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        Back back = new Back();
        Wrapper wrapper = new Wrapper(back);
        back.owner = wrapper;
        old.value = wrapper;
        StateSnapshot last = snap(old);

        Holder fresh = new Holder();
        restore(base, last, fresh);
        Wrapper restored = (Wrapper) fresh.value;
        assertTrue(
                restored.back().owner == null || restored.back().owner == restored,
                "skipped, or the same record: never a second copy");
    }

    static class Two {
        Object first;
        Object second;
    }

    @Test
    void aCollectionThatCantBeRestoredWhollyIsNotRestoredAtAll() {
        Two old = new Two();
        StateSnapshot base = snap(old);
        Map<String, Object> shared = new HashMap<>();
        shared.put("count", 1);
        shared.put("worker", new Thread(() -> {})); // can't be recreated
        old.first = shared;
        old.second = shared;
        StateSnapshot last = snap(old);

        Two fresh = new Two();
        restore(base, last, fresh);
        assertNull(fresh.first, "not a map without the entry it can't restore");
        assertNull(fresh.second);
    }

    static class ByIdentity {
        static final String KEY = "key";
        final Map<Object, Integer> counts = new java.util.IdentityHashMap<>();
        Object restored;
    }

    @Test
    void identityMapsKeyedByValuesAreNotRestored() {
        // the restored strings would be other objects than the app's constants: lookups would miss
        ByIdentity old = new ByIdentity();
        StateSnapshot base = snap(old);
        old.counts.put(ByIdentity.KEY, 3);
        old.restored = new java.util.IdentityHashMap<>(Map.of(ByIdentity.KEY, 1));
        StateSnapshot last = snap(old);
        ByIdentity fresh = new ByIdentity();
        restore(base, last, fresh);
        assertTrue(fresh.counts.isEmpty() || Integer.valueOf(3).equals(fresh.counts.get(ByIdentity.KEY)));
        assertTrue(fresh.restored == null || ((Map<?, ?>) fresh.restored).get(ByIdentity.KEY) != null);
    }

    static class Workers {
        final List<Object> slots = new ArrayList<>(List.of(new Thread(() -> {}), "idle"));
    }

    @Test
    void aCollectionHoldingInfrastructureIsRestoredAroundIt() {
        Workers old = new Workers();
        StateSnapshot base = snap(old);
        old.slots.set(1, "busy");
        old.slots.add("queued");
        StateSnapshot last = snap(old);
        Workers fresh = new Workers();
        Object thread = fresh.slots.get(0);
        restore(base, last, fresh);
        assertEquals(List.of(thread, "busy", "queued"), fresh.slots, "this run's thread where the last run had one");
    }

    /** Like Toolkit's ToolkitApp: the framework sets its runner for the run, and clears it at the end. */
    static class FrameworkApp {
        Object runner;
        int count;
    }

    @Test
    void aFieldHoldingInfrastructureInThisRunIsNeverOverwritten() {
        FrameworkApp old = new FrameworkApp();
        old.runner = new Thread(() -> {});
        StateSnapshot base = snap(old);
        old.count = 2;
        old.runner = null; // cleared as the last run ended
        StateSnapshot last = snap(old);

        FrameworkApp fresh = new FrameworkApp();
        Thread runner = new Thread(() -> {});
        fresh.runner = runner;
        restore(base, last, fresh);
        assertSame(runner, fresh.runner);
        assertEquals(2, fresh.count);
    }

    @Test
    void aSerializedValueClaimingAHugeArrayIsNotAllocated() {
        Holder old = new Holder();
        StateSnapshot base = snap(old);
        java.util.BitSet bits = new java.util.BitSet();
        bits.set(0, 64 * 3); // a long[3] in its serial form
        old.value = bits;
        StateSnapshot last = snap(old);
        for (StateSnapshot.Node n : last.nodes) {
            if (n.kind == StateSnapshot.Kind.VALUE) {
                byte[] b = n.bytes;
                for (int i = 0; i + 4 <= b.length; i++) { // the array length, 3, before the longs
                    if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 3 && i + 4 + 24 == b.length - 1) {
                        b[i] = 0x7f;
                        b[i + 1] = (byte) 0xff;
                    }
                }
            }
        }
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        Holder fresh = new Holder();
        restore(base, last, fresh);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(allocated < 64L * 1024 * 1024, "allocated " + allocated);
    }

    static class ConcurrentSets {
        Set<Object> own = ConcurrentHashMap.newKeySet();
        Object created;
        Map<String, Integer> map = new ConcurrentHashMap<>(Map.of("a", 1));
        Set<String> view = map.keySet();
        Object createdView;
        Map<String, Boolean> flags = new ConcurrentHashMap<>(Map.of("off", false));
        Set<String> flagView = ((ConcurrentHashMap<String, Boolean>) flags).keySet(true);
    }

    @Test
    void aConcurrentSetIsRestoredAndAConcurrentMapsKeySetStaysAView() {
        ConcurrentSets old = new ConcurrentSets();
        StateSnapshot base = snap(old);
        old.own.add("x");
        Set<Object> created = ConcurrentHashMap.newKeySet();
        created.add("y");
        old.created = created;
        old.map.put("b", 2);
        old.createdView = new ConcurrentHashMap<>(Map.of("z", 1)).keySet();
        old.flags.put("on", true);
        StateSnapshot last = snap(old);

        ConcurrentSets fresh = new ConcurrentSets();
        Set<Object> own = fresh.own;
        restore(base, last, fresh);
        assertSame(own, fresh.own, "refilled in place");
        assertEquals(Set.of("x"), fresh.own);
        assertEquals(Set.of("y"), fresh.created);
        assertSame(old.created.getClass(), fresh.created.getClass());
        assertEquals(Map.of("a", 1, "b", 2), fresh.map);
        assertEquals(Set.of("a", "b"), fresh.view);
        fresh.map.put("c", 3);
        assertTrue(fresh.view.contains("c"), "still shows its map");
        assertNull(fresh.createdView, "a view without its map can't be recreated");
        assertEquals(Map.of("off", false, "on", true), fresh.flags, "not written through the view");
    }

    static final class Name {
        String name;

        Name(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Name n && n.name.equals(name);
        }

        @Override
        public int hashCode() {
            return name.hashCode();
        }
    }

    static class NamedSet {
        Name name = new Name("a");
        Set<Name> names = ConcurrentHashMap.newKeySet();

        NamedSet() {
            names.add(name);
        }
    }

    @Test
    void aConcurrentSetFindsAnElementWhoseHashTheRestoreChanged() {
        NamedSet old = new NamedSet();
        StateCapture start = start(old);
        old.names.clear();
        old.name.name = "b";
        old.names.add(old.name);
        StateSnapshot last = snapLast(start, old);

        NamedSet fresh = new NamedSet();
        restore(roundTrip(start.snapshot), last, fresh);
        assertEquals("b", fresh.name.name);
        assertTrue(fresh.names.contains(fresh.name));
    }

    static class Slots {
        Object a;
        Object b;
    }

    @Test
    void anAtomicReferenceInACycleStaysOneObject() {
        Slots old = new Slots();
        StateSnapshot base = snap(old);
        AtomicReference<Object> atomic = new AtomicReference<>();
        List<Object> list = new ArrayList<>();
        list.add(atomic);
        atomic.set(list);
        old.a = atomic;
        old.b = list;
        StateSnapshot last = snap(old);

        Slots fresh = new Slots();
        restore(base, last, fresh);
        assertSame(fresh.a, ((List<?>) fresh.b).get(0));
        assertSame(fresh.b, ((AtomicReference<?>) fresh.a).get());
    }

    record Couple(Object left, Object right) {}

    static class CoupleHolder {
        Couple pair = new Couple("default", 1);
        Couple first;
    }

    @Test
    void aReplacedRecordKeepsTheComponentThatCantBeRestored() {
        CoupleHolder old = new CoupleHolder();
        StateCapture start = start(old);
        old.first = old.pair; // the code's record moved, so the one in its place is another object
        old.pair = new Couple(new Thread(() -> {}), 2);
        StateSnapshot last = snapLast(start, old);

        CoupleHolder fresh = new CoupleHolder();
        restore(roundTrip(start.snapshot), last, fresh);
        assertEquals(new Couple("default", 2), fresh.pair);
        assertEquals(new Couple("default", 1), fresh.first);
    }

    @Test
    void aCollectionWithAnItemThatCantBeRecreatedIsNeverHalfFilled() {
        List<Object> impossible = List.of(
                new HashMap<>(Map.of("k", 1)).keySet(),
                new ArrayList<>(List.of(1, 2)).subList(0, 1),
                Collections.checkedList(new ArrayList<>(List.of("c")), String.class),
                new ConcurrentHashMap<>(Map.of("k", 1)).keySet());
        for (Object item : impossible) {
            Slots old = new Slots();
            StateSnapshot base = snap(old);
            Slots inner = new Slots();
            List<Object> list = new ArrayList<>(Arrays.asList(inner, item));
            inner.a = list; // gets the list while it is being filled
            inner.b = 5;
            old.a = list;
            old.b = inner;
            StateSnapshot last = snap(old);

            Slots fresh = new Slots();
            restore(base, last, fresh);
            String type = item.getClass().getName();
            assertNull(fresh.a, type);
            assertEquals(5, ((Slots) fresh.b).b, type);
            assertNull(((Slots) fresh.b).a, type);
        }
    }

    static class TreeNode {
        TreeNode parent;
        List<TreeNode> children = new ArrayList<>();
        String label = "";
    }

    static class Tree {
        TreeNode child = new TreeNode();
        TreeNode root = new TreeNode();

        Tree() {
            child.parent = root;
            root.children.add(child);
        }
    }

    @Test
    void equalityAssumedInsideACycleIsForgottenWhenTheCycleDiffers() {
        Tree old = new Tree();
        old.root.label = "changed";
        StateSnapshot last = snap(old);
        StateCapture fresh = start(new Tree());
        // Root and child refer to each other: comparing one compares the other, under the
        // assumption that the first is equal, which its label then refutes.
        var memo = new StateMerger.Comparisons();
        Object freshTree = fresh.snapshot.roots.get(0);
        Object freshRoot = fresh.snapshot.node(freshTree).fields.get("root");
        Object freshChild = fresh.snapshot.node(freshTree).fields.get("child");
        Object lastRoot = last.node(last.roots.get(0)).fields.get("root");
        Object lastChild = last.node(last.roots.get(0)).fields.get("child");
        assertFalse(StateMerger.equal(fresh.snapshot, freshRoot, last, lastRoot, memo));
        assertFalse(StateMerger.equal(fresh.snapshot, freshChild, last, lastChild, memo));
    }

    static class Moved {
        Object first = new int[] {1};
        Slots second = new Slots();

        Moved() {
            second.a = first;
        }
    }

    @Test
    void anObjectMovedToAnotherFieldAndPointingAtItselfIsRestored() {
        Moved old = new Moved();
        StateCapture start = start(old);
        old.first = old.second; // in place of the array it referred to...
        old.second.a = old.second; // ...in both places
        old.second = null;
        StateSnapshot last = snapLast(start, old);

        Moved fresh = new Moved();
        Slots moved = fresh.second;
        restore(roundTrip(start.snapshot), last, fresh);
        assertSame(moved, fresh.first);
        assertSame(moved, moved.a);
    }

    static class CoupleList {
        List<Couple> couples = new ArrayList<>(List.of(new Couple("default", 1)));
        Couple first;
    }

    @Test
    void aReplacedRecordInAListKeepsTheComponentThatCantBeRestored() {
        CoupleList old = new CoupleList();
        StateCapture start = start(old);
        old.first = old.couples.get(0);
        old.couples.set(0, new Couple(new Thread(() -> {}), 2));
        StateSnapshot last = snapLast(start, old);

        CoupleList fresh = new CoupleList();
        restore(roundTrip(start.snapshot), last, fresh);
        assertEquals(List.of(new Couple("default", 2)), fresh.couples);
    }

    static class TwoLists {
        List<Item> list = new ArrayList<>(List.of(new Item("same")));
        Object moved;
    }

    @Test
    void anEqualCopyInPlaceOfAMovedObjectStaysAnotherObject() {
        TwoLists old = new TwoLists();
        StateCapture start = start(old);
        old.moved = old.list.get(0);
        old.list.set(0, new Item("same"));
        StateSnapshot last = snapLast(start, old);

        TwoLists fresh = new TwoLists();
        Item item = fresh.list.get(0);
        restore(roundTrip(start.snapshot), last, fresh);
        assertSame(item, fresh.moved);
        assertNotSame(fresh.moved, fresh.list.get(0));
        assertEquals("same", fresh.list.get(0).name);
    }
}
