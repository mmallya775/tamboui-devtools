package io.github.mmallya775.tamboui.devtools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** DevState when the session directory misbehaves: saving never throws or prints. */
@ResourceLock(Resources.SYSTEM_PROPERTIES) // the session property; DevState is a singleton
@ResourceLock(Resources.SYSTEM_ERR) // replaces System.err to check nothing is printed
class DevStateFailuresTest {

    static final class Counter implements Serializable {
        int value;
    }

    @TempDir
    Path session;

    private PrintStream err;
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        err = System.err;
        System.setErr(new PrintStream(printed, true));
    }

    @AfterEach
    void tearDown() {
        System.setErr(err);
        System.clearProperty(SessionLayout.SESSION_PROPERTY);
        DevState.reset();
    }

    @Test
    void putNullForgetsTheKey() {
        DevState.put("theme", "dark");
        DevState.save();
        DevState.reset();

        DevState.put("theme", null);
        DevState.save();
        DevState.reset();

        assertEquals("light", DevState.retain("theme", () -> "light"));
    }

    @Test
    void aFailedSaveLeavesNoPartialFile() throws Exception {
        // The file can't be put in place: a directory with something in it is there.
        Files.createDirectories(session.resolve(SessionLayout.STATE_FILE).resolve("occupied"));
        DevState.put("theme", "dark");
        DevState.save();
        assertFalse(Files.exists(session.resolve(SessionLayout.STATE_FILE + ".tmp")));
    }

    @Test
    void nothingRetainedWritesNothing() {
        DevState.save();
        assertFalse(Files.exists(session.resolve(SessionLayout.STATE_FILE)));
    }

    @Test
    void aStateFileThatCantBeReplacedIsLogged() throws Exception {
        // a directory in the way: the save fails at the last step
        Files.createDirectories(session.resolve(SessionLayout.STATE_FILE).resolve("x"));
        DevState.retain("counter", Counter::new).value = 3;

        DevState.save();

        assertEquals("", printed.toString(), "nothing on the app's terminal");
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("could not save DevState"), log);
    }

    @Test
    void aReadOnlySessionDirectoryLosesTheValuesQuietly() throws Exception {
        DevState.retain("counter", Counter::new).value = 3;
        Files.setPosixFilePermissions(session, PosixFilePermissions.fromString("r-x------"));
        try {
            DevState.save();
        } finally {
            Files.setPosixFilePermissions(session, PosixFilePermissions.fromString("rwx------"));
        }
        assertEquals("", printed.toString(), "nothing on the app's terminal");
        DevState.reset();
        assertEquals(0, DevState.retain("counter", Counter::new).value);
    }

    @Test
    void aDeletedSessionDirectoryLosesTheValuesQuietly() throws Exception {
        Path gone = session.resolve("gone");
        System.setProperty(SessionLayout.SESSION_PROPERTY, gone.toString());
        DevState.retain("counter", Counter::new).value = 3;

        DevState.save();

        assertEquals("", printed.toString(), "nothing on the app's terminal");
        assertFalse(Files.exists(gone));
    }

    @Test
    void aFailedSaveKeepsThePreviousFile() throws Exception {
        DevState.retain("counter", Counter::new).value = 1;
        DevState.save();
        DevState.reset();
        DevState.retain("counter", Counter::new).value = 2;
        // the temporary file can't be created: the old state stays readable
        Files.createDirectories(
                session.resolve(SessionLayout.STATE_FILE + ".tmp").resolve("x"));

        DevState.save();
        DevState.reset();

        assertEquals(1, DevState.retain("counter", Counter::new).value);
    }

    @Test
    void savesFromSeveralThreadsLeaveAReadableFile() throws Exception {
        List<String> list = DevState.retain("list", ArrayList::new);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<?>> saves = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int n = i;
                saves.add(pool.submit(() -> {
                    go.await();
                    for (int j = 0; j < 50; j++) {
                        DevState.put("k" + n, j);
                        DevState.save();
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : saves) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        list.add("x");
        DevState.save();
        DevState.reset();

        assertEquals(List.of("x"), DevState.retain("list", ArrayList::new));
        for (int i = 0; i < 4; i++) {
            assertEquals(49, DevState.retain("k" + i, () -> -1));
        }
        assertEquals("", printed.toString());
    }
}
