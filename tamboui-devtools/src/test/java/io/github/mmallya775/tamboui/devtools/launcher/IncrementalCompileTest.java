package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the supervisor writes to the classes directory when sources are saved one at a time,
 * the way an editor does.
 */
class IncrementalCompileTest {

    @TempDir
    Path project;

    private Path src;
    private Path classes;
    private DevSession session;

    @BeforeEach
    void setUp() throws Exception {
        src = project.resolve("src");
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
    void changedConstantReachesClassesThatInlinedIt() throws Exception {
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        write("p/View.java", "package p; public class View { public static String title() { return Theme.TITLE; } }");
        save("p/Theme.java", "p/View.java");
        assertEquals("old", call("p.View", "title"));

        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
        save("p/Theme.java");

        assertEquals("new", call("p.View", "title"), "View still has the old inlined constant");
    }

    @Test
    void brokenCallersOfAChangedMethodAreReported() throws Exception {
        write("p/State.java", "package p; public class State { public static int count() { return 1; } }");
        write("p/View.java", "package p; public class View { public static int show() { return State.count(); } }");
        save("p/State.java", "p/View.java");

        // rename count() -> total() and forget the caller
        write("p/State.java", "package p; public class State { public static int total() { return 1; } }");
        save("p/State.java");

        assertTrue(status().startsWith("ERROR"), "caller left broken but status says: " + status());
        assertTrue(status().contains("View.java"), status());
    }

    @Test
    void aFileThatFailedStaysFailedUntilFixed() throws Exception {
        write("p/A.java", "package p; public class A { }");
        write("p/B.java", "package p; public class B { static int v() { return 1; } }");
        save("p/A.java", "p/B.java");

        write("p/A.java", "package p; public class A { int x = missing; }");
        save("p/A.java");
        assertTrue(status().startsWith("ERROR"));

        // an unrelated, valid save must not hide A's error
        write("p/B.java", "package p; public class B { static int v() { return 2; } }");
        save("p/B.java");
        assertTrue(status().startsWith("ERROR"), "A.java is still broken but status says: " + status());

        // fixing A compiles it even though only A is saved
        write("p/A.java", "package p; public class A { int x = 3; }");
        save("p/A.java");
        assertTrue(status().startsWith("OK"), status());
    }

    @Test
    void bodyOnlyEditsCompileJustTheSavedFile() throws Exception {
        write("p/State.java", "package p; public class State { public static int count() { return 1; } }");
        write("p/View.java", "package p; public class View { public static int show() { return State.count(); } }");
        save("p/State.java", "p/View.java");

        write("p/State.java", "package p; public class State { public static int count() { return 2; } }");
        save("p/State.java");

        String log = Files.readString(project.resolve("session").resolve(SessionLayout.LOG_FILE));
        assertTrue(log.strip().lines().reduce((a, b) -> b).orElse("").contains("compiled [State.java]"), log);
        assertEquals(2, call("p.View", "show"));
    }

    @Test
    void deletingAClassReportsItsUsers() throws Exception {
        write("p/Helper.java", "package p; public class Helper { public static int one() { return 1; } }");
        write("p/View.java", "package p; public class View { public static int show() { return Helper.one(); } }");
        save("p/Helper.java", "p/View.java");

        Files.delete(src.resolve("p/Helper.java"));
        session.onSourcesChanged(List.of(new FileChange(src, Path.of("p/Helper.java"), FileChange.Kind.REMOVED)));

        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());
    }

    @Test
    void removedNestedClassIsDeletedAndItsUsersReported() throws Exception {
        write("p/Model.java", "package p; public class Model { public static class Item { } }");
        write(
                "p/View.java",
                "package p; public class View { public static Object show() { return new Model.Item(); } }");
        save("p/Model.java", "p/View.java");
        assertTrue(Files.exists(classes.resolve("p/Model$Item.class")));

        write("p/Model.java", "package p; public class Model { }");
        save("p/Model.java");
        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());

        write("p/View.java", "package p; public class View { public static Object show() { return null; } }");
        save("p/View.java");
        assertTrue(status().startsWith("OK"), status());
        assertFalse(Files.exists(classes.resolve("p/Model$Item.class")), "stale nested class left behind");
    }

    @Test
    void classRemovedFromAFileIsDeletedFromTheClassesDirectory() throws Exception {
        write("p/Model.java", "package p; public class Model { } class Extra { }");
        save("p/Model.java");
        assertTrue(Files.exists(classes.resolve("p/Extra.class")));

        write("p/Model.java", "package p; public class Model { }");
        save("p/Model.java");
        assertTrue(status().startsWith("OK"), status());
        assertFalse(Files.exists(classes.resolve("p/Extra.class")), "stale class left behind");
    }

    @Test
    void deletingAFileRemovesEveryClassItDeclared() throws Exception {
        write("p/Model.java", "package p; public class Model { } class Extra { static int one() { return 1; } }");
        write("p/View.java", "package p; public class View { public static int show() { return Extra.one(); } }");
        save("p/Model.java", "p/View.java");

        Files.delete(src.resolve("p/Model.java"));
        session.onSourcesChanged(List.of(new FileChange(src, Path.of("p/Model.java"), FileChange.Kind.REMOVED)));

        assertFalse(Files.exists(classes.resolve("p/Extra.class")), "class of the deleted file left behind");
        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());
    }

    @Test
    void renamingPackagesLeavesNoEmptyDirectories() throws Exception {
        write("p/Keep.java", "package p; public class Keep { }");
        write("p/q0/x/A.java", "package p.q0.x; public class A { static class N { } }");
        save("p/Keep.java", "p/q0/x/A.java");
        Path empty = Files.createDirectories(classes.resolve("not/ours"));

        for (int i = 1; i <= 3; i++) {
            Path old = Path.of("p/q" + (i - 1) + "/x/A.java");
            Files.delete(src.resolve(old));
            write("p/q" + i + "/x/A.java", "package p.q" + i + ".x; public class A { static class N { } }");
            session.onSourcesChanged(List.of(
                    new FileChange(src, old, FileChange.Kind.REMOVED),
                    new FileChange(src, Path.of("p/q" + i + "/x/A.java"), FileChange.Kind.ADDED)));
            assertTrue(status().startsWith("OK"), status());
        }

        // each would cost a directory watch in the app's JVM, for as long as target/ lives
        try (Stream<Path> files = Files.list(classes.resolve("p"))) {
            assertEquals(
                    Set.of("Keep.class", "q3"),
                    files.map(f -> f.getFileName().toString()).collect(Collectors.toSet()));
        }
        assertTrue(Files.exists(classes.resolve("p/q3/x/A$N.class")));
        assertTrue(Files.exists(empty), "a directory no class was deleted from");
    }

    @Test
    void classRemovedTogetherWithAStillUsingSaveIsReported() throws Exception {
        write("p/Model.java", "package p; public class Model { } class Extra { static int one() { return 1; } }");
        write("p/View.java", "package p; public class View { public static int show() { return Extra.one(); } }");
        save("p/Model.java", "p/View.java");

        // both saved in one batch: View must not compile against the old Extra.class
        write("p/Model.java", "package p; public class Model { }");
        write("p/View.java", "package p; public class View { public static int show() { return Extra.one() + 1; } }");
        save("p/Model.java", "p/View.java");

        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());
        assertTrue(Files.exists(classes.resolve("p/Extra.class")), "old Model still needs it until the batch compiles");
    }

    @Test
    void narrowedNestedClassAccessReachesItsUsers() throws Exception {
        write("p/Model.java", "package p; public class Model { public static class Item { } }");
        write(
                "p/View.java",
                "package p; public class View { public static Object show() { return new Model.Item(); } }");
        save("p/Model.java", "p/View.java");

        write("p/Model.java", "package p; public class Model { private static class Item { } }");
        save("p/Model.java");
        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());
    }

    @Test
    void unreadableClassFileInTheClassesDirectoryDoesNotBreakCompiling() throws Exception {
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        write("p/View.java", "package p; public class View { public static String title() { return Theme.TITLE; } }");
        save("p/Theme.java", "p/View.java");
        // Half written by an IDE build, or not a class file at all.
        Files.write(classes.resolve("p/Broken.class"), new byte[0]);

        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
        save("p/Theme.java");

        assertTrue(status().startsWith("OK"), status());
        assertEquals("new", call("p.View", "title"));
    }

    @Test
    void savedFileIsCompiledLaterWhenTheBuildFailedBeforeJavacRan() throws Exception {
        write("p/A.java", "package p; public class A { public static int v() { return 1; } }");
        write("p/B.java", "package p; public class B { }");
        save("p/A.java", "p/B.java");

        // The staging directory can't be cleaned: the build fails before javac runs.
        Path locked = Files.createDirectories(project.resolve("session/staging/locked"));
        Files.writeString(locked.resolve("f"), "x");
        Files.setPosixFilePermissions(locked, java.util.Set.of());
        try {
            write("p/A.java", "package p; public class A { public static int v() { return 2; } }");
            save("p/A.java");
            assertTrue(status().startsWith("ERROR"), status());
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }

        // The next save, of another file, must bring A's change along: A was saved only once.
        write("p/B.java", "package p; public class B { int b; }");
        save("p/B.java");
        assertTrue(status().startsWith("OK"), status());
        assertEquals(2, call("p.A", "v"), "the change to A was lost");
    }

    @Test
    void unreadablePublishedVersionOfASavedClassCountsAsChanged() throws Exception {
        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"old\"; }");
        write("p/View.java", "package p; public class View { public static String title() { return Theme.TITLE; } }");
        save("p/Theme.java", "p/View.java");
        Files.write(classes.resolve("p/Theme.class"), new byte[] {(byte) 0xCA, (byte) 0xFE});

        write("p/Theme.java", "package p; public class Theme { public static final String TITLE = \"new\"; }");
        save("p/Theme.java");

        assertTrue(status().startsWith("OK"), status());
        assertEquals("new", call("p.View", "title"), "View was not recompiled");
    }

    private void write(String rel, String content) throws Exception {
        Path file = src.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        // keep source timestamps ahead of the class files written in the same millisecond
        Files.setLastModifiedTime(
                file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2_000));
    }

    private void save(String... rels) {
        List<FileChange> changes = java.util.Arrays.stream(rels)
                .map(r -> new FileChange(src, Path.of(r), FileChange.Kind.MODIFIED))
                .toList();
        session.onSourcesChanged(changes);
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
}
