package cloud.mallya.tamboui.devtools.agent;

import dev.tamboui.layout.Size;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.ResizeEvent;

import java.lang.reflect.Field;

/**
 * The only agent class that links against TamboUI. It is loaded lazily, once a runner has
 * registered, so the agent itself runs fine in apps that never touch {@code TuiRunner}.
 */
final class TamboUiBridge {

    private TamboUiBridge() {
    }

    /**
     * Forces a full redraw. A {@link ResizeEvent} is the one event the run loop always answers with
     * a redraw, whatever the app's event handler returns.
     */
    static void repaint(Object runnerObject) {
        TuiRunner runner = (TuiRunner) runnerObject;
        if (!runner.isRunning()) {
            return;
        }
        int width = 0;
        int height = 0;
        try {
            Size size = runner.backend().size();
            width = size.width();
            height = size.height();
        } catch (Exception ignored) {
            // the size is informative only
        }
        runner.dispatch(ResizeEvent.of(width, height));
    }

    /**
     * Leaves the error screen TamboUI shows after an exception in render code, so that hot-swapping
     * the fix brings the app straight back.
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
            lastError.set(runnerObject, null);
            inError.setBoolean(runnerObject, false);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    static void quit(Object runnerObject) {
        ((TuiRunner) runnerObject).quit();
    }
}
