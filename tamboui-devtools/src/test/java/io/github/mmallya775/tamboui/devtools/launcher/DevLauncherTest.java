package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class DevLauncherTest {

    @Test
    void parsesOptionsAndAppArguments() {
        DevConfig c = DevLauncher.parse(new String[] {
            "--main",
            "com.acme.App",
            "--classes",
            "build/classes",
            "--release",
            "25",
            "--jvm-arg",
            "-Xmx256m",
            "--no-hotswap",
            "--no-restore-state",
            "--no-standby",
            "--",
            "--verbose",
            "file.txt"
        });
        assertEquals("com.acme.App", c.mainClass);
        assertEquals(List.of("--verbose", "file.txt"), c.appArgs);
        assertEquals(List.of("-Xmx256m"), c.jvmArgs);
        assertEquals("25", c.release);
        assertFalse(c.hotswap);
        assertFalse(c.restoreState);
        assertFalse(c.standby);
        assertEquals(Path.of("build/tamboui-dev").toAbsolutePath(), c.sessionDir());
        assertEquals(List.of(Path.of("build/classes").toAbsolutePath()), c.runtimeClasspath);
    }

    @Test
    void keepsAStandbyJvmByDefaultExceptOnWindows() {
        DevConfig c = DevLauncher.parse(new String[] {"--main", "a.B", "--classes", "x"});
        assertEquals(!DevConfig.isWindows(), c.standby);
    }

    @Test
    void requiresMainClass() {
        assertThrows(IllegalArgumentException.class, () -> DevLauncher.parse(new String[] {"--classes", "x"}));
    }

    @Test
    void parsesOtherModules() {
        DevConfig c = DevLauncher.parse(new String[] {
            "--main", "com.acme.App",
            "--classes", "app/classes",
            "--sources", "app/src",
            "--module", "classes=lib/classes,sources=lib/src" + java.io.File.pathSeparator + "lib/gen,resources=lib/res"
        });
        assertEquals(2, c.modules.size());
        DevConfig.Module lib = c.modules.get(1);
        assertEquals(Path.of("lib/classes").toAbsolutePath(), lib.classesDir());
        assertEquals(
                List.of(Path.of("lib/src").toAbsolutePath(), Path.of("lib/gen").toAbsolutePath()), lib.sourceDirs());
        assertEquals(List.of(Path.of("lib/res").toAbsolutePath()), lib.resourceDirs());
        assertThrows(
                IllegalArgumentException.class,
                () -> DevLauncher.parse(
                        new String[] {"--main", "a.B", "--classes", "x", "--module", "classes=lib/classes"}));
    }

    @Test
    void parsesEveryOption() {
        String sep = java.io.File.pathSeparator;
        DevConfig c = DevLauncher.parse(new String[] {
            "--main",
            "a.App",
            "--classes",
            "out",
            "-cp",
            "out" + sep + "lib/a.jar" + sep,
            "--compile-classpath",
            "out" + sep + "lib/api.jar",
            "--sources",
            "s1" + sep + "s2",
            "--resources",
            "r",
            "--encoding",
            "ISO-8859-1",
            "--jvm-arg",
            "-Xmx1g",
            "--jvm-arg",
            "-Dx=1",
            "--compiler-arg",
            "-parameters",
            "--session",
            "sess",
            "--workdir",
            "wd",
            "--java",
            "/opt/jdk/bin/java",
            "--no-overlay",
            "--no-resource-restart",
            "--no-fast-startup"
        });
        assertEquals(List.of(abs("out"), abs("lib/a.jar")), c.runtimeClasspath, "empty entries are dropped");
        assertEquals(List.of(abs("out"), abs("lib/api.jar")), c.compileClasspath);
        assertEquals(List.of(abs("s1"), abs("s2")), c.sourceDirs);
        assertEquals(List.of(abs("r")), c.resourceDirs);
        assertEquals("ISO-8859-1", c.encoding);
        assertEquals(List.of("-Xmx1g", "-Dx=1"), c.jvmArgs, "--jvm-arg repeats");
        assertEquals(List.of("-parameters"), c.compilerArgs);
        assertEquals(abs("sess"), c.sessionDir());
        assertEquals(abs("wd"), c.workingDir);
        assertEquals(Path.of("/opt/jdk/bin/java"), c.javaExecutable);
        assertFalse(c.overlay);
        assertFalse(c.restartOnResourceChange);
        assertFalse(c.fastStartup);
        assertTrue(c.hotswap);
        assertTrue(c.restoreState);
    }

    @Test
    void aJavaGivenAsAPathIsMadeAbsoluteAndABareNameIsLeftForThePath() {
        String[] base = {"--main", "a.B", "--classes", "x", "--workdir", "elsewhere", "--java"};
        assertEquals(abs("jdk/bin/java"), DevLauncher.parse(concat(base, "jdk/bin/java")).javaExecutable);
        assertEquals(Path.of("java"), DevLauncher.parse(concat(base, "java")).javaExecutable);
    }

    private static String[] concat(String[] a, String b) {
        String[] r = java.util.Arrays.copyOf(a, a.length + 1);
        r[a.length] = b;
        return r;
    }

    @Test
    void rejectsBadCommandLines() {
        for (String[] args : List.of(
                new String[] {"--main", "a.B"},
                new String[] {"--main", "a.B", "--classes"},
                new String[] {"--main", "a.B", "--classes", "x", "--bogus"},
                new String[] {"--main", "a.B", "--classes", "x", "--module", "classes=l,sources=s,colour=red"},
                new String[] {"--main", "a.B", "--classes", "x", "--module", "sources=s"},
                new String[] {"--main", "a.B", "--classes", "x", "--module", "classes"})) {
            IllegalArgumentException e =
                    assertThrows(IllegalArgumentException.class, () -> DevLauncher.parse(args), String.join(" ", args));
            assertFalse(e.getMessage().isBlank());
        }
    }

    @Test
    void usageListsEveryOption() {
        for (String option : List.of(
                "--classpath",
                "--compile-classpath",
                "--sources",
                "--resources",
                "--module",
                "--release",
                "--encoding",
                "--jvm-arg",
                "--compiler-arg",
                "--session",
                "--workdir",
                "--java",
                "--no-hotswap",
                "--no-overlay",
                "--no-restore-state",
                "--no-resource-restart",
                "--no-fast-startup")) {
            assertTrue(DevLauncher.usage().contains(option), option);
        }
    }

    private static Path abs(String path) {
        return Path.of(path).toAbsolutePath();
    }
}
