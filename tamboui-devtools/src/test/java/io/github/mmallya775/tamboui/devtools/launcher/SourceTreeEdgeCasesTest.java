package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Compiling on save in source trees that aren't plain directories of readable files. */
class SourceTreeEdgeCasesTest {

    @TempDir
    Path project;

    private Path src;
    private Path classes;
    private DevSession session;

    @BeforeEach
    void setUp() throws Exception {
        src = Files.createDirectories(project.resolve("src"));
        classes = project.resolve("classes");
        DevConfig config = DevConfig.builder()
                .mainClass("p.View")
                .classesDir(classes)
                .sourceDirs(List.of(src))
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));
    }

    @Test
    void constantChangeReachesUsersInALinkedSourceFolder() throws Exception {
        // The watcher follows linked folders, so files there are compiled on save; classes there
        // that inlined a changed constant must be recompiled too.
        Path shared = Files.createDirectories(project.resolve("shared/q"));
        Files.createSymbolicLink(src.resolve("q"), shared);
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        // A case label: the constant is inlined and no reference to Theme is left in View.class.
        write("q/View.java", """
            package q;
            public class View {
                public static String title(String s) {
                    switch (s) { case p.Theme.TITLE: return "match"; default: return "none"; }
                }
            }
            """);
        save("p/Theme.java", "q/View.java");
        assertEquals("match", call("q.View", "title", "old"));

        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
        save("p/Theme.java");

        assertTrue(status().startsWith("OK"), status());
        assertEquals("match", call("q.View", "title", "new"), "q.View still has the old inlined constant");
    }

    @Test
    void unreadableUnrelatedSourceDoesNotBreakCompiling() throws Exception {
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        write("p/View.java", "package p; public class View { public static String title() { return Theme.TITLE; } }");
        save("p/Theme.java", "p/View.java");
        // A file nobody uses that this user may not read (created by another user, say).
        Path scratch = write("x/Scratch.java", "package x; class Scratch { }");
        Files.setPosixFilePermissions(scratch, Set.of());
        try {
            write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
            save("p/Theme.java");

            assertTrue(status().startsWith("OK"), status());
            assertEquals("new", call("p.View", "title"));
        } finally {
            Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void sourceFolderLinkedInACycleDoesNotBreakCompiling() throws Exception {
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        write("p/View.java", "package p; public class View { public static String title() { return Theme.TITLE; } }");
        save("p/Theme.java", "p/View.java");
        Files.createSymbolicLink(src.resolve("p/loop"), src.resolve("p"));

        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
        save("p/Theme.java");

        assertTrue(status().startsWith("OK"), status());
        assertEquals("new", call("p.View", "title"));
    }

    private Path write(String rel, String content) throws Exception {
        Path file = src.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        // keep source timestamps ahead of the class files written in the same millisecond
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 2_000));
        return file;
    }

    private void save(String... rels) {
        session.onSourcesChanged(java.util.Arrays.stream(rels)
                .map(r -> new FileChange(src, Path.of(r), FileChange.Kind.MODIFIED))
                .toList());
    }

    private String status() throws Exception {
        return Files.readString(project.resolve("session").resolve(SessionLayout.STATUS_FILE));
    }

    private Object call(String className, String method) throws Exception {
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            return loader.loadClass(className).getMethod(method).invoke(null);
        }
    }

    private Object call(String className, String method, String arg) throws Exception {
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            return loader.loadClass(className).getMethod(method, String.class).invoke(null, arg);
        }
    }
}
