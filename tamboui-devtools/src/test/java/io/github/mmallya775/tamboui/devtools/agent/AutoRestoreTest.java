package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link AutoRestore} within one JVM: each "run" is a reset followed by the app's run calls. */
class AutoRestoreTest {

    static class Inbox {
        int unread;
    }

    static class Editor {
        String text = "";
    }

    @TempDir
    Path session;

    private final List<String> log = new ArrayList<>();

    @AfterEach
    void tearDown() {
        AutoRestore.reset();
        AutoRestore.captureBudgetNanos = AutoRestore.DEFAULT_BUDGET_NANOS;
    }

    private void newRun() {
        AutoRestore.reset();
        AutoRestore.install(session, true, log::add, false);
    }

    private void restart() throws Exception {
        Files.createFile(session.resolve(SessionLayout.RESTART_MARKER));
        AutoRestore.saveIfRestarting();
        Files.delete(session.resolve(SessionLayout.RESTART_MARKER));
    }

    @Test
    void restoresEachRunCallFromTheSameCallOfThePreviousRun() throws Exception {
        newRun();
        Inbox inbox = new Inbox();
        Editor editor = new Editor();
        AutoRestore.runStarting(null, inbox, null);
        AutoRestore.runStarting(null, editor, null);
        inbox.unread = 3;
        editor.text = "draft";
        restart();

        newRun();
        Inbox inbox2 = new Inbox();
        Editor editor2 = new Editor();
        AutoRestore.runStarting(null, inbox2, null);
        AutoRestore.runStarting(null, editor2, null);
        assertEquals(3, inbox2.unread);
        assertEquals("draft", editor2.text);
    }

    @Test
    void aStateTooLargeToCaptureInTimeIsSkippedWithoutShiftingTheOthers() throws Exception {
        newRun();
        AutoRestore.captureBudgetNanos = 0; // the first run call's state takes "too long"
        AutoRestore.runStarting(null, new Inbox(), null);
        AutoRestore.captureBudgetNanos = AutoRestore.DEFAULT_BUDGET_NANOS;
        Editor editor = new Editor();
        AutoRestore.runStarting(null, editor, null);
        editor.text = "draft";
        restart();
        assertTrue(log.stream().anyMatch(l -> l.contains("transient")), log.toString());

        newRun();
        AutoRestore.runStarting(null, new Inbox(), null);
        Editor editor2 = new Editor();
        AutoRestore.runStarting(null, editor2, null);
        assertEquals("draft", editor2.text);
    }

    /** An app collection with a bug: reading it throws an Error, not an exception. */
    static class BrokenView {
        List<Object> items = new AbstractList<>() {
            @Override
            public Object get(int index) {
                throw new AssertionError("app bug");
            }

            @Override
            public int size() {
                return 1;
            }
        };
    }

    @Test
    void anErrorWhileCapturingARunDoesNotShiftTheOthers() throws Exception {
        newRun();
        AutoRestore.runStarting(null, new BrokenView(), null);
        Editor editor = new Editor();
        AutoRestore.runStarting(null, editor, null);
        editor.text = "draft";
        assertTrue(log.stream().anyMatch(l -> l.contains("app bug")), log.toString());
        restart();

        newRun();
        AutoRestore.runStarting(null, new Inbox(), null); // the bug is fixed in this run
        Editor editor2 = new Editor();
        AutoRestore.runStarting(null, editor2, null);
        assertEquals("draft", editor2.text);
    }

    static class Registry {
        List<Object> items = new AbstractList<>() {
            @Override
            public Object get(int index) {
                throw new IllegalStateException("registry closed");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        String text = "";
    }

    @Test
    void anIllegalStateExceptionOfTheAppIsNotTakenForATooLargeState() throws Exception {
        newRun();
        Registry old = new Registry();
        AutoRestore.runStarting(null, old, null);
        old.text = "draft";
        restart();
        assertTrue(log.stream().noneMatch(l -> l.contains("transient")), log.toString());

        newRun();
        Registry fresh = new Registry();
        AutoRestore.runStarting(null, fresh, null);
        assertEquals("draft", fresh.text); // only the collection that can't be read is left out
    }

    @Test
    void anUnreadableStateFileIsIgnoredAndDeleted() throws Exception {
        Files.write(session.resolve(SessionLayout.APP_STATE_FILE), new byte[] {'T', 'D', 'S', '1', 0, 0, 0, 1});
        newRun();
        Editor editor = new Editor();
        AutoRestore.runStarting(null, editor, null);
        assertEquals("", editor.text);
        assertTrue(Files.notExists(session.resolve(SessionLayout.APP_STATE_FILE)));
    }

    @Test
    void thePreviousRunsStateIsReleasedOnceItIsRestored() throws Exception {
        newRun();
        Editor editor = new Editor();
        AutoRestore.runStarting(null, editor, null);
        editor.text = "draft";
        restart();

        newRun();
        Editor editor2 = new Editor();
        AutoRestore.runStarting(null, editor2, null);
        assertEquals("draft", editor2.text);
        // Restored strings are the snapshot's own: once the app drops one, nothing may hold it.
        WeakReference<String> restored = new WeakReference<>(editor2.text);
        editor2.text = "";
        assertCollected(restored, "a value of the previous run");
    }

    @Test
    void aStateThatIsNotKeptDoesNotKeepTheAppsObjectsAlive() throws Exception {
        newRun();
        AutoRestore.captureBudgetNanos = 0;
        Object runner = new Object();
        Editor editor = new Editor();
        AutoRestore.runStarting(runner, editor, null);
        AutoRestore.runEnded(runner);
        WeakReference<Object> view = new WeakReference<>(editor);
        editor = null;
        assertCollected(view, "a view whose state is not kept");
    }

    @Test
    void anEndedRunnerIsNotKeptAlive() throws Exception {
        newRun();
        Object runner = new Object();
        AutoRestore.runStarting(runner, new Editor(), null);
        AutoRestore.runEnded(runner);
        WeakReference<Object> ended = new WeakReference<>(runner);
        runner = null;
        assertCollected(ended, "an ended runner");
    }

    @Test
    void appsThatRunManyTimesDoNotAccumulateTheirClosedViews() throws Exception {
        newRun();
        Editor first = new Editor();
        AutoRestore.runStarting(null, first, null);
        List<WeakReference<Object>> views = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Object runner = new Object();
            Editor view = new Editor();
            AutoRestore.runStarting(runner, view, null);
            AutoRestore.runEnded(runner);
            views.add(new WeakReference<>(view));
        }
        for (WeakReference<Object> later : views.subList(AutoRestore.MAX_RUNS, views.size())) {
            assertCollected(later, "a view closed long ago");
        }
        first.text = "draft";
        restart();
        assertEquals(
                AutoRestore.MAX_RUNS,
                AutoRestore.read(session.resolve(SessionLayout.APP_STATE_FILE)).size());

        newRun();
        Editor restored = new Editor();
        AutoRestore.runStarting(null, restored, null);
        assertEquals("draft", restored.text);
    }

    @Test
    void aFailedSaveLeavesNoPartialFile() throws Exception {
        StateSnapshot broken = new StateSnapshot();
        broken.roots.add(new Object()); // written last: the file is partly written by then
        Path file = session.resolve(SessionLayout.APP_STATE_FILE);
        assertThrows(IOException.class, () -> AutoRestore.write(file, List.of(new AutoRestore.Saved(broken, broken))));
        try (Stream<Path> files = Files.list(session)) {
            assertEquals(List.of(), files.toList());
        }
    }

    private static void assertCollected(WeakReference<?> ref, String what) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (ref.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(5);
        }
        assertTrue(ref.get() == null, what + " is still reachable");
    }
}
