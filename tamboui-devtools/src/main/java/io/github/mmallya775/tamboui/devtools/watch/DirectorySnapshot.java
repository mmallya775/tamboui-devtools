package io.github.mmallya775.tamboui.devtools.watch;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Content snapshot of a set of directory trees, leaving out {@link IgnoredFiles editor noise}.
 * Comparing two snapshots tells which files were added, removed or really modified: a file
 * rewritten with identical bytes (which compilers do all the time) does not count as a change.
 */
public final class DirectorySnapshot {

    private record Entry(long size, long modified, long crc) {}

    private final Map<Path, Map<Path, Entry>> roots;

    private DirectorySnapshot(Map<Path, Map<Path, Entry>> roots) {
        this.roots = roots;
    }

    /**
     * @return a snapshot of nothing
     */
    public static DirectorySnapshot empty() {
        return new DirectorySnapshot(Map.of());
    }

    /**
     * Takes a full snapshot, hashing every file.
     *
     * @param roots directories to scan; missing ones are treated as empty
     * @return the snapshot
     */
    public static DirectorySnapshot take(List<Path> roots) {
        return empty().rescan(roots);
    }

    /**
     * Takes a new snapshot of {@code roots}, re-hashing only files whose size or timestamp differ
     * from this snapshot.
     *
     * @param rootsToScan directories to scan
     * @return the new snapshot
     */
    public DirectorySnapshot rescan(List<Path> rootsToScan) {
        Map<Path, Map<Path, Entry>> result = new HashMap<>();
        for (Path root : rootsToScan) {
            Map<Path, Entry> previous = roots.getOrDefault(root, Map.of());
            Map<Path, Entry> entries = new HashMap<>();
            if (Files.isDirectory(root)) {
                try (Stream<Path> files = Files.walk(root)) {
                    files.forEach(file -> {
                        try {
                            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                            if (!attrs.isRegularFile() || IgnoredFiles.isIgnored(file)) {
                                return;
                            }
                            Path rel = root.relativize(file);
                            long size = attrs.size();
                            long modified = attrs.lastModifiedTime().toMillis();
                            Entry old = previous.get(rel);
                            if (old != null && old.size == size && old.modified == modified) {
                                entries.put(rel, old);
                            } else {
                                entries.put(rel, new Entry(size, modified, crc(file)));
                            }
                        } catch (NoSuchFileException e) {
                            // deleted while scanning
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
                } catch (IOException | UncheckedIOException e) {
                    // Directory changed under our feet: keep what we have, the next scan fixes it.
                }
            }
            result.put(root, entries);
        }
        return new DirectorySnapshot(result);
    }

    /**
     * Lists what changed from this snapshot to {@code newer}.
     *
     * @param newer the later snapshot
     * @return the changes, possibly empty
     */
    public List<FileChange> changesTo(DirectorySnapshot newer) {
        List<FileChange> changes = new ArrayList<>();
        for (Map.Entry<Path, Map<Path, Entry>> root : newer.roots.entrySet()) {
            Map<Path, Entry> before = roots.getOrDefault(root.getKey(), Map.of());
            for (Map.Entry<Path, Entry> file : root.getValue().entrySet()) {
                Entry old = before.get(file.getKey());
                if (old == null) {
                    changes.add(new FileChange(root.getKey(), file.getKey(), FileChange.Kind.ADDED));
                } else if (old.crc != file.getValue().crc || old.size != file.getValue().size) {
                    changes.add(new FileChange(root.getKey(), file.getKey(), FileChange.Kind.MODIFIED));
                }
            }
            for (Path rel : before.keySet()) {
                if (!root.getValue().containsKey(rel)) {
                    changes.add(new FileChange(root.getKey(), rel, FileChange.Kind.REMOVED));
                }
            }
        }
        return changes;
    }

    private static long crc(Path file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                crc.update(buffer, 0, n);
            }
        }
        return crc.getValue();
    }
}
