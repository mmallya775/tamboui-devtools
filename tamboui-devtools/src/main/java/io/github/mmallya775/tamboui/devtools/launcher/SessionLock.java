package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Makes sure only one dev session uses a session directory. Two sessions would delete each
 * other's log, saved state and restart marker (a session whose marker was taken would think the
 * user quit). The OS releases the lock if the supervisor dies.
 */
final class SessionLock implements AutoCloseable {

    static final String LOCK_FILE = "session.lock";

    private final FileChannel channel;
    private final FileLock lock;

    private SessionLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    static SessionLock acquire(Path sessionDir) throws IOException {
        Files.createDirectories(sessionDir);
        FileChannel channel =
                FileChannel.open(sessionDir.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null; // held by this JVM
        }
        if (lock == null) {
            channel.close();
            throw new IOException("Another TamboUI dev session is already running for this project (" + sessionDir
                    + "). Quit it first.");
        }
        return new SessionLock(channel, lock);
    }

    @Override
    public void close() throws IOException {
        lock.release();
        channel.close();
    }
}
