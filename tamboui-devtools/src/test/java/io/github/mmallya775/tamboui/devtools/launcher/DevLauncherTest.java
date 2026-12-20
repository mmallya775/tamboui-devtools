package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
