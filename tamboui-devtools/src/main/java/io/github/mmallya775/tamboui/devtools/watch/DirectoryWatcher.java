package io.github.mmallya775.tamboui.devtools.watch;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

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

    private final List<Path> roots;
    private final Duration debounce;
    private final Consumer<List<FileChange>> listener;
    private final Consumer<RuntimeException> onError;
    private final WatchService watchService;
    private final Set<Path> registered = new HashSet<>();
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
     * @param onError  told when the listener throws; the watcher carries on. Never print from
     *                 here while an app owns the terminal.
     * @throws IOException if the watch service cannot be created
     */
    public DirectoryWatcher(
            String name,
            List<Path> roots,
            Duration debounce,
            Consumer<List<FileChange>> listener,
            Consumer<RuntimeException> onError)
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
                    key.reset();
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
                    } catch (RuntimeException e) {
                        onError.accept(e);
                    }
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException e) {
            // closing
        }
    }

    private void registerAll() {
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> dirs = Files.walk(root)) {
                dirs.filter(Files::isDirectory).forEach(this::register);
            } catch (IOException | RuntimeException e) {
                // retried on next scan
            }
        }
    }

    private void register(Path dir) {
        if (registered.contains(dir)) {
            return;
        }
        try {
            dir.register(
                    watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            registered.add(dir);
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
