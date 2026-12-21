package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.launcher.AgentJarLocator;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Restarts a real JVM through the agent after a structural change and checks that the app's state
 * comes back without any DevState code. The app can't have a terminal here, so it runs on a
 * stand-in {@code dev.tamboui.tui.TuiRunner} with the same {@code run(EventHandler, Renderer)}
 * signature; the agent instruments it exactly like the real one. Events are lines on stdin.
 */
@Execution(ExecutionMode.CONCURRENT) // every test starts its own JVM in its own directory
class AutoRestoreIT {

    private static final String EVENT_HANDLER = """
        package dev.tamboui.tui;
        public interface EventHandler { boolean handle(String event, Object runner); }
        """;

    private static final String RENDERER = """
        package dev.tamboui.tui;
        public interface Renderer { void render(); }
        """;

    private static final String TUI_RUNNER = """
        package dev.tamboui.tui;
        import java.io.*;
        import java.util.concurrent.*;
        public class TuiRunner {
            private volatile boolean running = true;
            public void run(EventHandler handler, Renderer renderer) throws Exception {
                BlockingQueue<String> events = new LinkedBlockingQueue<>();
                Thread input = new Thread(() -> {
                    try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in))) {
                        String line;
                        while ((line = in.readLine()) != null) events.add(line);
                    } catch (IOException ignored) {
                    }
                });
                input.setDaemon(true);
                input.start();
                renderer.render();
                while (running) {
                    String event = events.poll(20, TimeUnit.MILLISECONDS);
                    if (event != null && handler.handle(event, this)) renderer.render();
                }
            }
            public void quit() { running = false; }
            public void dispatch(dev.tamboui.tui.event.Event event) {}
            public boolean isRunning() { return running; }
        }
        """;

    // Just enough of TamboUI's event API for the agent's TamboUiBridge to link, so that the
    // restart quits the runner instead of waiting for the agent's exit timeout.
    private static final String EVENT = """
        package dev.tamboui.tui.event;
        public interface Event {}
        """;

    private static final String RESIZE_EVENT = """
        package dev.tamboui.tui.event;
        public record ResizeEvent(int width, int height) implements Event {
            public static ResizeEvent of(int width, int height) { return new ResizeEvent(width, height); }
        }
        """;

    private static final String MAIN = """
        package app;
        import dev.tamboui.tui.TuiRunner;
        public class Main {
            public static void main(String[] args) throws Exception {
                Model model = new Model();
                new TuiRunner().run(
                        (event, runner) -> model.apply(event),
                        () -> System.out.println(ProcessHandle.current().pid() + " " + model.describe()));
            }
        }
        """;

    /**
     * Like TamboUI's {@code ToolkitApp}: the app keeps its runner in a field while it runs and clears
     * it when the run loop has returned, before the JVM exits.
     */
    private static final String FRAMEWORK_MAIN = """
        package app;
        import dev.tamboui.tui.TuiRunner;
        public class Main {
            /** Like the Toolkit's ToolkitRunner: a plain object around the TuiRunner. */
            static final class AppRunner {
                final TuiRunner tui = new TuiRunner();
                final String name = "toolkit";
                void render(Main app) { app.render(); }
            }
            private AppRunner runner;
            private final Model model = new Model();
            public static void main(String[] args) throws Exception {
                new Main().start();
            }
            void start() throws Exception {
                AppRunner r = new AppRunner();
                try {
                    runner = r;
                    r.tui.run((event, x) -> model.apply(event), () -> r.render(this));
                } finally {
                    runner = null;
                }
            }
            void render() {
                System.out.println(ProcessHandle.current().pid() + " "
                        + (runner == null ? "runner lost " : "") + model.describe());
            }
        }
        """;

    private static String model(String extraField, String extraDescribe, String title) {
        return """
            package app;
            import java.util.*;
            public class Model {
                private int count;
                private final List<String> items = new ArrayList<>();
                private String title = "%s";
                %s
                boolean apply(String event) {
                    if (event.equals("+")) count++;
                    else if (event.startsWith("add:")) items.add(event.substring(4));
                    else return false;
                    return true;
                }
                String describe() {
                    return "count=" + count + " items=" + items + " title=" + title%s + " .";
                }
            }
            """.formatted(title, extraField, extraDescribe);
    }

    @TempDir
    Path tmp;

    private Process process;
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();

    @AfterEach
    void kill() {
        if (process != null) {
            process.destroyForcibly();
        }
    }

    @Test
    void structuralChangeRestartKeepsStateWithoutDevState() throws Exception {
        Path session = prepare(true);
        start(session);
        String first = await("count=0 items=[] title=v1 .");

        send("+", "+", "+", "add:milk");
        await("count=3 items=[milk] title=v1 .");

        // New field (structural: needs a restart) plus a changed initial title.
        Javac.compile(
                tmp.resolve("src"),
                tmp.resolve("classes"),
                "app.Model",
                model("private int extra = 7;", " + \" extra=\" + extra", "v2"));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart");
        assertTrue(Files.exists(session.resolve(SessionLayout.APP_STATE_FILE)), "state not saved");

        Files.delete(session.resolve(SessionLayout.RESTART_MARKER)); // as the supervisor does
        start(session);
        // Runtime state is back, the new field has its initial value, and the edited title wins.
        String restored = await("count=3 items=[milk] title=v2 extra=7 .");
        assertTrue(!restored.split(" ")[0].equals(first.split(" ")[0]), "expected a new JVM");
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("restored "), log);
        assertTrue(!log.contains("quit failed"), log);
        assertTrue(Files.notExists(session.resolve(SessionLayout.APP_STATE_FILE)), "state must be used once");
    }

    private static String steppingModel(int step) {
        return """
            package app;
            public class Model {
                private int count;
                private int step = %d;
                boolean apply(String event) {
                    if (!event.equals("+")) return false;
                    count += step;
                    return true;
                }
                String describe() { return "count=" + count + " step=" + step + " ."; }
            }
            """.formatted(step);
    }

    @Test
    void editedFieldInitializerRestartsAndWinsOverTheKeptState() throws Exception {
        Path session = prepare(true);
        Javac.compile(tmp.resolve("src"), tmp.resolve("classes"), "app.Model", steppingModel(1));
        start(session);
        String first = await("count=0 step=1 .");
        send("+", "+");
        await("count=2 step=1 .");

        // Only the initializer changes. The model was created once, so a hot swap wouldn't show it.
        Javac.compile(tmp.resolve("src"), tmp.resolve("classes"), "app.Model", steppingModel(5));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart");
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("constructor or field initializer changed in app.Model"), log);

        Files.delete(session.resolve(SessionLayout.RESTART_MARKER)); // as the supervisor does
        start(session);
        // The count is kept, the edited initializer wins, and the new step is what the app uses.
        String restored = await("count=2 step=5 .");
        assertTrue(!restored.split(" ")[0].equals(first.split(" ")[0]), "expected a new JVM");
        send("+");
        await("count=7 step=5 .");
    }

    @Test
    void stateIsTakenWhenTheRunLoopEndsNotAfterTheAppTidiedUp() throws Exception {
        Path session = prepare(true, FRAMEWORK_MAIN);
        start(session);
        await("count=0 items=[] title=v1 .");
        send("+", "+");
        await("count=2 items=[] title=v1 .");

        Javac.compile(
                tmp.resolve("src"),
                tmp.resolve("classes"),
                "app.Model",
                model("private int extra = 7;", " + \" extra=\" + extra", "v1"));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart");
        Files.delete(session.resolve(SessionLayout.RESTART_MARKER));
        start(session);
        // The runner field was cleared after the run loop returned; restoring that would break the app.
        String restored = await("extra=7 .");
        assertTrue(restored.split(" ", 2)[1].equals("count=2 items=[] title=v1 extra=7 ."), restored);
    }

    @Test
    void restoreCanBeSwitchedOff() throws Exception {
        Path session = prepare(false);
        start(session);
        await("count=0 items=[] title=v1 .");
        send("+", "+");
        await("count=2 items=[] title=v1 .");

        Javac.compile(
                tmp.resolve("src"),
                tmp.resolve("classes"),
                "app.Model",
                model("private int extra = 7;", " + \" extra=\" + extra", "v1"));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart");
        assertTrue(Files.notExists(session.resolve(SessionLayout.APP_STATE_FILE)));
        Files.delete(session.resolve(SessionLayout.RESTART_MARKER));
        start(session);
        await("count=0 items=[] title=v1 extra=7 .");
    }

    private Path prepare(boolean restoreState) throws Exception {
        return prepare(restoreState, MAIN);
    }

    private Path prepare(boolean restoreState, String main) throws Exception {
        Path src = tmp.resolve("src");
        Path classes = tmp.resolve("classes");
        Path session = Files.createDirectories(tmp.resolve("session"));
        Javac.compile(src, classes, "dev.tamboui.tui.event.Event", EVENT);
        Javac.compile(src, classes, "dev.tamboui.tui.event.ResizeEvent", RESIZE_EVENT);
        Javac.compile(src, classes, "dev.tamboui.tui.EventHandler", EVENT_HANDLER);
        Javac.compile(src, classes, "dev.tamboui.tui.Renderer", RENDERER);
        Javac.compile(src, classes, "dev.tamboui.tui.TuiRunner", TUI_RUNNER);
        Javac.compile(src, classes, "app.Model", model("", "", "v1"));
        Javac.compile(src, classes, "app.Main", main);
        Files.writeString(
                session.resolve(SessionLayout.CONFIG_FILE),
                SessionLayout.KEY_CLASSES_DIRS + "=" + classes.toString().replace("\\", "\\\\") + "\n"
                        + SessionLayout.KEY_OVERLAY + "=false\n"
                        + SessionLayout.KEY_RESTORE_STATE + "=" + restoreState + "\n");
        return session;
    }

    private void start(Path session) throws Exception {
        lines.clear();
        Path agent = AgentJarLocator.locate(tmp);
        process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-javaagent:" + agent + "=" + session,
                        "-cp",
                        tmp.resolve("classes").toString(),
                        "app.Main")
                .redirectErrorStream(true)
                .start();
        Process p = process;
        Thread.ofVirtual().start(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                r.lines().forEach(lines::add);
            } catch (Exception ignored) {
                // process ended
            }
        });
    }

    private void send(String... events) throws Exception {
        OutputStream in = process.getOutputStream();
        for (String e : events) {
            in.write((e + "\n").getBytes(StandardCharsets.UTF_8));
        }
        in.flush();
    }

    private String await(String suffix) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        StringBuilder seen = new StringBuilder();
        while (System.nanoTime() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line != null) {
                seen.append(line).append('\n');
                if (line.endsWith(suffix)) {
                    return line;
                }
            }
        }
        fail("never saw output ending with '" + suffix + "', got:\n" + seen);
        return null;
    }
}
