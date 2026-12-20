package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Carries the app's in-memory state across a restart without any code in the app.
 * <p>
 * The instrumented {@code TuiRunner.run(handler, renderer)} calls {@link #runStarting} before its
 * first frame. The handler and renderer are the roots of the app's state: lambdas and method
 * references hold the objects they use (the controller, the state object, the Toolkit app...).
 * Everything reachable from them is captured right then, as the code created it (the <i>base</i>).
 * When the agent restarts the app, a shutdown hook captures the same roots again (the
 * <i>final</i> state) and writes both to the session directory. The next run merges them into its
 * fresh objects with {@link StateMerger}, before anything is drawn.
 * <p>
 * Every failure only means "no restore": it is logged to {@code dev.log}, never shown.
 */
public final class AutoRestore {

    private static final int MAGIC = 0x54_44_53_31; // "TDS1"

    private static volatile boolean enabled;
    private static Path session;
    private static AgentLogger log = message -> {};

    /** One per {@code run} call in this JVM, in call order. */
    private static final List<Entry> ENTRIES = new ArrayList<>();

    private static List<Saved> previous;

    private record Entry(List<Object> roots, StateSnapshot base) {}

    record Saved(StateSnapshot base, StateSnapshot last) {}

    private AutoRestore() {}

    static synchronized void install(Path sessionDir, boolean on, AgentLogger logger) {
        session = sessionDir;
        log = logger;
        enabled = on;
        if (on) {
            Runtime.getRuntime().addShutdownHook(new Thread(AutoRestore::saveIfRestarting, "tamboui-dev-state"));
        }
    }

    /**
     * Called by the instrumented {@code TuiRunner.run} before its first frame.
     *
     * @param runner   the runner
     * @param handler  the app's event handler
     * @param renderer the app's renderer
     */
    public static void runStarting(Object runner, Object handler, Object renderer) {
        if (!enabled) {
            return;
        }
        synchronized (AutoRestore.class) {
            try {
                long start = System.nanoTime();
                List<Object> roots = Arrays.asList(handler, renderer);
                StateCapture now = StateCapture.capture(roots);
                int index = ENTRIES.size();
                ENTRIES.add(new Entry(roots, now.snapshot));
                List<Saved> saved = previous();
                if (index >= saved.size()) {
                    return;
                }
                Saved s = saved.get(index);
                int restored = StateMerger.merge(now, s.base(), s.last(), loaderOf(handler, renderer));
                log.info("restored " + restored + " value(s) of the previous run's state ("
                        + now.snapshot.nodes.size() + " objects, " + (System.nanoTime() - start) / 1_000_000
                        + " ms)");
            } catch (Throwable t) {
                log.info("state not restored: " + t);
            }
        }
    }

    private static ClassLoader loaderOf(Object... objects) {
        for (Object o : objects) {
            if (o != null && o.getClass().getClassLoader() != null) {
                return o.getClass().getClassLoader();
            }
        }
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : ClassLoader.getSystemClassLoader();
    }

    /** The previous run's state, read once and then deleted so it is never applied twice. */
    private static List<Saved> previous() {
        if (previous != null) {
            return previous;
        }
        previous = List.of();
        Path file = session.resolve(SessionLayout.APP_STATE_FILE);
        if (!Files.isRegularFile(file)) {
            return previous;
        }
        try {
            previous = read(file);
        } catch (IOException | RuntimeException e) {
            log.info("previous state unreadable: " + e);
        } finally {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // overwritten at the next restart anyway
            }
        }
        return previous;
    }

    /** Shutdown hook: saves the state if the agent is restarting the app (not when the user quits). */
    static void saveIfRestarting() {
        if (!enabled || !Files.exists(session.resolve(SessionLayout.RESTART_MARKER))) {
            return;
        }
        synchronized (AutoRestore.class) {
            if (ENTRIES.isEmpty()) {
                return;
            }
            try {
                long start = System.nanoTime();
                List<Saved> saved = new ArrayList<>();
                for (Entry e : ENTRIES) {
                    saved.add(new Saved(e.base(), StateCapture.capture(e.roots()).snapshot));
                }
                write(session.resolve(SessionLayout.APP_STATE_FILE), saved);
                log.info("saved app state for the restart (" + (System.nanoTime() - start) / 1_000_000 + " ms)");
            } catch (Throwable t) {
                log.info("app state not saved: " + t);
            }
        }
    }

    static void write(Path file, List<Saved> saved) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(MAGIC);
            out.writeInt(saved.size());
            for (Saved s : saved) {
                out.writeBoolean(s.base() != null);
                if (s.base() != null) {
                    s.base().write(out);
                }
                s.last().write(out);
            }
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static List<Saved> read(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("not a state file");
            }
            int count = in.readInt();
            List<Saved> saved = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                StateSnapshot base = in.readBoolean() ? StateSnapshot.read(in) : null;
                saved.add(new Saved(base, StateSnapshot.read(in)));
            }
            return saved;
        }
    }

    /** Forgets everything (tests). */
    static synchronized void reset() {
        enabled = false;
        ENTRIES.clear();
        previous = null;
    }
}
