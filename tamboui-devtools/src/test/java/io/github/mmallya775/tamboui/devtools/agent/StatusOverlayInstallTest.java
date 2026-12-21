package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.buffer.DiffResult;
import dev.tamboui.layout.Position;
import dev.tamboui.layout.Size;
import dev.tamboui.terminal.Backend;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The status badge installed into a real {@link TuiRunner} (not instrumented here, so its
 * processor list is the unmodifiable one TamboUI makes) and drawn through its render loop.
 */
class StatusOverlayInstallTest {

    private static final int WIDTH = 60;
    private static final int HEIGHT = 5;

    @TempDir
    Path session;

    @Test
    void theBadgeIsInstalledOnceAndDrawnIntoTheAppsFrames() throws Exception {
        AgentConfig config = new AgentConfig(session, List.of(), true, true, true, true, -1);
        List<String> logged = new ArrayList<>();
        ScreenBackend screen = new ScreenBackend();
        try (TuiRunner runner = TuiRunner.create(TuiConfig.builder()
                .backend(screen)
                .rawMode(false)
                .alternateScreen(false)
                .hideCursor(false)
                .noTick()
                .build())) {
            UiHooks first = UiHooks.install(runner, config, logged::add, UiHooks.NONE);
            UiHooks again = UiHooks.install(runner, config, logged::add, first);
            assertSame(first, again);
            assertEquals(List.of(), logged);
            assertEquals(1, processors(runner).stream().filter(p -> p == first).count(), "installed twice");

            // The overlay is a singleton for the app: its status file is that of the first test
            // that installed it, whose directory may be gone.
            Path status = ((StatusOverlay) first).statusFileForTesting();
            Files.createDirectories(status.getParent());
            Files.writeString(status, "ERROR\nA.java:1: boom\n");
            first.refreshStatus();

            Thread loop = new Thread(() -> {
                try {
                    runner.run((event, r) -> false, frame -> {});
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            loop.start();
            awaitTrue(
                    () -> screen.line(HEIGHT - 1).contains("compile error: A.java:1: boom"),
                    () -> "error badge; screen:\n" + screen.dump());

            Files.writeString(status, "OK\n\n");
            first.refreshStatus();
            TamboUiBridge.repaint(runner); // what DevAgent.repaintAll does for registered runners
            awaitTrue(
                    () -> !screen.line(HEIGHT - 1).contains("compile error"),
                    () -> "badge gone after the fix; screen:\n" + screen.dump());

            runner.quit();
            loop.join(2_000);
        }
    }

    @Test
    void somethingThatIsNotARunnerKeepsTheCurrentHooks() {
        List<String> logged = new ArrayList<>();
        UiHooks current = new UiHooks() {};
        AgentConfig config = new AgentConfig(session, List.of(), true, true, true, true, -1);

        assertSame(current, UiHooks.install("not a runner", config, logged::add, current));
        assertTrue(logged.getFirst().startsWith("status overlay unavailable"), logged.toString());
    }

    @Test
    void anErrorWithoutDetailPointsAtTheLog() throws Exception {
        Path status = session.resolve(SessionLayout.STATUS_FILE);
        Files.writeString(status, "ERROR\n\n");
        StatusOverlay overlay = StatusOverlay.forTesting(status);
        overlay.pollStatus();
        dev.tamboui.buffer.Buffer buffer = dev.tamboui.buffer.Buffer.empty(dev.tamboui.layout.Rect.of(WIDTH, 2));
        overlay.process(dev.tamboui.terminal.Frame.forTesting(buffer));
        StringBuilder row = new StringBuilder();
        for (int x = 0; x < WIDTH; x++) {
            row.append(buffer.get(x, 1).symbol());
        }
        assertTrue(row.toString().contains("compile error: see " + SessionLayout.LOG_FILE), row.toString());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> processors(TuiRunner runner) throws Exception {
        Field field = TuiRunner.class.getDeclaredField("postRenderProcessors");
        field.setAccessible(true);
        return (List<Object>) field.get(runner);
    }

    private static void awaitTrue(BooleanSupplier condition, java.util.function.Supplier<String> what)
            throws InterruptedException {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what.get());
            }
            Thread.sleep(5);
        }
    }

    /** A terminal of fixed size that keeps what was drawn, with no input. */
    private static final class ScreenBackend implements Backend {

        private final String[][] cells = new String[HEIGHT][WIDTH];

        synchronized String dump() {
            StringBuilder s = new StringBuilder();
            for (int y = 0; y < HEIGHT; y++) {
                s.append('[').append(line(y)).append("]\n");
            }
            return s.toString();
        }

        synchronized String line(int y) {
            StringBuilder s = new StringBuilder();
            for (String cell : cells[y]) {
                s.append(cell == null ? " " : cell);
            }
            return s.toString();
        }

        @Override
        public synchronized void draw(DiffResult diff) {
            for (int i = 0; i < diff.size(); i++) { // (the index-based view every TamboUI release has)
                int x = diff.getX(i);
                int y = diff.getY(i);
                if (y >= 0 && y < HEIGHT && x >= 0 && x < WIDTH) {
                    cells[y][x] = diff.getCell(i).symbol();
                }
            }
        }

        @Override
        public void flush() {}

        @Override
        public void clear() {}

        @Override
        public Size size() {
            return new Size(WIDTH, HEIGHT);
        }

        @Override
        public void showCursor() {}

        @Override
        public void hideCursor() {}

        @Override
        public Position getCursorPosition() {
            return new Position(0, 0);
        }

        @Override
        public void setCursorPosition(Position position) {}

        @Override
        public void enterAlternateScreen() {}

        @Override
        public void leaveAlternateScreen() {}

        @Override
        public void enableRawMode() {}

        @Override
        public void disableRawMode() {}

        @Override
        public void writeRaw(byte[] data) {}

        @Override
        public void onResize(Runnable handler) {}

        @Override
        public int read(int timeoutMs) {
            try {
                Thread.sleep(Math.max(1, timeoutMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return -2;
        }

        @Override
        public int peek(int timeoutMs) {
            return -2;
        }

        @Override
        public void close() {}
    }
}
