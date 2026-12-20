package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The CLI reports a session that can't start as a one-line error, not as a stack trace. */
class DevLauncherProcessIT {

    @TempDir
    Path project;

    @Test
    void aMissingJavaExecutableIsReportedPlainly() throws Exception {
        Result r = run("--java", project.resolve("no-jdk/bin/java").toString());
        assertEquals(1, r.exit, r.output);
        assertTrue(r.output.contains("error: ") && r.output.contains("no-jdk"), r.output);
        assertFalse(r.output.contains("\tat "), "stack trace printed:\n" + r.output);
    }

    @Test
    void aSessionAlreadyRunningIsReportedPlainly() throws Exception {
        try (SessionLock held = SessionLock.acquire(project.resolve("target/tamboui-dev"))) {
            Result r = run();
            assertEquals(1, r.exit, r.output);
            assertTrue(r.output.contains("error: Another TamboUI dev session is already running"), r.output);
            assertFalse(r.output.contains("\tat "), "stack trace printed:\n" + r.output);
        }
    }

    @Test
    void aRelativeJavaIsFoundFromTheCurrentDirectoryLikeTheOtherPaths() throws Exception {
        // a JDK unpacked in the project, and the app run in another directory
        Path jdkBin = Files.createDirectories(project.resolve("jdk/bin"));
        Files.createSymbolicLink(jdkBin.resolve("java"), Path.of(System.getProperty("java.home"), "bin", "java"));
        Files.createDirectories(project.resolve("wd"));

        Result r = run("--java", "jdk/bin/java", "--workdir", "wd");

        assertEquals(0, r.exit, r.output);
        assertTrue(r.output.contains("app exited, dev session finished"), r.output);
    }

    @Test
    void aBadOptionPrintsTheUsage() throws Exception {
        Result r = run("--no-such-option");
        assertEquals(2, r.exit, r.output);
        assertTrue(r.output.contains("error: unknown option --no-such-option"), r.output);
        assertTrue(r.output.contains("usage: DevLauncher"), r.output);
    }

    private record Result(int exit, String output) {}

    private Result run(String... extra) throws Exception {
        Path src = project.resolve("src/main/java");
        Path classes = project.resolve("target/classes");
        Javac.compile(
                src, classes, "app.Main", "package app; public class Main { public static void main(String[] a) { } }");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                Path.of("target/classes").toAbsolutePath().toString(),
                DevLauncher.class.getName(),
                "--main",
                "app.Main",
                "--classes",
                classes.toString(),
                "--sources",
                src.toString()));
        command.addAll(List.of(extra));
        Path out = project.resolve("launcher.out");
        Process p = new ProcessBuilder(command)
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(out.toFile())
                .start();
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("launcher did not exit: " + Files.readString(out));
        }
        return new Result(p.exitValue(), Files.readString(out));
    }
}
