package io.github.mmallya775.tamboui.devtools.watch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class DirectoryWatcherTest {

    @TempDir
    Path dir;

    @Test
    void snapshotDiffIgnoresIdenticalRewrites() throws Exception {
        Files.writeString(dir.resolve("a.txt"), "one");
        Files.writeString(dir.resolve("b.txt"), "two");
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));

        Thread.sleep(20);
        Files.writeString(dir.resolve("a.txt"), "one"); // same content, new mtime
        Files.writeString(dir.resolve("b.txt"), "changed");
        Files.createDirectories(dir.resolve("pkg"));
        Files.writeString(dir.resolve("pkg/c.txt"), "new");

        List<FileChange> changes = before.changesTo(before.rescan(List.of(dir)));
        Set<String> described =
                changes.stream().map(c -> c.kind() + " " + c.unixPath()).collect(Collectors.toSet());
        assertEquals(Set.of("MODIFIED b.txt", "ADDED pkg/c.txt"), described);
    }

    @Test
    void snapshotReportsRemovals() throws Exception {
        Files.writeString(dir.resolve("a.txt"), "one");
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));
        Files.delete(dir.resolve("a.txt"));
        List<FileChange> changes = before.changesTo(before.rescan(List.of(dir)));
        assertEquals(1, changes.size());
        assertEquals(FileChange.Kind.REMOVED, changes.getFirst().kind());
    }

    @Test
    void watcherReportsChangesInNewSubdirectories() throws Exception {
        LinkedBlockingQueue<List<FileChange>> batches = new LinkedBlockingQueue<>();
        try (DirectoryWatcher watcher =
                new DirectoryWatcher("test-watch", List.of(dir), Duration.ofMillis(50), batches::add).start()) {
            Files.createDirectories(dir.resolve("x/y"));
            Files.writeString(dir.resolve("x/y/Z.java"), "class Z {}");

            List<FileChange> batch = batches.poll(5, TimeUnit.SECONDS);
            assertNotNull(batch, "no change reported");
            assertTrue(
                    batch.stream()
                            .anyMatch(c -> c.unixPath().equals("x/y/Z.java") && c.kind() == FileChange.Kind.ADDED),
                    batch.toString());

            Files.writeString(dir.resolve("x/y/Z.java"), "class Z { int a; }");
            batch = batches.poll(5, TimeUnit.SECONDS);
            assertNotNull(batch, "modification not reported");
            assertEquals(FileChange.Kind.MODIFIED, batch.getFirst().kind());
        }
    }

    @Test
    void recreatedDirectoryIsWatchedAgain() throws Exception {
        Files.createDirectories(dir.resolve("pkg"));
        LinkedBlockingQueue<List<FileChange>> batches = new LinkedBlockingQueue<>();
        try (DirectoryWatcher watcher =
                new DirectoryWatcher("test-watch", List.of(dir), Duration.ofMillis(50), batches::add).start()) {
            Files.delete(dir.resolve("pkg"));
            Thread.sleep(300);
            Files.createDirectories(dir.resolve("pkg"));
            Thread.sleep(300);
            batches.clear();

            long start = System.nanoTime();
            Files.writeString(dir.resolve("pkg/A.java"), "class A {}");
            List<FileChange> batch = batches.poll(5, TimeUnit.SECONDS);
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertNotNull(batch, "no change reported");
            // inotify reports it within the debounce; only the 2 s fallback scan would be slower
            assertTrue(millis < 1_000, "took " + millis + " ms: the new directory is not watched");
        }
    }

    @Test
    void directoryCreatedInPlaceOfARenamedOneIsWatched() throws Exception {
        Files.createDirectories(dir.resolve("pkg"));
        LinkedBlockingQueue<List<FileChange>> batches = new LinkedBlockingQueue<>();
        try (DirectoryWatcher watcher =
                new DirectoryWatcher("test-watch", List.of(dir), Duration.ofMillis(50), batches::add).start()) {
            Files.move(dir.resolve("pkg"), dir.resolve("renamed"));
            Thread.sleep(300);
            Files.createDirectories(dir.resolve("pkg"));
            Thread.sleep(300);

            for (String name : List.of("pkg/A.java", "renamed/B.java")) {
                batches.clear();
                long start = System.nanoTime();
                Files.writeString(dir.resolve(name), "x");
                List<FileChange> batch = batches.poll(5, TimeUnit.SECONDS);
                long millis = (System.nanoTime() - start) / 1_000_000;
                assertNotNull(batch, "no change reported for " + name);
                assertTrue(millis < 1_000, "took " + millis + " ms: " + name + " is not watched");
            }
        }
    }

    @Test
    void renamedAndMovedAwayDirectoriesAreForgotten(@TempDir Path elsewhere) throws Exception {
        // The OS keeps watching a directory after a rename or move, so its key stays valid.
        Files.createDirectories(dir.resolve("p0"));
        try (DirectoryWatcher watcher =
                new DirectoryWatcher("test-watch", List.of(dir), Duration.ofMillis(50), changes -> {})) {
            List<WatchKey> movedAway = new ArrayList<>();
            for (int i = 1; i <= 20; i++) {
                Files.move(dir.resolve("p" + (i - 1)), dir.resolve("p" + i));
                Path moved = Files.createDirectories(dir.resolve("moved" + i));
                watcher.registerAll();
                movedAway.add(watcher.registered.get(moved).key());
                Files.move(moved, elsewhere.resolve("moved" + i));
                watcher.registerAll();
            }
            // moved away and replaced by another directory between two scans
            movedAway.add(watcher.registered.get(dir.resolve("p20")).key());
            Files.move(dir.resolve("p20"), elsewhere.resolve("p20"));
            Files.createDirectories(dir.resolve("p20"));
            watcher.registerAll();

            assertEquals(Set.of(dir, dir.resolve("p20")), watcher.registered.keySet());
            assertTrue(movedAway.stream().noneMatch(WatchKey::isValid), "directories outside the roots still watched");
            assertTrue(watcher.registered.get(dir.resolve("p20")).key().isValid(), "p20 not watched");
        }
    }

    @Test
    void unreadableSubdirectoryDoesNotLookLikeDeletedFiles() throws Exception {
        for (String name : List.of("a", "b", "c", "d")) {
            Files.createDirectories(dir.resolve(name));
            Files.writeString(dir.resolve(name + "/F.java"), name);
        }
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));
        Path locked = dir.resolve("b");
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            List<FileChange> changes = before.changesTo(before.rescan(List.of(dir)));
            assertEquals(List.of(), changes);
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void symlinkedRootIsScanned() throws Exception {
        Path real = Files.createDirectories(dir.resolve("real/p"));
        Files.writeString(real.resolve("A.java"), "class A {}");
        Path link = Files.createSymbolicLink(dir.resolve("link"), dir.resolve("real"));
        DirectorySnapshot empty = DirectorySnapshot.empty();
        List<FileChange> changes = empty.changesTo(DirectorySnapshot.take(List.of(link)));
        assertEquals(1, changes.size(), changes.toString());
        assertEquals("p/A.java", changes.getFirst().unixPath());
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR) // replaces System.err for a moment
    void failingListenerDoesNotWriteToTheTerminal() throws Exception {
        java.io.PrintStream originalErr = System.err;
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        LinkedBlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();
        System.setErr(new java.io.PrintStream(err, true));
        try (DirectoryWatcher watcher = new DirectoryWatcher(
                        "test-watch",
                        List.of(dir),
                        Duration.ofMillis(50),
                        changes -> {
                            throw new IllegalStateException("boom");
                        },
                        failures::add)
                .start()) {
            Files.writeString(dir.resolve("a.txt"), "x");
            assertNotNull(failures.poll(5, TimeUnit.SECONDS), "failure not reported");
        } finally {
            System.setErr(originalErr);
        }
        assertEquals("", err.toString());
    }

    @Test
    void watcherSurvivesAnErrorThrownByTheListener() throws Exception {
        // A LinkageError from an annotation processor, or an AssertionError in a hot swap, must not
        // end the watcher thread: every later save would then be ignored without a word.
        LinkedBlockingQueue<List<FileChange>> batches = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();
        java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (DirectoryWatcher watcher = new DirectoryWatcher(
                        "test-watch",
                        List.of(dir),
                        Duration.ofMillis(50),
                        changes -> {
                            if (first.getAndSet(false)) {
                                throw new NoClassDefFoundError("boom");
                            }
                            batches.add(changes);
                        },
                        failures::add)
                .start()) {
            Files.writeString(dir.resolve("a.txt"), "x");
            Throwable failure = failures.poll(5, TimeUnit.SECONDS);
            assertNotNull(failure, "failure not reported");
            assertTrue(failure instanceof NoClassDefFoundError, failure.toString());

            Files.writeString(dir.resolve("b.txt"), "y");
            List<FileChange> batch = batches.poll(5, TimeUnit.SECONDS);
            assertNotNull(batch, "the watcher stopped after the listener failed");
            assertEquals("b.txt", batch.getFirst().unixPath());
        }
    }
}
