package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WatchedClassesDirsTest {

    @Test
    void agentWatchesEveryDirectoryOnTheClasspath(@TempDir Path root) throws Exception {
        Path app = Files.createDirectories(root.resolve("app/target/classes"));
        Path lib = Files.createDirectories(root.resolve("lib/target/classes"));
        Path jar = Files.createFile(root.resolve("dep.jar"));
        DevConfig config = DevConfig.builder()
                .mainClass("x.Main")
                .classesDir(app)
                .runtimeClasspath(List.of(app, lib, jar, root.resolve("missing")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(OutputStream.nullOutputStream()));
        assertEquals(List.of(app.toString(), lib.toString()), session.watchedClassesDirs());
    }

    @Test
    void directoryHoldingTheSessionDirectoryIsNotWatched(@TempDir Path root) throws Exception {
        // "-cp target/classes:." : the agent would see its own dev.log, port file and the
        // supervisor's files change, take them for resources and restart the app in a loop.
        Path app = Files.createDirectories(root.resolve("target/classes"));
        DevConfig config = DevConfig.builder()
                .mainClass("x.Main")
                .classesDir(app)
                .runtimeClasspath(List.of(app, root, root.resolve("target")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(OutputStream.nullOutputStream()));
        assertEquals(List.of(app.toString()), session.watchedClassesDirs());
    }
}
