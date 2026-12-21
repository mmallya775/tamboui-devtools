package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Saved resources are copied into the classes directory of their module, as they are. */
class ResourceSyncTest {

    @TempDir
    Path project;

    private Path res;
    private Path classes;
    private Path libRes;
    private Path libClasses;
    private DevSession session;

    @BeforeEach
    void setUp() throws Exception {
        res = Files.createDirectories(project.resolve("app/res"));
        classes = Files.createDirectories(project.resolve("app/classes"));
        libRes = Files.createDirectories(project.resolve("lib/res"));
        libClasses = Files.createDirectories(project.resolve("lib/classes"));
        DevConfig config = DevConfig.builder()
                .mainClass("p.App")
                .classesDir(classes)
                .sourceDirs(List.of(project.resolve("app/src")))
                .resourceDirs(List.of(res))
                .module(List.of(project.resolve("lib/src")), List.of(libRes), libClasses)
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));
    }

    @Test
    void addedChangedAndRemovedResourcesReachTheClassesDirectory() throws Exception {
        Files.createDirectories(res.resolve("styles/dark"));
        Files.writeString(res.resolve("styles/dark/app.tcss"), "one");
        change(res, "styles/dark/app.tcss", FileChange.Kind.ADDED);
        assertEquals("one", Files.readString(classes.resolve("styles/dark/app.tcss")));

        Files.writeString(res.resolve("styles/dark/app.tcss"), "two");
        change(res, "styles/dark/app.tcss", FileChange.Kind.MODIFIED);
        assertEquals("two", Files.readString(classes.resolve("styles/dark/app.tcss")));

        Files.delete(res.resolve("styles/dark/app.tcss"));
        change(res, "styles/dark/app.tcss", FileChange.Kind.REMOVED);
        assertFalse(Files.exists(classes.resolve("styles")), "empty directories left behind");
    }

    @Test
    void aModulesResourceGoesToThatModulesClasses() throws Exception {
        Files.writeString(libRes.resolve("lib.properties"), "a=1");
        change(libRes, "lib.properties", FileChange.Kind.ADDED);
        assertEquals("a=1", Files.readString(libClasses.resolve("lib.properties")));
        assertFalse(Files.exists(classes.resolve("lib.properties")));
    }

    @Test
    void aResourceGoneBeforeItIsCopiedIsLogged() throws Exception {
        change(res, "vanished.txt", FileChange.Kind.MODIFIED);
        assertFalse(Files.exists(classes.resolve("vanished.txt")));
        assertTrue(log().contains("could not sync resource vanished.txt"), log());
    }

    @Test
    void aReadOnlyClassesDirectoryIsLoggedAndTheNextResourceStillCopies() throws Exception {
        Files.createDirectories(classes.resolve("locked"));
        Files.writeString(res.resolve("a.txt"), "a");
        Files.createDirectories(res.resolve("locked"));
        Files.writeString(res.resolve("locked/b.txt"), "b");
        Files.setPosixFilePermissions(classes.resolve("locked"), PosixFilePermissions.fromString("r-x------"));
        try {
            change(res, "locked/b.txt", FileChange.Kind.ADDED);
            change(res, "a.txt", FileChange.Kind.ADDED);
        } finally {
            Files.setPosixFilePermissions(classes.resolve("locked"), PosixFilePermissions.fromString("rwx------"));
        }
        assertTrue(log().contains("could not sync resource locked/b.txt"), log());
        assertEquals("a", Files.readString(classes.resolve("a.txt")));
    }

    @Test
    void aRemovedResourceThatWasNeverCopiedIsFine() throws Exception {
        change(res, "never.txt", FileChange.Kind.REMOVED);
        assertTrue(log().contains("resource removed: never.txt"), log());
    }

    private void change(Path root, String rel, FileChange.Kind kind) {
        session.onSourcesChanged(List.of(new FileChange(root, Path.of(rel), kind)));
    }

    private String log() throws Exception {
        return Files.readString(project.resolve("session").resolve(SessionLayout.LOG_FILE));
    }
}
