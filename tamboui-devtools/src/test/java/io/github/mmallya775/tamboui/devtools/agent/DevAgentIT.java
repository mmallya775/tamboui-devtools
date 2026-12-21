package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.launcher.AgentJarLocator;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs a plain (non-TUI) program with the agent attached and changes its classes underneath it.
 */
class DevAgentIT {

    private static final String MAIN = """
        package app;
        public class Main {
            public static void main(String[] args) throws Exception {
                for (int i = 0; i < 400; i++) {
                    System.out.println(ProcessHandle.current().pid() + " " + Greeter.message());
                    Thread.sleep(50);
                }
            }
        }
        """;

    private static String greeter(String body) {
        return "package app;\npublic class Greeter {\n" + body + "\n}\n";
    }

    @TempDir
    Path tmp;

    private Path src;
    private Path classes;
    private Path session;
    private Process process;
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();

    @AfterEach
    void kill() {
        if (process != null) {
            process.destroyForcibly();
        }
    }

    @Test
    void halfWrittenClassFileIsNeitherSwappedNorRestartedInto() throws Exception {
        // An IDE or build writes class files in place, and may stall in the middle of one. A restart
        // then would launch the app on the broken class, with no reload left to repair it.
        String pid = start();
        Path file = classes.resolve("app/Greeter.class");
        for (int stallMillis : new int[] {800, 4_000}) { // finished while the agent waits for it, and later
            String version = "stalled for " + stallMillis;
            Path staged = tmp.resolve("staged-" + stallMillis);
            Javac.compile(
                    src,
                    staged,
                    "app.Greeter",
                    greeter("public static String message() { return \"" + version + "\"; }"));
            byte[] bytes = Files.readAllBytes(staged.resolve("app/Greeter.class"));
            try (OutputStream out = Files.newOutputStream(file)) {
                out.write(bytes, 0, bytes.length / 2);
                out.flush();
                Thread.sleep(stallMillis);
                out.write(bytes, bytes.length / 2, bytes.length - bytes.length / 2);
            }
            assertEquals(pid, await(version).split(" ")[0], "must not restart the JVM");
        }
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertFalse(log.contains("restarting"), log);
    }

    @Test
    void methodBodyChangesAreSwappedAndStructuralChangesRestart() throws Exception {
        String pid = start();

        // 1. Method body change: swapped into the same process.
        Javac.compile(src, classes, "app.Greeter", greeter("public static String message() { return \"v2\"; }"));
        String second = await(" v2");
        assertEquals(pid, second.split(" ")[0], "hot swap must not restart the JVM");

        // 2. Structural change (new field): the agent asks for a restart and exits.
        Javac.compile(
                src,
                classes,
                "app.Greeter",
                greeter("static int added = 1;\npublic static String message() { return \"v3\"; }"));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart");
        assertTrue(Files.exists(session.resolve(SessionLayout.RESTART_MARKER)), "restart marker missing");
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("hot-swapped 1 class(es): [app.Greeter]"), log);
        assertTrue(log.contains("restarting: structural change"), log);
    }

    /** Starts the app with the agent; returns its pid once it prints v1. */
    private String start() throws Exception {
        src = tmp.resolve("src");
        classes = tmp.resolve("classes");
        session = Files.createDirectories(tmp.resolve("session"));
        Javac.compile(src, classes, "app.Greeter", greeter("public static String message() { return \"v1\"; }"));
        Javac.compile(src, classes, "app.Main", MAIN);
        Files.writeString(
                session.resolve(SessionLayout.CONFIG_FILE),
                SessionLayout.KEY_CLASSES_DIRS + "=" + classes.toString().replace("\\", "\\\\") + "\n");
        Path agent = AgentJarLocator.locate(tmp);
        process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-javaagent:" + agent + "=" + session,
                        "-cp",
                        classes.toString(),
                        "app.Main")
                .redirectErrorStream(true)
                .start();
        Thread.ofVirtual().start(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(lines::add);
            } catch (Exception ignored) {
                // process ended
            }
        });
        return await(" v1").split(" ")[0];
    }

    private String await(String suffix) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line != null && line.endsWith(suffix)) {
                return line;
            }
        }
        fail("never saw output ending with '" + suffix + "'");
        return null;
    }
}
