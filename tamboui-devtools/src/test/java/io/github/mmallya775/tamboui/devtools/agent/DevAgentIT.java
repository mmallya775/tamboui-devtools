package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.launcher.AgentJarLocator;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.io.BufferedReader;
import java.io.InputStreamReader;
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

    private Process process;
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();

    @AfterEach
    void kill() {
        if (process != null) {
            process.destroyForcibly();
        }
    }

    @Test
    void methodBodyChangesAreSwappedAndStructuralChangesRestart() throws Exception {
        Path src = tmp.resolve("src");
        Path classes = tmp.resolve("classes");
        Path session = Files.createDirectories(tmp.resolve("session"));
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

        String first = await(" v1");
        String pid = first.split(" ")[0];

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
