package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The supervisor as a real process (the CLI), stopped and confronted with misbehaving apps. */
class SupervisorProcessIT {

    @TempDir
    Path project;

    private Process supervisor;

    @AfterEach
    void cleanUp() throws Exception {
        Files.writeString(project.resolve("stop"), "");
        if (supervisor != null) {
            supervisor.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
        readPid().flatMap(ProcessHandle::of).ifPresent(ProcessHandle::destroyForcibly);
    }

    @Test
    void stoppingTheSupervisorStopsTheApp() throws Exception {
        start(app(""));
        ProcessHandle app = awaitApp();

        supervisor.destroy(); // SIGTERM, as from `kill` or an IDE's stop button
        assertTrue(supervisor.waitFor(10, TimeUnit.SECONDS), "supervisor did not exit");
        assertTrue(app.onExit().toCompletableFuture().isDone() || awaitExit(app, 5), "app left running");
    }

    @Test
    void appEndsWhenTheSupervisorIsKilled() throws Exception {
        start(app(""));
        ProcessHandle app = awaitApp();
        ProcessHandle standby = awaitStandby();

        // SIGKILL (kill -9, an IDE's force stop): no shutdown hook runs in the supervisor. The app
        // must not live on in the background, holding the terminal in raw mode, and neither may
        // the JVM kept ready for the next restart.
        supervisor.destroyForcibly();
        assertTrue(supervisor.waitFor(10, TimeUnit.SECONDS), "supervisor did not exit");
        assertTrue(awaitExit(app, 5), "app left running");
        assertTrue(awaitExit(standby, 5), "standby JVM left running");
    }

    @Test
    void stoppingTheSupervisorStopsTheStandbyJvm() throws Exception {
        start(app(""));
        awaitApp();
        ProcessHandle standby = awaitStandby();

        supervisor.destroy();
        assertTrue(supervisor.waitFor(10, TimeUnit.SECONDS), "supervisor did not exit");
        assertTrue(awaitExit(standby, 5), "standby JVM left running");
    }

    @Test
    void appThatHangsInShutdownIsKilled() throws Exception {
        start(app("Runtime.getRuntime().addShutdownHook(new Thread(() -> {"
                + " try { Thread.sleep(60_000); } catch (InterruptedException e) { } }));"));
        ProcessHandle app = awaitApp();

        supervisor.destroy();
        assertTrue(supervisor.waitFor(15, TimeUnit.SECONDS), "supervisor did not exit");
        assertTrue(awaitExit(app, 5), "app left running");
    }

    @Test
    void appThatHangsInShutdownEndsWhenTheSupervisorIsKilled() throws Exception {
        start(app("Runtime.getRuntime().addShutdownHook(new Thread(() -> {"
                + " try { Thread.sleep(60_000); } catch (InterruptedException e) { } }));"));
        ProcessHandle app = awaitApp();
        awaitStandby(); // the agent is up by then

        // Nobody is left to kill the app once it hangs: it has to end by itself.
        supervisor.destroyForcibly();
        assertTrue(awaitExit(app, 15), "app left running");
    }

    @Test
    void appStillBootingEndsWhenTheSupervisorIsKilled() throws Exception {
        start(app(""));
        ProcessHandle app = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (app == null) {
            if (System.nanoTime() > deadline) {
                fail("app did not start: " + Files.readString(project.resolve("supervisor.out")));
            }
            app = supervisor.children().findFirst().orElse(null);
        }
        // Killed before the agent runs: the app has another parent by the time the agent looks.
        supervisor.destroyForcibly();
        try {
            assertTrue(awaitExit(app, 10), "app left running");
        } finally {
            app.destroyForcibly();
        }
    }

    @Test
    void appCrashingAtStartIsNotRelaunchedInALoop() throws Exception {
        start("""
            package app;
            import java.nio.file.*;
            public class Main {
                public static void main(String[] args) throws Exception {
                    Files.writeString(Path.of("starts"), "x", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    System.exit(3);
                }
            }
            """);
        // Wait until the supervisor saw the crash (a fixed wait failed on a busy machine before the
        // app had even started), then give a wrong relaunch time to happen.
        Path logFile = project.resolve("target/tamboui-dev").resolve(SessionLayout.LOG_FILE);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!(Files.exists(logFile) && Files.readString(logFile).contains("exited with code 3"))) {
            if (System.nanoTime() > deadline) {
                fail("crash not noticed: " + Files.readString(project.resolve("supervisor.out")));
            }
            Thread.sleep(50);
        }
        Thread.sleep(1_500);
        assertEquals(1, Files.readString(project.resolve("starts")).length(), "relaunched without a change");
        assertTrue(supervisor.isAlive(), "the session must wait for a fix");
    }

    private static String app(String setup) {
        return """
            package app;
            import java.nio.file.*;
            public class Main {
                public static void main(String[] args) throws Exception {
                    %s
                    Files.writeString(Path.of("app.pid"), Long.toString(ProcessHandle.current().pid()));
                    while (!Files.exists(Path.of("stop"))) {
                        Thread.sleep(50);
                    }
                }
            }
            """.formatted(setup);
    }

    private void start(String mainSource) throws Exception {
        Path src = project.resolve("src/main/java");
        Path classes = project.resolve("target/classes");
        Javac.compile(src, classes, "app.Main", mainSource);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        supervisor = new ProcessBuilder(
                        java.toString(),
                        "-cp",
                        Path.of("target/classes").toAbsolutePath().toString(),
                        DevLauncher.class.getName(),
                        "--main",
                        "app.Main",
                        "--classes",
                        classes.toString(),
                        "--sources",
                        src.toString(),
                        "--workdir",
                        project.toString())
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(project.resolve("supervisor.out").toFile())
                .start();
    }

    private ProcessHandle awaitApp() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            Optional<ProcessHandle> app = readPid().flatMap(ProcessHandle::of);
            if (app.isPresent()) {
                return app.get();
            }
            Thread.sleep(50);
        }
        fail("app did not start: " + Files.readString(project.resolve("supervisor.out")));
        return null;
    }

    /** The JVM the supervisor keeps ready for the next restart. */
    private ProcessHandle awaitStandby() throws Exception {
        Path log = project.resolve("target/tamboui-dev").resolve(SessionLayout.LOG_FILE);
        java.util.regex.Pattern started = java.util.regex.Pattern.compile("standby JVM started \\(pid (\\d+)\\)");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            java.util.regex.Matcher m = started.matcher(Files.exists(log) ? Files.readString(log) : "");
            if (m.find()) {
                Optional<ProcessHandle> standby = ProcessHandle.of(Long.parseLong(m.group(1)));
                assertTrue(standby.isPresent(), "standby JVM already gone");
                return standby.get();
            }
            Thread.sleep(50);
        }
        fail("no standby JVM: " + (Files.exists(log) ? Files.readString(log) : ""));
        return null;
    }

    private Optional<Long> readPid() {
        try {
            String text = Files.readString(project.resolve("app.pid")).strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(Long.parseLong(text));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static boolean awaitExit(ProcessHandle process, int seconds) throws Exception {
        try {
            process.onExit().get(seconds, TimeUnit.SECONDS);
            return true;
        } catch (java.util.concurrent.TimeoutException e) {
            return !process.isAlive();
        }
    }
}
