package cloud.mallya.tamboui.devtools.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
