package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.launcher.AgentJarLocator;
import io.github.mmallya775.tamboui.devtools.launcher.AgentPoke;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Differential fuzzing of hot swap: "edit, then hot swap" must behave like "edit, then run fresh".
 * <p>
 * A case starts an app JVM with the agent on a generated program ({@link SwapFuzzProgram}), then
 * applies a seeded series of edits: compile, publish the classes, poke the agent, and ask the app
 * for its output. After every step the agent either swapped, and then the output must equal that
 * of the same version run fresh (in a class loader of the test JVM), or it asked for a restart, and
 * then the app must exit, and is launched again on the current version. Long-lived objects created
 * by the first version must keep working and never run another feature's code. No step may log an
 * internal failure or print anything the program didn't.
 */
final class SwapFuzz {

    /** One detected problem. */
    record Failure(String kind, int step, String detail) {
        @Override
        public String toString() {
            return kind + " at step " + step + ": " + detail;
        }
    }

    /** What happened to one version. */
    enum Outcome {
        SWAPPED,
        NOTHING_TO_SWAP,
        RESTART,
        UNCHANGED,
        COMPILE_ERROR
    }

    /** Result of a case. */
    record Result(
            long seed,
            Map<Outcome, Integer> outcomes,
            Map<String, Integer> restartReasons,
            Failure failure,
            List<SwapFuzzProgram> versions) {}

    private static final JavaCompiler JAVAC = ToolProvider.getSystemJavaCompiler();

    private final Path dir;
    private final boolean debugInfo;
    private final long pauseMillis;

    SwapFuzz(Path dir, boolean debugInfo) {
        this(dir, debugInfo, 0);
    }

    /** @param pauseMillis how long to wait after each class file put into the app's classes directory */
    SwapFuzz(Path dir, boolean debugInfo, long pauseMillis) {
        this.dir = dir;
        this.debugInfo = debugInfo;
        this.pauseMillis = pauseMillis;
    }

    /** Generates and runs case {@code seed}: a first version and {@code steps} edits. */
    Result runCase(long seed, int steps) throws Exception {
        Random rnd = new Random(seed);
        List<SwapFuzzProgram> versions = new ArrayList<>();
        SwapFuzzProgram p = SwapFuzzProgram.initial(rnd);
        versions.add(p);
        for (int i = 0; i < steps; i++) {
            p = p.mutate(rnd);
            versions.add(p);
        }
        Result r = run(versions);
        return new Result(seed, r.outcomes(), r.restartReasons(), r.failure(), versions);
    }

    /** Runs a series of versions: the first is launched, the others are swapped in one by one. */
    Result run(List<SwapFuzzProgram> versions) throws Exception {
        Map<Outcome, Integer> outcomes = new TreeMap<>();
        Map<String, Integer> reasons = new TreeMap<>();
        Files.createDirectories(dir);
        Path classes = dir.resolve("classes");
        deleteTree(classes);
        Files.createDirectories(classes);
        int compiled = 0;
        App app = null;
        try {
            // The first version must compile; edits that don't are skipped, like a save with errors.
            int first = 0;
            Path stage = null;
            while (first < versions.size()) {
                stage = compile(versions.get(first), compiled++);
                if (stage != null) {
                    break;
                }
                outcomes.merge(Outcome.COMPILE_ERROR, 1, Integer::sum);
                first++;
            }
            if (stage == null) {
                return new Result(0, outcomes, reasons, null, versions);
            }
            Reference ref = reference(stage);
            publish(stage, classes);
            app = App.launch(dir, classes);
            Failure f = app.check(ref, null, first);
            if (f != null) {
                return new Result(0, outcomes, reasons, f, versions);
            }
            Reference previous = ref;
            for (int step = first + 1; step < versions.size(); step++) {
                stage = compile(versions.get(step), compiled++);
                if (stage == null) {
                    outcomes.merge(Outcome.COMPILE_ERROR, 1, Integer::sum);
                    continue;
                }
                ref = reference(stage);
                if (!publish(stage, classes)) {
                    outcomes.merge(Outcome.UNCHANGED, 1, Integer::sum);
                    continue;
                }
                String outcome = app.pokeAndAwaitOutcome();
                if (outcome == null) {
                    return new Result(
                            0,
                            outcomes,
                            reasons,
                            new Failure("NO_OUTCOME", step, "agent logged nothing after the poke\n" + app.newLog()),
                            versions);
                }
                if (outcome.contains("restarting: ")) {
                    outcomes.merge(Outcome.RESTART, 1, Integer::sum);
                    reasons.merge(reasonCategory(outcome), 1, Integer::sum);
                    if (!app.awaitExit()) {
                        return new Result(
                                0,
                                outcomes,
                                reasons,
                                new Failure("NO_EXIT", step, "restart requested but the app kept running"),
                                versions);
                    }
                    if (!Files.exists(app.session.resolve(SessionLayout.RESTART_MARKER))) {
                        return new Result(0, outcomes, reasons, new Failure("NO_MARKER", step, outcome), versions);
                    }
                    String internal = app.internalProblems();
                    if (internal != null) {
                        return new Result(0, outcomes, reasons, new Failure("INTERNAL", step, internal), versions);
                    }
                    app = App.launch(dir, classes);
                    f = app.check(ref, null, step);
                } else {
                    outcomes.merge(
                            outcome.contains("hot-swapped") ? Outcome.SWAPPED : Outcome.NOTHING_TO_SWAP,
                            1,
                            Integer::sum);
                    f = app.check(ref, previous, step);
                }
                if (f != null) {
                    return new Result(0, outcomes, reasons, f, versions);
                }
                previous = ref;
            }
            String internal = app.internalProblems();
            if (internal != null) {
                return new Result(
                        0, outcomes, reasons, new Failure("INTERNAL", versions.size() - 1, internal), versions);
            }
            return new Result(0, outcomes, reasons, null, versions);
        } finally {
            if (app != null) {
                app.close();
            }
        }
    }

    private static String reasonCategory(String line) {
        String r = line.substring(line.indexOf("restarting: ") + "restarting: ".length());
        int paren = r.indexOf(" (");
        String detail = paren >= 0 ? r.substring(paren + 2) : r;
        detail = detail.replaceAll("[0-9]+", "N");
        if (r.startsWith("redefinition of")) {
            return "jvm: "
                    + detail.replaceAll(".*(java\\.lang\\.[A-Za-z]+(Error|Exception)): ?", "$1 ")
                            .strip();
        }
        return detail.length() > 90 ? detail.substring(0, 90) : detail;
    }

    // ------------------------------------------------------------------------------------------
    // Compiling and the fresh reference

    /** @return the directory with the compiled classes, or null if the version doesn't compile */
    private Path compile(SwapFuzzProgram p, int n) throws IOException {
        Path src = dir.resolve("src-" + n);
        Path out = dir.resolve("stage-" + n);
        deleteTree(src);
        deleteTree(out);
        Files.createDirectories(out);
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-implicit:none", "-proc:none"));
        if (debugInfo) {
            args.add("-g");
        }
        for (Map.Entry<String, String> e : p.sources().entrySet()) {
            Path file = src.resolve(e.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue());
            args.add(file.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = JAVAC.run(null, err, err, args.toArray(String[]::new));
        if (rc != 0) {
            Files.writeString(dir.resolve("compile-error-" + n + ".txt"), err.toString());
            return null;
        }
        deleteTree(src);
        return out;
    }

    /** What a fresh JVM running this version shows. */
    record Reference(String probe, Set<String> heldTags) {}

    private static Reference reference(Path stage) throws Exception {
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {stage.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> harness = Class.forName("fz.Harness", true, loader);
            String probe = (String) harness.getMethod("probe").invoke(null);
            @SuppressWarnings("unchecked")
            Map<String, Supplier<String>> held =
                    (Map<String, Supplier<String>>) harness.getMethod("hold").invoke(null);
            return new Reference(escape(probe), Set.copyOf(held.keySet()));
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t");
    }

    /**
     * Moves the compiled classes into the app's classes directory the way the supervisor does
     * (atomic moves, stale classes deleted).
     *
     * @return whether any class file changed
     */
    private boolean publish(Path stage, Path classes) throws IOException, InterruptedException {
        boolean changed = false;
        List<Path> compiled;
        try (Stream<Path> s = Files.walk(stage)) {
            compiled = s.filter(Files::isRegularFile).toList();
        }
        Set<String> names = new java.util.HashSet<>();
        for (Path file : compiled) {
            String rel = stage.relativize(file).toString();
            names.add(rel);
            Path target = classes.resolve(rel);
            if (Files.exists(target) && Arrays.equals(Files.readAllBytes(target), Files.readAllBytes(file))) {
                continue;
            }
            Files.createDirectories(target.getParent());
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            changed = true;
            Thread.sleep(pauseMillis);
        }
        List<Path> existing;
        try (Stream<Path> s = Files.walk(classes)) {
            existing = s.filter(Files::isRegularFile).toList();
        }
        for (Path file : existing) {
            if (!names.contains(classes.relativize(file).toString())) {
                Files.delete(file);
                changed = true;
            }
        }
        deleteTree(stage);
        return changed;
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    // ------------------------------------------------------------------------------------------
    // The app JVM

    private static final class App implements AutoCloseable {
        private static final long TIMEOUT_MILLIS = 20_000;

        final Path session;
        private final Process process;
        private final OutputStream stdin;
        private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final List<String> noise = new ArrayList<>();
        private long logOffset;
        private Map<String, String> initialHeld;

        private App(Path session, Process process) {
            this.session = session;
            this.process = process;
            this.stdin = process.getOutputStream();
        }

        static App launch(Path dir, Path classes) throws Exception {
            Path session = dir.resolve("session");
            deleteTree(session);
            Files.createDirectories(session);
            Files.writeString(
                    session.resolve(SessionLayout.CONFIG_FILE),
                    SessionLayout.KEY_CLASSES_DIRS + "=" + classes.toString().replace("\\", "\\\\") + "\n");
            Process process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:+UseSerialGC",
                            "-Xshare:auto",
                            "-javaagent:" + AgentJarLocator.locate(dir) + "=" + session,
                            "-cp",
                            classes.toString(),
                            "fz.Harness")
                    .redirectErrorStream(true)
                    .start();
            App app = new App(session, process);
            Thread.ofVirtual().start(() -> {
                try (BufferedReader r =
                        new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    r.lines().forEach(app.lines::add);
                } catch (IOException ignored) {
                    // process ended
                }
            });
            String ready = app.next("READY ");
            if (ready == null) {
                throw new IllegalStateException("app did not start: " + app.noise + "\n" + app.log());
            }
            // The poke server is up once the agent logged that it is ready, which is before main runs.
            return app;
        }

        /** Next line with that prefix; other lines are noise (the app prints nothing else). */
        private String next(String prefix) throws InterruptedException {
            long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
            while (System.currentTimeMillis() < deadline) {
                String line = lines.poll(100, TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (!process.isAlive() && lines.isEmpty()) {
                        return null;
                    }
                    continue;
                }
                if (line.startsWith(prefix)) {
                    return line.substring(prefix.length());
                }
                noise.add(line);
            }
            return null;
        }

        /**
         * Probes the app and compares with the fresh run.
         *
         * @param previous the reference of the version before the swap; null right after a launch
         */
        Failure check(Reference ref, Reference previous, int step) throws Exception {
            stdin.write("probe\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            String probe = next("P ");
            String held = next("H ");
            if (probe == null || held == null) {
                return new Failure(
                        "DIED", step, "app gave no answer (exit " + exitCode() + "): " + noise + "\n" + log());
            }
            if (!noise.isEmpty()) {
                return new Failure("NOISE", step, "app printed " + noise);
            }
            if (!probe.equals(ref.probe())) {
                return new Failure(
                        previous == null ? "WRONG_AFTER_LAUNCH" : "WRONG_AFTER_SWAP",
                        step,
                        "\n  swapped: " + probe + "\n  fresh:   " + ref.probe() + "\n" + newLog());
            }
            Map<String, String> heldNow = parseHeld(held);
            if (initialHeld == null) {
                initialHeld = heldNow;
                return null;
            }
            for (Map.Entry<String, String> e : heldNow.entrySet()) {
                // g<n>.<tag>: created by a later version, after the swap that brought it in
                String tag = e.getKey().matches("g[0-9]+\\..*")
                        ? e.getKey().substring(e.getKey().indexOf('.') + 1)
                        : e.getKey();
                String out = e.getValue();
                if (out.startsWith("!!")) {
                    return new Failure("HELD_ERROR", step, tag + " -> " + out + "\n" + newLog());
                }
                if (out.startsWith(tag + ":")) {
                    continue;
                }
                // An old object may run the body of a lambda that replaced its own in the same method
                // (removed one, added one: the planner takes that as an edit), never that of a lambda
                // that existed before and still exists.
                String ranTag = out.contains(":") ? out.substring(0, out.indexOf(':')) : out;
                boolean edit = previous != null
                        && !ref.heldTags().contains(tag)
                        && !previous.heldTags().contains(ranTag);
                if (!edit) {
                    return new Failure("HELD_RAN_OTHER_CODE", step, tag + " -> " + out + "\n" + newLog());
                }
            }
            return null;
        }

        private static Map<String, String> parseHeld(String line) {
            Map<String, String> held = new LinkedHashMap<>();
            for (String part : line.split("\t")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    held.put(part.substring(0, eq), part.substring(eq + 1));
                }
            }
            return held;
        }

        /**
         * What the agent did about the published classes. It may take several steps: its own watcher can
         * look while only some of the classes are in place, swap those (or find nothing to swap), and
         * see the rest later. Once the agent has answered a poke, it has handled everything.
         *
         * @return the agent's log line about a restart if there is one, else the last one about this
         *     change, or null if there were none
         */
        String pokeAndAwaitOutcome() throws Exception {
            long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
            while (System.currentTimeMillis() < deadline) {
                boolean handled = AgentPoke.poke(session);
                String fresh = newLog();
                String last = null;
                for (String line : fresh.lines().toList()) {
                    if (line.contains("restarting: ")) {
                        return line;
                    }
                    if (line.contains("hot-swapped ") || (last == null && line.contains("nothing to swap"))) {
                        last = line;
                    }
                }
                if (handled && last != null) {
                    logOffset += fresh.getBytes(StandardCharsets.UTF_8).length;
                    return last;
                }
                Thread.sleep(20);
            }
            return null;
        }

        String newLog() throws IOException {
            String log = log();
            byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
            return logOffset >= bytes.length
                    ? ""
                    : new String(bytes, (int) logOffset, bytes.length - (int) logOffset, StandardCharsets.UTF_8);
        }

        String log() {
            Path file = session.resolve(SessionLayout.LOG_FILE);
            try {
                return Files.exists(file) ? Files.readString(file) : "";
            } catch (IOException e) {
                return "";
            }
        }

        /** Log lines saying something went wrong inside the agent. */
        String internalProblems() {
            List<String> bad = log().lines()
                    .filter(l -> l.contains("could not prepare")
                            || l.contains("failed:")
                            || l.contains("can't be linked")
                            || l.contains("Exception")
                            || l.contains("Error"))
                    .filter(l -> !l.contains("restarting: "))
                    .toList();
            return bad.isEmpty() ? null : String.join("\n", bad);
        }

        boolean awaitExit() throws InterruptedException {
            return process.waitFor(10, TimeUnit.SECONDS);
        }

        private String exitCode() {
            return process.isAlive() ? "running" : Integer.toString(process.exitValue());
        }

        @Override
        public void close() {
            process.destroyForcibly();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Minimizing

    /**
     * Shrinks a failing series of versions: first to the last two (launch the one before the failing
     * step, swap in the failing one), then by dropping features while the same kind of failure stays.
     */
    List<SwapFuzzProgram> minimize(List<SwapFuzzProgram> versions, Failure failure) throws Exception {
        List<SwapFuzzProgram> current = versions.subList(0, failure.step() + 1);
        if (current.size() > 2) {
            List<SwapFuzzProgram> two = List.of(current.get(current.size() - 2), current.getLast());
            if (sameFailure(two, failure)) {
                current = two;
            } else {
                // drop earlier steps one at a time
                for (int i = current.size() - 3; i >= 0; i--) {
                    List<SwapFuzzProgram> shorter = new ArrayList<>(current);
                    shorter.remove(i);
                    if (sameFailure(shorter, failure)) {
                        current = shorter;
                    }
                }
            }
        }
        boolean progress = true;
        while (progress) {
            progress = false;
            Set<Integer> ids = new java.util.TreeSet<>();
            current.forEach(p -> p.features().forEach(f -> ids.add(f.id())));
            for (int id : ids) {
                List<SwapFuzzProgram> smaller =
                        current.stream().map(p -> p.without(id)).toList();
                if (sameFailure(smaller, failure)) {
                    current = smaller;
                    progress = true;
                }
            }
            List<SwapFuzzProgram> plainColors = current.stream()
                    .map(p -> p.withColors(List.of("RED", "GREEN", "BLUE"), 1))
                    .toList();
            if (!plainColors.equals(current) && sameFailure(plainColors, failure)) {
                current = plainColors;
                progress = true;
            }
        }
        return current;
    }

    private boolean sameFailure(List<SwapFuzzProgram> versions, Failure failure) throws Exception {
        Result r = run(versions);
        return r.failure() != null && r.failure().kind().equals(failure.kind());
    }

    /** Human-readable sources of a series, for reports. */
    static String describe(List<SwapFuzzProgram> versions) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < versions.size(); i++) {
            s.append("==== version ")
                    .append(i)
                    .append(": ")
                    .append(versions.get(i).features())
                    .append(' ')
                    .append(versions.get(i).colors())
                    .append(" salt ")
                    .append(versions.get(i).labelSalt())
                    .append('\n');
            versions.get(i).sources().forEach((name, src) -> {
                if (!name.equals("fz.Harness")) {
                    s.append("---- ").append(name).append('\n').append(src);
                }
            });
        }
        return s.toString();
    }
}
