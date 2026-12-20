package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Projects whose sources are not UTF-8 (the build's {@code project.build.sourceEncoding}). */
class SourceEncodingTest {

    @TempDir
    Path project;

    @Test
    void latin1SourcesWithAccentsCompileAndTheirDependentsAreFound() throws Exception {
        Charset latin1 = StandardCharsets.ISO_8859_1;
        Path src = project.resolve("src");
        Path classes = project.resolve("classes");
        DevSession session = new DevSession(
                DevConfig.builder()
                        .mainClass("p.View")
                        .classesDir(classes)
                        .sourceDirs(List.of(src))
                        .encoding("ISO-8859-1")
                        .sessionDir(Files.createDirectories(project.resolve("session")))
                        .build(),
                new PrintStream(new ByteArrayOutputStream()));

        write(
                src,
                "p/Theme.java",
                "package p; public class Theme { public static final String TITLE = \"old\"; }",
                latin1);
        // "é" is one byte (0xE9) in ISO-8859-1, which is not valid UTF-8.
        write(
                src,
                "p/View.java",
                "package p; /** Café */ public class View {"
                        + " public static String title() { return Theme.TITLE + \"é\"; } }",
                latin1);
        save(session, src, "p/Theme.java", "p/View.java");
        assertEquals("oldé", call(classes, "p.View", "title"), status());

        write(
                src,
                "p/Theme.java",
                "package p; public class Theme { public static final String TITLE = \"new\"; }",
                latin1);
        save(session, src, "p/Theme.java");
        assertEquals("newé", call(classes, "p.View", "title"), status());
    }

    private String status() throws Exception {
        return Files.readString(project.resolve("session").resolve(SessionLayout.STATUS_FILE));
    }

    private static void write(Path src, String rel, String content, Charset charset) throws Exception {
        Path file = src.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, charset);
        Files.setLastModifiedTime(
                file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2_000));
    }

    private static void save(DevSession session, Path src, String... rels) {
        session.onSourcesChanged(java.util.Arrays.stream(rels)
                .map(r -> new FileChange(src, Path.of(r), FileChange.Kind.MODIFIED))
                .toList());
    }

    private static Object call(Path classes, String className, String method) throws Exception {
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            return loader.loadClass(className).getMethod(method).invoke(null);
        }
    }
}
