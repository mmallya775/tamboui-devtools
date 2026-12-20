package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionLockTest {

    @Test
    void secondSessionOnTheSameDirectoryIsRefusedUntilTheFirstEnds(@TempDir Path dir) throws Exception {
        try (SessionLock first = SessionLock.acquire(dir)) {
            IOException e = assertThrows(IOException.class, () -> SessionLock.acquire(dir));
            assertTrue(e.getMessage().contains("already running"), e.getMessage());
        }
        SessionLock.acquire(dir).close(); // free again
    }

    @Test
    void secondDevSessionFailsFast(@TempDir Path project) throws Exception {
        DevConfig config = DevConfig.builder()
                .mainClass("x.Main")
                .classesDir(project.resolve("classes"))
                .build();
        try (SessionLock held = SessionLock.acquire(config.sessionDir())) {
            DevSession session =
                    new DevSession(config, new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
            assertThrows(IOException.class, session::run);
        }
    }
}
