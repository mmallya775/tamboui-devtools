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
        assertEquals(Path.of("build/tamboui-dev").toAbsolutePath(), c.sessionDir());
        assertEquals(List.of(Path.of("build/classes").toAbsolutePath()), c.runtimeClasspath);
    }

    @Test
    void requiresMainClass() {
        assertThrows(IllegalArgumentException.class, () -> DevLauncher.parse(new String[] {"--classes", "x"}));
    }
}
