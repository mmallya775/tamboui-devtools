package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Differential fuzzing of hot swap ({@link SwapFuzz}): every swapped version must behave like the
 * same version run fresh, or the agent must restart.
 * <p>
 * By default a few fixed seeds run (a few seconds). A long run:
 * <pre>
 * mvn test -pl tamboui-devtools -Dtest=SwapFuzzIT -Dswapfuzz.cases=2000 [-Dswapfuzz.seed=1]
 *     [-Dswapfuzz.steps=12] [-Dswapfuzz.threads=6] [-Dswapfuzz.out=target/swap-fuzz]
 * </pre>
 * Case {@code n} uses seed {@code swapfuzz.seed + n}, so a failure is reproduced with
 * {@code -Dswapfuzz.seed=<its seed> -Dswapfuzz.cases=1}. Failures are minimized and written, with
 * the sources of every version, to {@code swapfuzz.out}.
 */
@Execution(ExecutionMode.CONCURRENT)
class SwapFuzzIT {

    @TempDir
    Path tmp;

    @Test
    void fixedSeeds() throws Exception {
        Summary s = run(List.of(11L, 12L, 13L, 14L), 10, 4, tmp, false);
        assertTrue(s.failures.isEmpty(), s.toString());
        assertTrue(s.outcomes.getOrDefault(SwapFuzz.Outcome.SWAPPED, 0) > 0, s.toString());
    }

    /** Edits that the fuzzer found handled wrongly once, minimized; each must swap right or restart. */
    @Test
    void regressions() throws Exception {
        Map<String, List<SwapFuzzProgram>> cases = new TreeMap<>();
        cases.put(
                "anonymous classes renumbered",
                List.of(
                        program(
                                feature(SwapFuzzProgram.Kind.HELD, 1, 2, 1),
                                feature(SwapFuzzProgram.Kind.HELD, 2, 2, 1)),
                        program(
                                feature(SwapFuzzProgram.Kind.HELD, 2, 2, 1),
                                feature(SwapFuzzProgram.Kind.HELD, 1, 2, 1))));
        cases.put(
                "class loaded while preparing",
                List.of(
                        program(new SwapFuzzProgram.Feature(SwapFuzzProgram.Kind.INNER, 1, 0, 0, false, true)),
                        program(new SwapFuzzProgram.Feature(SwapFuzzProgram.Kind.INNER, 1, 1, 1, false, true))));
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, List<SwapFuzzProgram>> e : cases.entrySet()) {
            SwapFuzz.Result r = new SwapFuzz(tmp.resolve(e.getKey().replace(' ', '-')), true).run(e.getValue());
            if (r.failure() != null) {
                failures.add(e.getKey() + ": " + r.failure());
            }
        }
        assertEquals(List.of(), failures);
    }

    /** The agent's own watcher sees some classes of an edit before the others, as on a busy machine. */
    @Test
    void classesArrivingOneByOne() throws Exception {
        for (long seed : List.of(7L, 9L)) {
            SwapFuzz.Result r = new SwapFuzz(tmp.resolve("slow-" + seed), true, 400).runCase(seed, 5);
            assertNull(r.failure(), "seed " + seed + ": " + r.failure());
        }
    }

    private static SwapFuzzProgram.Feature feature(SwapFuzzProgram.Kind kind, int id, int variant, int value) {
        return new SwapFuzzProgram.Feature(kind, id, variant, value, false, false);
    }

    private static SwapFuzzProgram program(SwapFuzzProgram.Feature... features) {
        return new SwapFuzzProgram(List.of(features), List.of("RED", "GREEN", "BLUE"), 1, 100);
    }

    @Test
    @EnabledIfSystemProperty(named = "swapfuzz.cases", matches = "[0-9]+")
    void longRun() throws Exception {
        int cases = Integer.getInteger("swapfuzz.cases");
        long seed = Long.getLong("swapfuzz.seed", 1);
        int steps = Integer.getInteger("swapfuzz.steps", 12);
        int threads = Integer.getInteger(
                "swapfuzz.threads", Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        Path out =
                Path.of(System.getProperty("swapfuzz.out", "target/swap-fuzz")).toAbsolutePath();
        List<Long> seeds = new ArrayList<>();
        for (int i = 0; i < cases; i++) {
            seeds.add(seed + i);
        }
        Summary s = run(seeds, steps, threads, out, true);
        Files.createDirectories(out);
        Files.writeString(out.resolve("summary.txt"), s.toString());
        System.out.println(s);
        assertEquals(List.of(), s.failures, s.toString());
    }

    private static final class Summary {
        final Map<SwapFuzz.Outcome, Integer> outcomes = new TreeMap<>();
        final Map<String, Integer> restartReasons = new TreeMap<>();
        final List<String> failures = new ArrayList<>();
        int cases;
        long millis;

        synchronized void add(SwapFuzz.Result r, String report) {
            cases++;
            r.outcomes().forEach((k, v) -> outcomes.merge(k, v, Integer::sum));
            r.restartReasons().forEach((k, v) -> restartReasons.merge(k, v, Integer::sum));
            if (r.failure() != null) {
                failures.add("seed " + r.seed() + ": " + r.failure() + (report == null ? "" : "\n  report: " + report));
            }
        }

        @Override
        public synchronized String toString() {
            StringBuilder s = new StringBuilder();
            s.append(cases)
                    .append(" cases in ")
                    .append(millis / 1000)
                    .append(" s; outcomes ")
                    .append(outcomes);
            s.append("\nrestart reasons:\n");
            restartReasons.forEach(
                    (k, v) -> s.append("  ").append(v).append("  ").append(k).append('\n'));
            s.append(failures.size()).append(" failure(s)\n");
            failures.forEach(f -> s.append(f).append('\n'));
            return s.toString();
        }
    }

    private static Summary run(List<Long> seeds, int steps, int threads, Path out, boolean minimize) throws Exception {
        Summary summary = new Summary();
        long start = System.currentTimeMillis();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (long seed : seeds) {
                futures.add(pool.submit(() -> {
                    Path dir = out.resolve("case-" + seed);
                    SwapFuzz fuzz = new SwapFuzz(dir, seed % 4 != 0);
                    SwapFuzz.Result r = fuzz.runCase(seed, steps);
                    String report = null;
                    if (r.failure() != null && minimize) {
                        Path file = out.resolve("failure-" + seed + ".txt");
                        StringBuilder text = new StringBuilder("seed " + seed + "\n" + r.failure() + "\n\n");
                        try {
                            List<SwapFuzzProgram> small = fuzz.minimize(r.versions(), r.failure());
                            text.append("minimized:\n")
                                    .append(SwapFuzz.describe(small))
                                    .append("\n\n");
                        } catch (Exception e) {
                            text.append("minimizing failed: ").append(e).append('\n');
                        }
                        text.append("full:\n").append(SwapFuzz.describe(r.versions()));
                        Files.writeString(file, text);
                        report = file.toString();
                    }
                    if (r.failure() == null) {
                        SwapFuzz.deleteTree(dir);
                    }
                    summary.add(r, report);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        summary.millis = System.currentTimeMillis() - start;
        return summary;
    }
}
