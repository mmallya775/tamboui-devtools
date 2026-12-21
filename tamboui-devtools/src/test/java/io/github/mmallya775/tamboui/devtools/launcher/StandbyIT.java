package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restarts through a standby JVM (see {@link StandbyJvm}): the next app JVM is started and its
 * library classes are initialized while the app runs, and a restart releases it. These tests check
 * that this never runs stale or wrongly initialized code. The app writes what it sees to a file.
 */
class StandbyIT {

    /** A library whose static initializer reads a system property, and one that may load app classes. */
    private static final String LIB = """
        package lib;
        public class Lib {
            public static final String MODE = String.valueOf(System.getProperty("app.mode"));
            public static String hello() { return "lib"; }
        }
        """;

    private static final String MAIN = """
        package app;
        import java.nio.file.*;
        public class Main {
            public static void main(String[] args) throws Exception {
                %s
                Path out = Path.of("out.txt");
                while (!Files.exists(Path.of("stop"))) {
                    Files.writeString(out, ProcessHandle.current().pid() + " " + Greeter.message() + " "
                            + lib.Lib.MODE + " " + lib.Lib.hello() + "\\n");
                    Thread.sleep(50);
                }
            }
        }
        """;

    @TempDir
    Path project;

    private Path src;
    private Path classes;
    private Path libJar;
    private DevConfig config;
    private CompletableFuture<Integer> session;

    @AfterEach
    void stop() throws Exception {
        Files.writeString(project.resolve("stop"), "");
        if (session != null) {
            session.get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void restartRunsThePreparedJvmWithTheNewClasses() throws Exception {
        start("", Map.of());
        String[] v1 = await("v1");
        String standbyPid = awaitStandby(", (\\d+) classes\\)");

        // Greeter was initialized by the first run, so it is on the list the standby prepared from.
        // A structural change restarts the app: it must run the new Greeter, not one loaded early.
        editGreeter("static String extra = \"v2\";", "return extra;");
        String[] v2 = await("v2");
        assertNotEquals(v1[0], v2[0], "structural change must restart the JVM");
        assertEquals(standbyPid, v2[0], "the restart did not use the standby JVM");
        // The released app may print before the supervisor has logged that it released it.
        awaitLog("app started \\(pid " + v2[0] + "\\) in the standby JVM");
        assertEquals("null", v2[2]);

        // The library was initialized before the app's main class was even loaded, and no app
        // class was loaded before the release.
        List<String> order = initialized(Long.parseLong(v2[0]));
        assertTrue(order.indexOf("lib.Lib") >= 0 && order.indexOf("lib.Lib") < order.indexOf("app.Main"), "" + order);
        assertTrue(order.indexOf("app.Greeter") > order.indexOf("app.Main"), "" + order);

        // The session ends: no standby JVM is left behind.
        String next = awaitLog("standby JVM started \\(pid (?!" + v2[0] + "\\b)(\\d+)\\)");
        Files.writeString(project.resolve("stop"), "");
        assertEquals(0, session.get(20, TimeUnit.SECONDS));
        session = null;
        assertTrue(awaitGone(Long.parseLong(next)), "standby JVM " + next + " left running");
    }

    @Test
    void aStandbyJvmThatDiedLeavesNoFilesBehind() throws Exception {
        start("", Map.of());
        await("v1");
        long dead = Long.parseLong(awaitStandby(", (\\d+) classes\\)"));
        Path classInitLog = config.sessionDir().resolve(SessionLayout.classInitLog(dead));
        assertTrue(Files.exists(classInitLog), "no class-init log of the standby");
        ProcessHandle.of(dead).orElseThrow().destroyForcibly(); // short of memory, say
        assertTrue(awaitGone(dead));

        editGreeter("static String extra = \"v2\";", "return extra;");
        String[] v2 = await("v2");
        assertNotEquals(Long.toString(dead), v2[0]);
        assertTrue(Files.notExists(classInitLog), "the dead standby's class-init log is still there");
    }

    @Test
    void staticInitializersSeeSettingsTheAppMadeAtStartup() throws Exception {
        // The app sets a property before using the library, whose static initializer reads it. Run
        // ahead of time, before main, that initializer would see no property.
        start("System.setProperty(\"app.mode\", \"custom\");", Map.of());
        String[] v1 = await("v1");
        assertEquals("custom", v1[2]);
        awaitStandby(", (\\d+) classes, not initialized: the app changed property app.mode\\)");

        editGreeter("static String extra = \"v2\";", "return extra;");
        String[] v2 = await("v2");
        // The released app may print before the supervisor has logged that it released it.
        awaitLog("app started \\(pid " + v2[0] + "\\) in the standby JVM");
        assertEquals("custom", v2[2], "the library was initialized before the app set its property");
    }

    @Test
    void aJvmThatPrintsAtStartupIsNeverKeptInStandby() throws Exception {
        // The JVM prints "Picked up JAVA_TOOL_OPTIONS" on every start; from a standby JVM that would
        // land in the middle of the running app's screen.
        start("", Map.of("JAVA_TOOL_OPTIONS", "-Dsomething=1"));
        String[] v1 = await("v1");
        awaitLog("standby JVM turned off for this session: the JVM prints at startup");

        editGreeter("static String extra = \"v2\";", "return extra;");
        String[] v2 = await("v2");
        assertNotEquals(v1[0], v2[0]);
        assertFalse(log().contains("in the standby JVM"), log());
    }

    @Test
    void aStandbyThatWouldLoadAnAppClassEarlyIsNotUsed() throws Exception {
        // The library's static initializer loads a class of the app (a plugin, say). Run ahead of
        // time, it would load the app class before the edit that a restart is meant to pick up.
        Files.createDirectories(project);
        buildLib("""
            package lib;
            public class Lib {
                public static final String MODE = load();
                static String load() {
                    try {
                        return (String) Class.forName("app.Plugin").getMethod("name").invoke(null);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                    }
                }
                public static String hello() { return "lib"; }
            }
            """);
        start("", Map.of(), "public class Plugin { public static String name() { return \"p1\"; } }");
        String[] v1 = await("v1");
        assertEquals("p1", v1[2]);
        awaitLog("standby refused: app class app/Plugin was loaded");

        Files.writeString(
                src.resolve("app/Plugin.java"),
                "package app;\npublic class Plugin {\n static String n = \"p2\";\n"
                        + " public static String name() { return n; }\n}\n");
        editGreeter("static String extra = \"v2\";", "return extra;");
        String[] v2 = await("v2");
        assertEquals("p2", v2[2], "the restart ran a plugin class loaded before the edit");
        assertFalse(log().contains("in the standby JVM"), log());
    }

    @Test
    void aDiscardedStandbyDeletesItsTemporaryFiles() throws Exception {
        // As JLine does: its native library is unpacked into a temporary file by a static initializer.
        buildLib("""
            package lib;
            public class Lib {
                public static final String MODE = unpack();
                static String unpack() {
                    try {
                        java.io.File file = new java.io.File("unpacked-" + ProcessHandle.current().pid());
                        file.createNewFile();
                        file.deleteOnExit();
                        return "unpacked";
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
                public static String hello() { return "lib"; }
            }
            """);
        start("", Map.of());
        await("v1");
        String standbyPid = awaitStandby(", (\\d+) classes\\)");
        assertTrue(Files.exists(project.resolve("unpacked-" + standbyPid)), "the standby didn't initialize Lib");

        Files.writeString(project.resolve("stop"), "");
        assertEquals(0, session.get(20, TimeUnit.SECONDS));
        session = null;
        assertTrue(awaitGone(Long.parseLong(standbyPid)), "standby JVM left running");
        try (Stream<Path> files = Files.list(project)) {
            assertEquals(
                    List.of(),
                    files.filter(f -> f.getFileName().toString().startsWith("unpacked-"))
                            .toList());
        }
    }

    // ------------------------------------------------------------------ helpers

    private void start(String setup, Map<String, String> env, String... extraAppClasses) throws Exception {
        src = project.resolve("src/main/java");
        classes = project.resolve("target/classes");
        if (libJar == null) {
            buildLib(LIB);
        }
        write("app.Greeter", greeter("", "return \"v1\";"));
        write("app.Main", MAIN.formatted(setup));
        for (String extra : extraAppClasses) {
            write("app." + extra.replaceAll("(?s).*class (\\w+).*", "$1"), "package app;\n" + extra);
        }
        compile(
                classes,
                List.of(libJar),
                Files.walk(src).filter(p -> p.toString().endsWith(".java")).toList());

        config = DevConfig.builder()
                .mainClass("app.Main")
                .classesDir(classes)
                .runtimeClasspath(List.of(classes, libJar, Path.of("target/classes")))
                .sourceDirs(List.of(src))
                .workingDir(project)
                .environment(env)
                .build();
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        session = CompletableFuture.supplyAsync(() -> {
            try {
                return new DevSession(config, new PrintStream(console, true)).run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private void buildLib(String source) throws IOException {
        Path libSrc = project.resolve("lib-src");
        Path libClasses = project.resolve("lib-classes");
        Path file = libSrc.resolve("lib/Lib.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        // The library may refer to app classes by name only, so it compiles on its own.
        compile(libClasses, List.of(), List.of(file));
        libJar = project.resolve("lib.jar");
        try (OutputStream out = Files.newOutputStream(libJar);
                JarOutputStream jar = new JarOutputStream(out);
                Stream<Path> files = Files.walk(libClasses)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(
                        new JarEntry(libClasses.relativize(f).toString().replace('\\', '/')));
                jar.write(Files.readAllBytes(f));
                jar.closeEntry();
            }
        }
    }

    private void write(String className, String source) throws IOException {
        Path file = src.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    private static void compile(Path out, List<Path> classpath, List<Path> files) throws IOException {
        Files.createDirectories(out);
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp"));
        List<String> cp = new ArrayList<>();
        for (Path p : classpath) {
            cp.add(p.toString());
        }
        cp.add(Path.of("target/classes").toAbsolutePath().toString());
        args.add(String.join(java.io.File.pathSeparator, cp));
        files.forEach(f -> args.add(f.toString()));
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        if (ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)) != 0) {
            throw new IllegalStateException("compilation failed: " + err);
        }
    }

    private void editGreeter(String member, String body) throws IOException {
        write("app.Greeter", greeter(member, body));
    }

    private static String greeter(String member, String body) {
        return "package app;\npublic class Greeter {\n " + member + "\n public static String message() { " + body
                + " }\n}\n";
    }

    /** Class names in the order the JVM {@code pid} initialized them. */
    private List<String> initialized(long pid) throws IOException {
        Path file = config.sessionDir().resolve(SessionLayout.classInitLog(pid));
        List<String> names = new ArrayList<>();
        for (String line : Files.readAllLines(file, java.nio.charset.StandardCharsets.ISO_8859_1)) {
            Matcher m = Pattern.compile(" Initializing '([^']+)'").matcher(line);
            if (m.find()) {
                names.add(m.group(1).replace('/', '.'));
            }
        }
        return names;
    }

    private String log() throws IOException {
        Path file = config.sessionDir().resolve(SessionLayout.LOG_FILE);
        return Files.exists(file) ? Files.readString(file) : "";
    }

    /** Waits until the session log matches {@code regex}; returns its first group, if any. */
    private String awaitLog(String regex) throws Exception {
        Pattern pattern = Pattern.compile(regex);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            Matcher m = pattern.matcher(log());
            if (m.find()) {
                return m.groupCount() > 0 ? m.group(1) : m.group();
            }
            Thread.sleep(50);
        }
        fail("the session log never matched " + regex + ":\n" + log());
        return null;
    }

    /**
     * Waits until the standby JVM restarts will use (not the probe) is ready, its ready line
     * matching {@code details}; returns its pid.
     */
    private String awaitStandby(String details) throws Exception {
        String pid = awaitLog("standby JVM started \\(pid (\\d+)\\)");
        awaitLog("standby ready \\(pid " + pid + details);
        return pid;
    }

    private String[] await(String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String[] last = null;
        while (System.nanoTime() < deadline) {
            last = read();
            if (last != null && last[1].equals(message)) {
                return last;
            }
            Thread.sleep(50);
        }
        fail("app never printed " + message + "; last: " + (last == null ? "-" : String.join(" ", last)) + "\n"
                + log());
        return null;
    }

    private String[] read() throws IOException {
        Path out = project.resolve("out.txt");
        if (!Files.exists(out)) {
            return null;
        }
        String[] parts = Files.readString(out).strip().split(" ");
        return parts.length == 4 ? parts : null;
    }

    private static boolean awaitGone(long pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(50);
            } else {
                return true;
            }
        }
        return false;
    }
}
