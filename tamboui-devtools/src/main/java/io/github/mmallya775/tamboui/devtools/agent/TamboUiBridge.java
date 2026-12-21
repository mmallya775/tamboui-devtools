package io.github.mmallya775.tamboui.devtools.agent;

import dev.tamboui.layout.Size;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.ResizeEvent;
import java.lang.reflect.Field;

/**
 * The only agent class that links against TamboUI. It is loaded lazily, once a runner has
 * registered, so the agent itself runs fine in apps that never touch {@code TuiRunner}. A TamboUI
 * without a method used here ({@link LinkageError}) only costs that feature.
 */
final class TamboUiBridge {

    private TamboUiBridge() {}

    /**
     * Forces a full redraw. A {@link ResizeEvent} is the one event the run loop always answers with
     * a redraw, whatever the app's event handler returns.
     */
    static void repaint(Object runnerObject) {
        try {
            TuiRunner runner = (TuiRunner) runnerObject;
            if (runner.isRunning()) {
                runner.dispatch(resizeEvent(runner));
            }
        } catch (LinkageError e) {
            LinkageProblems.report("repaint after hot swap", e);
        }
    }

    private static ResizeEvent resizeEvent(TuiRunner runner) {
        int width = 0;
        int height = 0;
        try {
            Size size = runner.backend().size();
            width = size.width();
            height = size.height();
        } catch (Exception | LinkageError ignored) {
            // the size is informative only
        }
        return ResizeEvent.of(width, height);
    }

    /**
     * Leaves the error screen TamboUI shows after an exception in render code, so that hot-swapping
     * the fix brings the app straight back. Call {@link #repaint} afterwards.
     *
     * @return whether the runner was showing an error
     */
    static boolean clearErrorState(Object runnerObject) {
        try {
            Field inError = TuiRunner.class.getDeclaredField("inErrorState");
            inError.setAccessible(true);
            if (!inError.getBoolean(runnerObject)) {
                return false;
            }
            Field lastError = TuiRunner.class.getDeclaredField("lastError");
            lastError.setAccessible(true);
            inError.setBoolean(runnerObject, false);
            // The exception is let go on the render thread only: it may be drawing the error screen
            // right now, and would end the app with a NullPointerException.
            Runnable forget = () -> {
                try {
                    if (!inError.getBoolean(runnerObject)) {
                        lastError.set(runnerObject, null);
                    }
                } catch (IllegalAccessException e) {
                    // kept until the next error
                }
            };
            // The run loop is most likely blocked waiting for an event inside its error-screen loop,
            // which takes one more event before it sees the flag, and ignores it. So queue the task
            // twice: the second one, and the repaint that follows, reach the normal loop.
            try {
                TuiRunner runner = (TuiRunner) runnerObject;
                runner.runOnRenderThread(forget);
                runner.runOnRenderThread(forget);
            } catch (LinkageError e) {
                LinkageProblems.report("repaint after hot swap", e);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** Without {@code quit()} the agent's exit timer still ends the app for a restart. */
    static void quit(Object runnerObject) {
        try {
            ((TuiRunner) runnerObject).quit();
        } catch (LinkageError e) {
            LinkageProblems.report("quitting the runner", e);
        }
    }
}
