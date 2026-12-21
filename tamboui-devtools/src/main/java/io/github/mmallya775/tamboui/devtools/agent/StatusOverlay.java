package io.github.mmallya775.tamboui.devtools.agent;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.tui.PostRenderProcessor;
import dev.tamboui.tui.TuiRunner;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Draws a one-line badge in the bottom-right corner of the app, after the app's own rendering:
 * a short-lived "reloaded" note after each hot swap and a persistent compile error while the
 * sources do not compile. It reads the compile status the supervisor publishes in the session dir.
 */
final class StatusOverlay implements PostRenderProcessor, UiHooks {

    private static final long SWAP_BADGE_MILLIS = 2_000;
    private static final Style OK = Style.EMPTY.fg(Color.BLACK).bg(Color.GREEN).bold();
    private static final Style ERROR = Style.EMPTY.fg(Color.WHITE).bg(Color.RED).bold();

    private static StatusOverlay instance;

    private final Path statusFile;
    private final ScheduledExecutorService timer;
    private volatile String swapText;
    private volatile long swapUntil;
    private volatile String errorText;
    private volatile boolean broken;
    private String statusText;

    private StatusOverlay(Path statusFile) {
        this.statusFile = statusFile;
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tamboui-dev-overlay");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(this::pollStatus, 0, 300, TimeUnit.MILLISECONDS);
    }

    static StatusOverlay forTesting(Path statusFile) {
        return new StatusOverlay(statusFile);
    }

    Path statusFileForTesting() {
        return statusFile;
    }

    static synchronized UiHooks install(Object runnerObject, AgentConfig config, AgentLogger log) throws Exception {
        if (instance == null) {
            instance = new StatusOverlay(config.session().resolve(SessionLayout.STATUS_FILE));
        }
        addProcessor((TuiRunner) runnerObject, instance);
        return instance;
    }

    /**
     * TuiRunner copies its post-render processors from the config into a private final field, an
     * unmodifiable list that the instrumented constructor replaces with a modifiable one. Append to
     * it; if it is immutable anyway, replace it where writing final fields is allowed.
     */
    @SuppressWarnings("unchecked")
    private static void addProcessor(TuiRunner runner, PostRenderProcessor processor) throws Exception {
        Field field = TuiRunner.class.getDeclaredField("postRenderProcessors");
        field.setAccessible(true);
        List<PostRenderProcessor> processors = (List<PostRenderProcessor>) field.get(runner);
        if (processors != null && processors.contains(processor)) {
            return;
        }
        try {
            processors.add(processor);
        } catch (UnsupportedOperationException | NullPointerException e) {
            // Normally not reached: the instrumented constructor makes the list modifiable.
            if (!FinalFields.mayWrite(field)) {
                throw new IllegalStateException("the runner's post-render processors can't be changed", e);
            }
            List<PostRenderProcessor> copy = new ArrayList<>(processors == null ? List.of() : processors);
            copy.add(processor);
            field.set(runner, copy);
        }
    }

    @Override
    public void notifySwap(int classCount, boolean recoveredFromError) {
        swapText = recoveredFromError
                ? " ⟳ fix reloaded "
                : " ⟳ reloaded " + classCount + (classCount == 1 ? " class " : " classes ");
        swapUntil = System.currentTimeMillis() + SWAP_BADGE_MILLIS;
        // Repaint once more when the badge expires, so it disappears.
        timer.schedule(DevAgent::repaintAll, SWAP_BADGE_MILLIS + 50, TimeUnit.MILLISECONDS);
    }

    /** Runs on the app's render thread: nothing may be thrown from here into TamboUI. */
    @Override
    public void process(Frame frame) {
        if (broken) {
            return;
        }
        try {
            String error = errorText;
            if (error != null) {
                draw(frame, error, ERROR);
            } else if (swapText != null && System.currentTimeMillis() < swapUntil) {
                draw(frame, swapText, OK);
            }
        } catch (LinkageError | RuntimeException e) {
            broken = true;
            LinkageProblems.report("status badge", e);
        }
    }

    private static void draw(Frame frame, String text, Style style) {
        Rect area = frame.area();
        if (area.width() < 4 || area.height() < 1) {
            return;
        }
        String shown = text.length() > area.width() ? text.substring(0, area.width() - 1) + "…" : text;
        int x = area.x() + area.width() - shown.length();
        int y = area.y() + area.height() - 1;
        Buffer buffer = frame.buffer();
        buffer.setString(x, y, shown, style);
    }

    @Override
    public void refreshStatus() {
        pollStatus();
    }

    synchronized void pollStatus() {
        try {
            // Compare contents, not timestamps: an error and its fix can be written within the
            // timestamp granularity of the file system (1-2 s on some), which hid the fix.
            String text = Files.isRegularFile(statusFile) ? Files.readString(statusFile) : "";
            if (text.equals(statusText)) {
                return;
            }
            statusText = text;
            String newError = null;
            List<String> lines = text.lines().toList();
            if (!lines.isEmpty() && lines.getFirst().equals("ERROR")) {
                String detail =
                        lines.size() > 1 && !lines.get(1).isBlank() ? lines.get(1) : "see " + SessionLayout.LOG_FILE;
                newError = " ✗ compile error: " + detail + " ";
            }
            if (!java.util.Objects.equals(newError, errorText)) {
                errorText = newError;
                DevAgent.repaintAll();
            }
        } catch (IOException | RuntimeException e) {
            // try again on the next tick
        }
    }
}
