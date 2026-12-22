package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives a whole dev session the way a user would: by editing source files. The app is a plain
 * program writing to a file (the supervisor hands the real terminal to the app, so stdout cannot
 * be captured here).
 */
class DevSessionIT {

    private static final String MAIN = """
        package app;
        import java.nio.file.*;
        public class Main {
            static class State implements java.io.Serializable { int ticks; }
            public static void main(String[] args) throws Exception {
                State state = io.github.mmallya775.tamboui.devtools.DevState.retain("state", State::new);
                Path out = Path.of("out.txt");
                while (!Files.exists(Path.of("stop"))) {
                    state.ticks++;
                    Files.writeString(out, ProcessHandle.current().pid() + " " + state.ticks + " "
                            + Greeter.message() + " " + Main.class.getModule().isNativeAccessEnabled() + "\\n");
                    Thread.sleep(50);
                }
            }
        }
        """;

    @TempDir
    Path project;

    private CompletableFuture<Integer> session;

    @AfterEach
    void stop() throws Exception {
        Files.writeString(project.resolve("stop"), "");
        if (session != null) {
            session.get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void editsAreSwappedRestartedAndReportedUntilTheAppQuits() throws Exception {
        Path src = project.resolve("src/main/java");
        Path res = Files.createDirectories(project.resolve("src/main/resources"));
        Path classes = project.resolve("target/classes");
        Javac.compile(src, classes, "app.Greeter", greeter("return \"v1\";"));
        Javac.compile(src, classes, "app.Main", MAIN);

        DevConfig config = DevConfig.builder()
                .mainClass("app.Main")
                .classesDir(classes)
                .runtimeClasspath(List.of(classes, Path.of("target/classes")))
                .sourceDirs(List.of(src))
                .resourceDirs(List.of(res))
                .workingDir(project)
                .build();
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        session = CompletableFuture.supplyAsync(() -> {
            try {
                return new DevSession(config, new PrintStream(console, true)).run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        String[] v1 = await("v1");
        // Terminal libraries such as JLine call native code; without this the JDK prints a warning
        // over the app's screen on every start (and future JDKs refuse the call).
        assertEquals("true", v1[3], "native access must be enabled for the app");

        // Method body edit: compiled by the supervisor, swapped by the agent, same JVM, state intact.
        Files.writeString(src.resolve("app/Greeter.java"), greeter("return \"v2\";"));
        String[] v2 = await("v2");
        assertEquals(v1[0], v2[0], "hot swap must keep the JVM");

        // Structural edit: restart in a new JVM, DevState keeps counting.
        int ticksBefore = Integer.parseInt(await("v2")[1]);
        Files.writeString(
                src.resolve("app/Greeter.java"),
                "package app;\npublic class Greeter {\n static String extra = \"v3\";\n"
                        + " public static String message() { return extra; }\n}\n");
        String[] v3 = await("v3");
        assertNotEquals(v1[0], v3[0], "structural change must restart the JVM");
        assertTrue(Integer.parseInt(v3[1]) > ticksBefore, "DevState was not restored: " + v3[1]);

        // Compile error: published for the in-app badge, app keeps running.
        Files.writeString(src.resolve("app/Greeter.java"), greeter("return oops;"));
        Path status = config.sessionDir().resolve(SessionLayout.STATUS_FILE);
        awaitFile(status, "ERROR");
        assertTrue(Files.readAllLines(status).get(1).startsWith("Greeter.java:"), Files.readString(status));

        // Resource edit: copied to the classes dir and the app restarted.
        String pidBeforeResource = await("v3")[0];
        Files.writeString(res.resolve("app.css"), "x { }");
        awaitFile(classes.resolve("app.css"), "x { }");
        String pidAfterResource = awaitNewPid(pidBeforeResource);
        assertNotEquals(pidBeforeResource, pidAfterResource);

        // The user quits: the session ends with the app's exit code.
        Files.writeString(project.resolve("stop"), "");
        assertEquals(0, session.get(20, TimeUnit.SECONDS));
        session = null;
        String log = Files.readString(config.sessionDir().resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("dev session finished"), log);
        // A port file left behind would send later pokes to whatever listens on that port now.
        assertFalse(Files.exists(config.sessionDir().resolve(SessionLayout.AGENT_PORT_FILE)), "stale agent.port");
    }

    @Test
    void withoutAStandbyJvmRestartsLeaveNoFilesPerProcess() throws Exception {
        Path src = project.resolve("src/main/java");
        Path classes = project.resolve("target/classes");
        Javac.compile(src, classes, "app.Greeter", greeter("return \"v1\";"));
        Javac.compile(src, classes, "app.Main", MAIN);
        DevConfig config = DevConfig.builder()
                .mainClass("app.Main")
                .classesDir(classes)
                .runtimeClasspath(List.of(classes, Path.of("target/classes")))
                .sourceDirs(List.of(src))
                .workingDir(project)
                .standby(false)
                .build();
        session = CompletableFuture.supplyAsync(() -> {
            try {
                return new DevSession(config, new PrintStream(new ByteArrayOutputStream(), true)).run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        String pid = await("v1")[0];
        Files.writeString(
                src.resolve("app/Greeter.java"),
                "package app;\npublic class Greeter {\n static String extra = \"v2\";\n"
                        + " public static String message() { return extra; }\n}\n");
        assertNotEquals(pid, await("v2")[0], "structural change must restart the JVM");

        // The agent records the JVM's settings for standby JVMs, in a file named after the process.
        assertFalse(
                Files.exists(config.sessionDir().resolve(SessionLayout.classInitSettings(Long.parseLong(pid)))),
                "settings of the ended run left behind");
    }

    @Test
    void anAppThatHangsInShutdownIsRestartedAllTheSame() throws Exception {
        Path src = project.resolve("src/main/java");
        Path classes = project.resolve("target/classes");
        Javac.compile(src, classes, "app.Greeter", greeter("return \"v1\";"));
        Javac.compile(src, classes, "app.Main", MAIN.replace("Path out =", """
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                while (!Files.exists(Path.of("stop"))) {
                    try { Thread.sleep(50); } catch (InterruptedException e) { }
                }
            }));
            Path out =\
            """));
        DevConfig config = DevConfig.builder()
                .mainClass("app.Main")
                .classesDir(classes)
                .runtimeClasspath(List.of(classes, Path.of("target/classes")))
                .sourceDirs(List.of(src))
                .workingDir(project)
                .build();
        session = CompletableFuture.supplyAsync(() -> {
            try {
                return new DevSession(config, new PrintStream(new ByteArrayOutputStream(), true)).run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        String[] v1 = await("v1");

        Files.writeString(
                src.resolve("app/Greeter.java"),
                "package app;\npublic class Greeter {\n static String extra = \"v2\";\n"
                        + " public static String message() { return extra; }\n}\n");

        String[] v2 = await("v2");
        assertNotEquals(v1[0], v2[0], "structural change must restart the JVM");
        assertTrue(Integer.parseInt(v2[1]) > Integer.parseInt(v1[1]), "DevState was not restored: " + v2[1]);
        String log = Files.readString(config.sessionDir().resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("the app hangs in shutdown, ending it"), log);
    }

    @Test
    void stoppingTheSessionDuringARestartStartsNoOtherApp() throws Exception {
        Path src = project.resolve("src/main/java");
        Path classes = project.resolve("target/classes");
        Javac.compile(src, classes, "app.Greeter", greeter("return \"v1\";"));
        // Slow to shut down, so that the session is stopped while the restart is going on.
        Javac.compile(
                src,
                classes,
                "app.Main",
                MAIN.replace(
                        "Path out =",
                        "Runtime.getRuntime().addShutdownHook(new Thread(() -> {"
                                + " try { Thread.sleep(1_000); } catch (InterruptedException e) { } })); Path out ="));
        DevConfig config = DevConfig.builder()
                .mainClass("app.Main")
                .classesDir(classes)
                .runtimeClasspath(List.of(classes, Path.of("target/classes")))
                .sourceDirs(List.of(src))
                .workingDir(project)
                .build();
        DevSession devSession = new DevSession(config, new PrintStream(new ByteArrayOutputStream(), true));
        Thread run = Thread.ofPlatform().start(() -> {
            try {
                devSession.run();
            } catch (Exception e) {
                // interrupted below
            }
        });
        try {
            String pid = await("v1")[0];
            Files.writeString(
                    src.resolve("app/Greeter.java"),
                    "package app;\npublic class Greeter {\n static String extra = \"v2\";\n"
                            + " public static String message() { return extra; }\n}\n");
            awaitFile(config.sessionDir().resolve(SessionLayout.RESTART_MARKER), "");

            devSession.shutDown(); // what the JVM's shutdown hook does

            assertFalse(
                    ProcessHandle.of(Long.parseLong(pid))
                            .map(ProcessHandle::isAlive)
                            .orElse(false),
                    "app left");
            // Time for a wrong relaunch, which the ending JVM would leave behind.
            Thread.sleep(500);
            String log = Files.readString(config.sessionDir().resolve(SessionLayout.LOG_FILE));
            assertEquals(1, log.split("app started", -1).length - 1, log);
        } finally {
            Files.writeString(project.resolve("stop"), "");
            run.interrupt();
            run.join(20_000);
        }
    }

    private static String greeter(String body) {
        return "package app;\npublic class Greeter {\n public static String message() { " + body + " }\n}\n";
    }

    private String[] await(String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            String[] line = read();
            if (line != null && line[2].equals(message)) {
                return line;
            }
            Thread.sleep(50);
        }
        fail("app never printed " + message + "; last: "
                + String.join(" ", String.valueOf(read() == null ? "-" : String.join(" ", read()))));
        return null;
    }

    private String awaitNewPid(String oldPid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            String[] line = read();
            if (line != null && !line[0].equals(oldPid)) {
                return line[0];
            }
            Thread.sleep(50);
        }
        fail("app was not restarted");
        return null;
    }

    private String[] read() throws Exception {
        Path out = project.resolve("out.txt");
        if (!Files.exists(out)) {
            return null;
        }
        String[] parts = Files.readString(out).strip().split(" ");
        return parts.length == 4 ? parts : null;
    }

    private static void awaitFile(Path file, String prefix) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (Files.exists(file) && Files.readString(file).startsWith(prefix)) {
                return;
            }
            Thread.sleep(50);
        }
        fail(file + " never started with " + prefix);
    }
}
