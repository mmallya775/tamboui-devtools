package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.buffer.DiffResult;
import dev.tamboui.layout.Position;
import dev.tamboui.layout.Size;
import dev.tamboui.terminal.Backend;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.ResizeEvent;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** Runs a real {@link TuiRunner} loop on a headless backend. */
class TamboUiBridgeTest {

    @Test
    void repaintAfterLeavingTheErrorScreenDrawsTheAppAgain() throws Exception {
        AtomicBoolean broken = new AtomicBoolean(true);
        AtomicInteger appFrames = new AtomicInteger();
        try (TuiRunner runner = TuiRunner.create(headless())) {
            Thread loop = startLoop(runner, broken, appFrames);

            awaitTrue(() -> inErrorState(runner), "error screen");
            Thread.sleep(100); // the loop now waits for events in error mode
            broken.set(false); // the fix is hot-swapped in

            // What DevAgent does after a successful swap. No key press or tick follows.
            assertTrue(TamboUiBridge.clearErrorState(runner));
            TamboUiBridge.repaint(runner);

            awaitTrue(() -> appFrames.get() > 0, "a frame of the app after the fix");
            runner.quit();
            loop.join(2_000);
        }
    }

    @Test
    void leavingTheErrorScreenWhileItIsDrawnDoesNotEndTheApp() throws Exception {
        AtomicBoolean broken = new AtomicBoolean(true);
        AtomicInteger appFrames = new AtomicInteger();
        HeadlessBackend backend = new HeadlessBackend();
        try (TuiRunner runner = TuiRunner.create(headless(backend))) {
            Thread loop = startLoop(runner, broken, appFrames);
            awaitTrue(() -> inErrorState(runner), "error screen");
            Thread.sleep(100); // the loop now waits for events in error mode

            // The swap of the fix arrives while the render thread is drawing the error screen again:
            // TamboUI asks for the size after it has checked that there is an error to show.
            AtomicBoolean cleared = new AtomicBoolean();
            backend.onSize = () -> {
                if (Thread.currentThread() == loop && !cleared.getAndSet(true)) {
                    broken.set(false);
                    Thread swap = new Thread(() -> {
                        TamboUiBridge.clearErrorState(runner);
                        TamboUiBridge.repaint(runner);
                    });
                    swap.start();
                    try {
                        swap.join(2_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            runner.dispatch(ResizeEvent.of(40, 10));

            awaitTrue(() -> appFrames.get() > 0 || !loop.isAlive(), "a frame of the app after the fix");
            assertTrue(loop.isAlive(), "the run loop ended");
            awaitTrue(() -> lastError(runner) == null, "the fixed exception to be let go");
            runner.quit();
            loop.join(2_000);
        }
    }

    @Test
    void repaintRendersExactlyOnceWithoutTouchingTheEventHandler() throws Exception {
        AtomicInteger appFrames = new AtomicInteger();
        AtomicInteger handledEvents = new AtomicInteger();
        try (TuiRunner runner = TuiRunner.create(headless())) {
            Thread loop = new Thread(() -> {
                try {
                    runner.run(
                            (event, r) -> {
                                handledEvents.incrementAndGet();
                                return false;
                            },
                            frame -> appFrames.incrementAndGet());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            loop.start();
            awaitTrue(() -> appFrames.get() == 1, "first frame");

            TamboUiBridge.repaint(runner);
            awaitTrue(() -> appFrames.get() == 2, "repaint");
            Thread.sleep(100);
            assertEquals(2, appFrames.get());
            // The app never sees the repaint, so it can't reset scroll or layout state because of it.
            assertEquals(0, handledEvents.get());
            runner.quit();
            loop.join(2_000);
        }
    }

    private static Thread startLoop(TuiRunner runner, AtomicBoolean broken, AtomicInteger appFrames) {
        Thread loop = new Thread(
                () -> {
                    try {
                        runner.run((event, r) -> false, frame -> {
                            if (broken.get()) {
                                throw new IllegalStateException("boom");
                            }
                            appFrames.incrementAndGet();
                        });
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                "test-render-loop");
        loop.start();
        return loop;
    }

    private static TuiConfig headless() {
        return headless(new HeadlessBackend());
    }

    private static TuiConfig headless(Backend backend) {
        return TuiConfig.builder()
                .backend(backend)
                .rawMode(false)
                .alternateScreen(false)
                .hideCursor(false)
                .noTick()
                .build();
    }

    private static boolean inErrorState(TuiRunner runner) {
        return (Boolean) read(runner, "inErrorState");
    }

    private static Object lastError(TuiRunner runner) {
        return read(runner, "lastError");
    }

    private static Object read(TuiRunner runner, String name) {
        try {
            Field field = TuiRunner.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(runner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        long end = System.nanoTime() + 2_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(5);
        }
    }

    /** A terminal with a fixed size, no input and no output. */
    private static final class HeadlessBackend implements Backend {

        volatile Runnable onSize = () -> {};

        @Override
        public void draw(DiffResult diff) {}

        @Override
        public void flush() {}

        @Override
        public void clear() {}

        @Override
        public Size size() {
            onSize.run();
            return new Size(40, 10);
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
        public int read(int timeoutMs) throws java.io.IOException {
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
