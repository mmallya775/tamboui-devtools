package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Files editors write next to the file being edited must not reach the classes directory. */
class EditorTempFilesTest {

    @TempDir
    Path project;

    @Test
    void editorTempFilesInResourcesAreNotCopied() throws Exception {
        Path res = Files.createDirectories(project.resolve("res"));
        Path classes = Files.createDirectories(project.resolve("classes"));
        DevConfig config = DevConfig.builder()
                .mainClass("p.App")
                .classesDir(classes)
                .resourceDirs(List.of(res))
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));

        List<String> names = List.of(
                "app.tcss",
                ".app.tcss.swp",
                "app.tcss~",
                ".#app.tcss",
                "4913",
                "app.tcss___jb_tmp___",
                "app.tcss___jb_old___",
                ".DS_Store");
        for (String name : names) {
            Files.writeString(res.resolve(name), "x");
        }
        session.onSourcesChanged(names.stream()
                .map(n -> new FileChange(res, Path.of(n), FileChange.Kind.ADDED))
                .toList());

        try (Stream<Path> files = Files.list(classes)) {
            assertEquals(
                    List.of("app.tcss"),
                    files.map(p -> p.getFileName().toString()).toList());
        }
    }
}
