package io.github.mmallya775.tamboui.devtools.watch;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Watches directory trees and reports batches of real content changes.
 * <p>
 * File system events only act as a trigger: after they settle for the debounce period the trees
 * are rescanned and compared with the previous {@link DirectorySnapshot}. This copes with editors
 * that save through temp files, compilers that rewrite unchanged class files, directories created
 * after start, and lost (overflowed) events. A slow periodic rescan backs up the event mechanism.
 */
public final class DirectoryWatcher implements AutoCloseable {

    /** Rescan interval when the OS reports changes itself (Linux inotify, Windows). */
    private static final long FALLBACK_SCAN_MILLIS = 2_000;
    /**
     * Rescan interval when the JDK has no native file watching and only polls, every 2-10 s (macOS).
     * Scanning a source or classes tree is cheap, so poll often ourselves.
     */
    private static final long POLLING_SCAN_MILLIS = 300;

    /**
     * @param key     the watch; the same object for two paths of one directory
     * @param fileKey identifies the directory itself (null on Windows): a path can be given to
     *                another directory while the watch of the first one stays valid
     */
    record Registration(WatchKey key, Object fileKey) {}

    private final List<Path> roots;
    private final Duration debounce;
    private final Consumer<List<FileChange>> listener;
    private final Consumer<Throwable> onError;
    private final WatchService watchService;
    /** Every directory in the trees that is being watched. */
    final Map<Path, Registration> registered = new HashMap<>();

    private final Thread thread;
    private final long fallbackScanMillis;
    private volatile boolean running = true;
    private DirectorySnapshot snapshot;

    /**
     * @param name     thread name
     * @param roots    directories to watch (they may not exist yet)
     * @param debounce quiet time required after the last event before reporting
     * @param listener receives each non-empty batch of changes, on the watcher thread
     * @throws IOException if the watch service cannot be created
     */
    public DirectoryWatcher(String name, List<Path> roots, Duration debounce, Consumer<List<FileChange>> listener)
            throws IOException {
        this(name, roots, debounce, listener, e -> {});
    }

    /**
     * @param name     thread name
     * @param roots    directories to watch (they may not exist yet)
     * @param debounce quiet time required after the last event before reporting
     * @param listener receives each non-empty batch of changes, on the watcher thread
     * @param onError  told when the listener throws, also an {@link Error} (a linkage error from an
     *                 annotation processor, say); the watcher carries on. Never print from here
     *                 while an app owns the terminal.
     * @throws IOException if the watch service cannot be created
     */
    public DirectoryWatcher(
            String name,
            List<Path> roots,
            Duration debounce,
            Consumer<List<FileChange>> listener,
            Consumer<Throwable> onError)
            throws IOException {
        this.onError = onError;
        this.roots = roots.stream().map(p -> p.toAbsolutePath().normalize()).toList();
        this.debounce = debounce;
        this.listener = listener;
        this.watchService = FileSystems.getDefault().newWatchService();
        this.fallbackScanMillis =
                watchService.getClass().getName().contains("Polling") ? POLLING_SCAN_MILLIS : FALLBACK_SCAN_MILLIS;
        this.snapshot = DirectorySnapshot.take(this.roots);
        registerAll();
        this.thread = new Thread(this::loop, name);
        this.thread.setDaemon(true);
    }

    /**
     * Starts watching.
     *
     * @return this
     */
    public DirectoryWatcher start() {
        thread.start();
        return this;
    }

    /**
     * Rescans right now (on the caller's thread) and reports changes, if any. Useful to pick up
     * changes the caller knows were just made, without waiting for the debounce.
     */
    public synchronized void scanNow() {
        DirectorySnapshot next = snapshot.rescan(roots);
        List<FileChange> changes = snapshot.changesTo(next);
        snapshot = next;
        if (!changes.isEmpty()) {
            listener.accept(changes);
        }
    }

    private void loop() {
        long lastScan = System.currentTimeMillis();
        try {
            while (running) {
                WatchKey key = watchService.poll(fallbackScanMillis, TimeUnit.MILLISECONDS);
                boolean triggered = false;
                // Drain until things are quiet for the debounce period.
                while (key != null) {
                    triggered = true;
                    key.pollEvents();
                    key.reset(); // false once the directory is gone; registerAll() drops it
                    key = watchService.poll(debounce.toMillis(), TimeUnit.MILLISECONDS);
                }
                if (!running) {
                    return;
                }
                long now = System.currentTimeMillis();
                if (triggered || now - lastScan >= fallbackScanMillis) {
                    lastScan = now;
                    registerAll();
                    try {
                        scanNow();
                    } catch (RuntimeException | Error e) {
                        // An uncaught throwable would end this thread, so that no change is ever
                        // reported again, and print its stack trace onto the app's screen.
                        try {
                            onError.accept(e);
                        } catch (RuntimeException | Error ignored) {
                            // nothing more to do
                        }
                    }
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException e) {
            // closing
        }
    }

    void registerAll() {
        // A deleted directory's key is cancelled: forget it, so a directory created again at the
        // same path is registered again instead of being left to the slow fallback scan.
        registered.values().removeIf(r -> !r.key().isValid());
        Set<Path> present = new HashSet<>();
        List<WatchKey> dropped = new ArrayList<>();
        boolean complete = true;
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try {
                Files.walkFileTree(
                        root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                                present.add(dir);
                                register(dir, attrs.fileKey(), dropped);
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFileFailed(Path file, IOException e) {
                                return FileVisitResult.CONTINUE; // retried on the next scan
                            }
                        });
            } catch (IOException | RuntimeException e) {
                complete = false; // retried on next scan
            }
        }
        // The OS goes on watching a directory that was renamed or moved out of the trees, so its key
        // stays valid: without this, every such move would leave an entry behind for the whole
        // session, and a move out of the trees also a watch in the kernel (limited per user).
        if (complete) {
            registered
                    .entrySet()
                    .removeIf(e -> !present.contains(e.getKey())
                            && dropped.add(e.getValue().key()));
        }
        for (WatchKey key : dropped) {
            // The same key may also stand for another path: the directory's new name.
            if (registered.values().stream().noneMatch(r -> r.key() == key)) {
                key.cancel();
            }
        }
    }

    /** @param dropped receives the watch of another directory that was at this path before */
    private void register(Path dir, Object fileKey, List<WatchKey> dropped) {
        Registration known = registered.get(dir);
        if (known != null && Objects.equals(known.fileKey(), fileKey)) {
            return;
        }
        try {
            WatchKey key = dir.register(
                    watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            registered.put(dir, new Registration(key, fileKey));
            if (known != null) {
                dropped.add(known.key());
            }
        } catch (IOException e) {
            // directory vanished; the fallback scan still covers it
        }
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
        try {
            watchService.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
