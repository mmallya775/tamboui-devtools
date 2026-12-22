package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.agent.StateGraphGen.Box;
import io.github.mmallya775.tamboui.devtools.agent.StateGraphGen.Sub;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Property-based tests of the automatic state restore: random object graphs, changed at random as a
 * user would, captured, written, read back and merged into the next run's fresh objects.
 * <p>
 * The default run takes a few seconds. For a long run:
 * {@code mvn test -pl tamboui-devtools -Dtest=StateFuzzTest -Dstate.fuzz.cases=100000}, optionally
 * with {@code -Dstate.fuzz.seed=<first seed>}; a failure names its seed, which reruns it alone with
 * {@code -Dstate.fuzz.cases=1}.
 */
class StateFuzzTest {

    static final int CASES = Integer.getInteger("state.fuzz.cases", 400);
    static final long FIRST_SEED = Long.getLong("state.fuzz.seed", 1L);

    static final java.util.concurrent.atomic.AtomicInteger brokenByApp =
            new java.util.concurrent.atomic.AtomicInteger();

    static final boolean DEBUG = Boolean.getBoolean("state.fuzz.debug");

    static StateSnapshot roundTrip(StateSnapshot s) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            s.write(new DataOutputStream(bytes));
            return StateSnapshot.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** One case of the restore property; null when it holds, else what went wrong. */
    static String restoreCase(long seed, boolean strict, List<String> skips) {
        StateGraphGen old = new StateGraphGen(seed, strict, 40);
        Box oldRoot = old.build();
        StateCapture start = StateCapture.capture(List.of(oldRoot));
        StateSnapshot base = roundTrip(start.snapshot);
        old.mutate(1 + old.random.nextInt(25));
        StateCapture end = StateCapture.capture(List.of(oldRoot), Long.MAX_VALUE / 2, start.identities());
        StateSnapshot last = roundTrip(end.snapshot);
        // A key changed while in a hashed or sorted collection: the app broke its own state, which
        // the restore can't (and shouldn't) reproduce. Only the invariants are checked then.
        boolean appBroken = StateGraphCheck.invariants(end.live) != null;
        if (appBroken) {
            brokenByApp.incrementAndGet();
        }

        Box fresh = new StateGraphGen(seed, strict, 40).build();
        if (DEBUG) {
            System.out.println("BASE\n" + StateGraphCheck.dump(base) + "LAST\n" + StateGraphCheck.dump(last));
        }
        Object statics = Sub.STATIC;
        StateCapture now = StateCapture.capture(List.of(fresh));
        try {
            StateMerger.merge(now, base, last, StateFuzzTest.class.getClassLoader());
        } catch (Throwable t) {
            java.io.StringWriter trace = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(trace));
            return "merge threw " + trace;
        }
        if (Sub.STATIC != statics) {
            return "a static field was written";
        }
        StateCapture after;
        try {
            after = StateCapture.capture(List.of(fresh));
        } catch (RuntimeException e) {
            return "the restored graph can't be captured: " + e;
        }
        if (DEBUG) {
            System.out.println("AFTER\n" + StateGraphCheck.dump(after.snapshot));
        }
        String broken = StateGraphCheck.invariants(after.live);
        if (broken != null) {
            return broken;
        }
        if (appBroken) {
            return null;
        }
        return strict
                ? StateGraphCheck.isomorphic(last, after.snapshot)
                : StateGraphCheck.restoredOrKept(base, last, now, after, skips);
    }

    private static void runCases(boolean strict) {
        List<String> failures = new ArrayList<>();
        List<String> skips = new ArrayList<>();
        for (long seed = FIRST_SEED; seed < FIRST_SEED + CASES && failures.size() < 10; seed++) {
            String r;
            try {
                r = restoreCase(seed, strict, skips);
            } catch (RuntimeException | StackOverflowError e) {
                r = "test harness threw " + e;
            }
            if (r != null) {
                failures.add("seed " + seed + ": " + r);
            }
        }
        if (!failures.isEmpty()) {
            fail(failures.size() + " failing case(s):\n" + String.join("\n", failures));
        }
        System.out.println((strict ? "strict" : "relaxed") + ": " + CASES + " cases from seed " + FIRST_SEED + ", "
                + skips.size() + " skipped slots, " + brokenByApp + " with a state the app broke itself");
    }

    @Test
    void graphsOfRestorableObjectsComeBackTheSame() {
        runCases(true);
    }

    @Test
    void objectsThatCantBeRestoredAreKeptAsTheCodeMadeThem() {
        runCases(false);
    }

    @Test
    void theGeneratorIsDeterministic() {
        for (long seed = 1; seed < 50; seed++) {
            StateSnapshot a = StateCapture.capture(List.of(new StateGraphGen(seed, false, 40).build())).snapshot;
            StateSnapshot b = StateCapture.capture(List.of(new StateGraphGen(seed, false, 40).build())).snapshot;
            String r = StateGraphCheck.isomorphic(a, b);
            assertTrue(r == null, "seed " + seed + ": " + r);
        }
    }

    /** Writes an app-state.bin for a random graph, as the shutdown hook does. */
    static byte[] stateFile(long seed, java.nio.file.Path dir) throws IOException {
        StateGraphGen gen = new StateGraphGen(seed, false, 40);
        Box root = gen.build();
        StateCapture start = StateCapture.capture(List.of(root));
        gen.mutate(10);
        StateSnapshot last = StateCapture.capture(List.of(root), Long.MAX_VALUE / 2, start.identities()).snapshot;
        java.nio.file.Path file = dir.resolve("app-state.bin");
        AutoRestore.write(file, List.of(new AutoRestore.Saved(start.snapshot, last)));
        return java.nio.file.Files.readAllBytes(file);
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path dir;

    @Test
    void aDamagedStateFileIsRejectedOrRestoredSafely() throws IOException {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        List<String> failures = new ArrayList<>();
        int rejected = 0;
        for (long seed = FIRST_SEED; seed < FIRST_SEED + CASES && failures.size() < 10; seed++) {
            byte[] damaged = io.github.mmallya775.tamboui.devtools.DevStateFuzzTest.corrupt(
                    stateFile(seed, dir), new java.util.Random(seed));
            java.nio.file.Path file = dir.resolve("damaged.bin");
            java.nio.file.Files.write(file, damaged);
            long before = threads.getCurrentThreadAllocatedBytes();
            long started = System.nanoTime();
            try {
                List<AutoRestore.Saved> saved;
                try {
                    saved = AutoRestore.read(file);
                } catch (IOException | RuntimeException e) {
                    rejected++; // what AutoRestore logs, starting fresh
                    continue;
                }
                Box fresh = new StateGraphGen(seed, false, 40).build();
                if (!saved.isEmpty() && saved.get(0).last() != null) {
                    try {
                        StateMerger.merge(
                                StateCapture.capture(List.of(fresh)),
                                saved.get(0).base(),
                                saved.get(0).last(),
                                StateFuzzTest.class.getClassLoader());
                    } catch (RuntimeException e) {
                        // logged as "state not restored" by AutoRestore
                    }
                    String broken = StateGraphCheck.invariants(StateCapture.capture(List.of(fresh)).live);
                    if (broken != null) {
                        failures.add("seed " + seed + ": " + broken);
                    }
                }
            } catch (Throwable t) {
                failures.add("seed " + seed + ": " + t);
            }
            long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            long millis = (System.nanoTime() - started) / 1_000_000;
            if (allocated > 256L * 1024 * 1024 || millis > 2_000) {
                failures.add("seed " + seed + ": " + allocated + " bytes, " + millis + " ms");
            }
        }
        if (!failures.isEmpty()) {
            fail(String.join("\n", failures));
        }
        System.out.println("damaged state files: " + CASES + " cases, " + rejected + " rejected");
    }

    /** Huge graphs of several shapes, just under the size limit. */
    static List<java.util.function.Supplier<Object>> hugeGraphs() {
        int n = CASES >= 2000 ? 200_000 : 50_000;
        return List.of(
                () -> {
                    List<Box> list = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        Box b = new Box();
                        b.id = i;
                        list.add(b);
                    }
                    return list;
                },
                () -> {
                    java.util.Set<Box> set = new java.util.HashSet<>(); // identity hash: order differs per run
                    for (int i = 0; i < n; i++) {
                        Box b = new Box();
                        b.id = i;
                        set.add(b);
                    }
                    return set;
                },
                () -> {
                    Box head = new Box();
                    Box b = head;
                    for (int i = 0; i < n; i++) {
                        b.a = new Box();
                        b = (Box) b.a;
                        b.id = i;
                    }
                    return head;
                },
                () -> {
                    Object[] array = new Object[n];
                    for (int i = 0; i < n; i++) {
                        array[i] = new int[] {i};
                    }
                    return array;
                },
                () -> {
                    java.util.Map<String, Box> map = new java.util.HashMap<>();
                    for (int i = 0; i < n / 2; i++) {
                        map.put("k" + i, new Box());
                    }
                    return map;
                });
    }

    @Test
    void hugeGraphsAreCapturedWithinTheBudgetOrGivenUp() {
        long budget = AutoRestore.DEFAULT_BUDGET_NANOS;
        int shape = 0;
        for (var graph : hugeGraphs()) {
            shape++;
            Box old = new Box();
            old.a = graph.get();
            StateSnapshot base;
            StateSnapshot last;
            long started = System.nanoTime();
            try {
                StateCapture start = StateCapture.capture(List.of(old), budget);
                base = roundTrip(start.snapshot);
                old.b = 1;
                last = roundTrip(StateCapture.capture(List.of(old), budget, start.identities()).snapshot);
            } catch (StateCapture.TooLarge tooLarge) {
                long ms = (System.nanoTime() - started) / 1_000_000;
                assertTrue(ms < 3 * budget / 1_000_000 + 500, "shape " + shape + " gave up after " + ms + " ms");
                continue;
            }
            Box fresh = new Box();
            fresh.a = graph.get();
            long mergeStart = System.nanoTime();
            StateMerger.merge(StateCapture.capture(List.of(fresh)), base, last, StateFuzzTest.class.getClassLoader());
            long ms = (System.nanoTime() - mergeStart) / 1_000_000;
            assertTrue(ms < 10_000, "shape " + shape + ": merge took " + ms + " ms");
            assertTrue(fresh.b.equals(1), "shape " + shape);
            System.out.println("huge graph " + shape + ": merged in " + ms + " ms");
        }
    }
}
