package io.github.mmallya775.tamboui.devtools.watch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a rescan reports when the tree is unreadable, linked oddly, or gone. */
class DirectorySnapshotTest {

    @TempDir
    Path dir;

    @Test
    void aFileThatCantBeReadIsNotReportedAsRemoved() throws Exception {
        Path file = dir.resolve("A.java");
        Files.writeString(file, "class A {}");
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));
        // rewritten by another user's process and readable again a moment later
        Files.writeString(file, "class A { int x; }");
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Files.setPosixFilePermissions(file, Set.of());
        DirectorySnapshot during;
        try {
            during = before.rescan(List.of(dir));
            assertEquals(Set.of(), describe(before.changesTo(during)));
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        assertEquals(Set.of("MODIFIED A.java"), describe(during.changesTo(during.rescan(List.of(dir)))));
    }

    @Test
    void aDeletedRootReportsItsFilesRemovedAndARecreatedOneAdded() throws Exception {
        Path root = Files.createDirectories(dir.resolve("src"));
        Files.createDirectories(root.resolve("p"));
        Files.writeString(root.resolve("p/A.java"), "class A {}");
        DirectorySnapshot before = DirectorySnapshot.take(List.of(root));

        Files.delete(root.resolve("p/A.java"));
        Files.delete(root.resolve("p"));
        Files.delete(root);
        DirectorySnapshot gone = before.rescan(List.of(root));
        assertEquals(Set.of("REMOVED p/A.java"), describe(before.changesTo(gone)));

        Files.createDirectories(root.resolve("p"));
        Files.writeString(root.resolve("p/A.java"), "class A {}");
        assertEquals(Set.of("ADDED p/A.java"), describe(gone.changesTo(gone.rescan(List.of(root)))));
    }

    @Test
    void aRootReplacedByAFileHasNoFiles() throws Exception {
        Path root = Files.createDirectories(dir.resolve("src"));
        Files.writeString(root.resolve("A.java"), "class A {}");
        DirectorySnapshot before = DirectorySnapshot.take(List.of(root));
        Files.delete(root.resolve("A.java"));
        Files.delete(root);
        Files.writeString(root, "not a directory");

        assertEquals(Set.of("REMOVED A.java"), describe(before.changesTo(before.rescan(List.of(root)))));
    }

    @Test
    void aLinkCycleAndADanglingLinkAreIgnored() throws Exception {
        Files.createDirectories(dir.resolve("p"));
        Files.writeString(dir.resolve("p/A.java"), "class A {}");
        Files.createSymbolicLink(dir.resolve("p/loop"), dir.resolve("p"));
        // emacs lock files are links to nowhere
        Files.createSymbolicLink(dir.resolve("p/.#A.java"), Path.of("user@host.123:456"));
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));

        Files.writeString(dir.resolve("p/B.java"), "class B {}");
        assertEquals(Set.of("ADDED p/B.java"), describe(before.changesTo(before.rescan(List.of(dir)))));
    }

    @Test
    void aFileReachedThroughALinkedFolderIsReportedUnderTheLink() throws Exception {
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Path root = Files.createDirectories(dir.resolve("src"));
        Files.createSymbolicLink(root.resolve("shared"), outside);
        DirectorySnapshot before = DirectorySnapshot.take(List.of(root));

        Files.writeString(outside.resolve("S.java"), "class S {}");
        assertEquals(Set.of("ADDED shared/S.java"), describe(before.changesTo(before.rescan(List.of(root)))));
    }

    @Test
    void aVeryDeepPathIsScanned() throws Exception {
        // As deep as every OS allows: macOS limits a path to 1024 bytes (Linux: 4096).
        Path deep = dir;
        for (int i = 0; deep.toString().length() < 900; i++) {
            deep = deep.resolve("directory-with-a-rather-long-name-" + i);
        }
        Files.createDirectories(deep);
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));
        Files.writeString(deep.resolve("A.java"), "class A {}");

        List<FileChange> changes = before.changesTo(before.rescan(List.of(dir)));
        assertEquals(1, changes.size());
        assertEquals(deep.resolve("A.java"), changes.getFirst().path());
    }

    private static Set<String> describe(List<FileChange> changes) {
        return changes.stream().map(c -> c.kind() + " " + c.unixPath()).collect(Collectors.toSet());
    }
}
