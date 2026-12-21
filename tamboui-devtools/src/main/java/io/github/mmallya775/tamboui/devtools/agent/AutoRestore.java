package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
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
 * When the agent restarts the app, the same roots are captured again (the <i>last</i> state) as the
 * run loop returns ({@link #runEnded}), before the app or its framework tidies up (the Toolkit clears
 * its runner field then), or by a shutdown hook for runs still going. Both go to the session directory. The next run merges them into its
 * fresh objects with {@link StateMerger}, before anything is drawn.
 * <p>
 * Every failure only means "no restore": it is logged to {@code dev.log}, never shown.
 */
public final class AutoRestore {

    /** File format version: a file of another version is ignored. */
    private static final int MAGIC = 0x54_44_53_33; // "TDS3"

    /**
     * Time one capture may take. The capture before the first frame delays the app's start, and the
     * one in the shutdown hook delays the restart, so a state that takes longer (a huge list, a big
     * array) is not kept at all.
     */
    static final long DEFAULT_BUDGET_NANOS = 250_000_000L;

    /**
     * Run calls whose state is kept. An app that calls {@code run} again and again (a dialog, a menu
     * loop) would otherwise keep the objects of every closed screen alive and save them all at a
     * restart; the next run starts at its first call again, so only the first ones matter.
     */
    static final int MAX_RUNS = 16;

    static volatile long captureBudgetNanos = DEFAULT_BUDGET_NANOS;

    private static volatile boolean enabled;
    private static Path session;
    private static AgentLogger log = message -> {};

    /** One per {@code run} call in this JVM, in call order. */
    private static final List<Entry> ENTRIES = new ArrayList<>();

    /** The previous run's state per run call; null elements were restored and are no longer needed. */
    private static List<Saved> previous;

    private static boolean tooManyRunsLogged;

    /**
     * A run call. When its state could not be captured {@code base} is null, and it only keeps the
     * position of the call.
     */
    private static final class Entry {
        /** Weak: only compared with, and a closed runner would keep its terminal and buffers. */
        final WeakReference<Object> runner;

        final List<Object> roots;
        final StateSnapshot base;
        /** The objects captured in {@link #base}, so the last state can be matched with it by identity. */
        final StateCapture.Identities identities;
        /** Set once the run loop has returned during a restart; {@link #last} is then final. */
        boolean ended;

        StateSnapshot last;

        Entry(Object runner, List<Object> roots, StateCapture base) {
            this.runner = new WeakReference<>(runner);
            this.roots = base == null ? List.of() : roots;
            this.base = base == null ? null : base.snapshot;
            this.identities = base == null ? null : base.identities();
        }
    }

    /** What is saved per run call; {@code last} is null when its state was not kept. */
    record Saved(StateSnapshot base, StateSnapshot last) {}

    private AutoRestore() {}

    static void install(Path sessionDir, boolean on, AgentLogger logger) {
        install(sessionDir, on, logger, true);
    }

    static synchronized void install(Path sessionDir, boolean on, AgentLogger logger, boolean shutdownHook) {
        session = sessionDir;
        log = logger;
        enabled = on;
        if (on && shutdownHook) {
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
                int index = ENTRIES.size();
                if (index >= MAX_RUNS) {
                    if (!tooManyRunsLogged) {
                        tooManyRunsLogged = true;
                        log.info("the app has called run() more than " + MAX_RUNS
                                + " times: the state of further calls is not kept across restarts");
                    }
                    return;
                }
                StateCapture now;
                try {
                    now = StateCapture.capture(roots, captureBudgetNanos);
                } catch (Throwable t) {
                    // Too large, or an error in the app's own code (a collection's iterator...). Keep the
                    // run calls aligned with the next run's, but never capture this one again.
                    ENTRIES.add(new Entry(runner, roots, null));
                    log.info(t instanceof IllegalStateException e ? tooLarge(e) : "app state not captured: " + t);
                    return;
                }
                ENTRIES.add(new Entry(runner, roots, now));
                List<Saved> saved = previous();
                // Taken out: the two snapshots are several times as large as the app's state itself.
                Saved s = index < saved.size() ? saved.set(index, null) : null;
                if (s == null || s.last() == null) {
                    return;
                }
                int restored = StateMerger.merge(now, s.base(), s.last(), loaderOf(handler, renderer));
                log.info("restored " + restored + " value(s) of the previous run's state ("
                        + now.snapshot.nodes.size() + " objects, " + (System.nanoTime() - start) / 1_000_000
                        + " ms)");
            } catch (Throwable t) {
                log.info("state not restored: " + t);
            }
        }
    }

    private static String tooLarge(IllegalStateException e) {
        return "app state not kept across restarts: " + e.getMessage()
                + "; mark fields holding large data transient to leave them out";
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

    /**
     * Called by the instrumented {@code TuiRunner.run} when it returns. During a restart this is the
     * moment the app's state is final: after it the app's own code may clear fields while closing down
     * (the Toolkit's {@code ToolkitApp} sets its runner to null), and restoring that would break the
     * next run.
     *
     * @param runner the runner whose run loop ended
     */
    public static void runEnded(Object runner) {
        if (!enabled || !Files.exists(session.resolve(SessionLayout.RESTART_MARKER))) {
            return;
        }
        synchronized (AutoRestore.class) {
            for (int i = ENTRIES.size() - 1; i >= 0; i--) {
                Entry e = ENTRIES.get(i);
                if (e.runner.refersTo(runner) && !e.ended) {
                    e.ended = true;
                    e.last = captureLast(e);
                    return;
                }
            }
        }
    }

    private static StateSnapshot captureLast(Entry e) {
        if (e.base == null) {
            return null;
        }
        try {
            return StateCapture.capture(e.roots, captureBudgetNanos, e.identities).snapshot;
        } catch (IllegalStateException tooLarge) {
            log.info(tooLarge(tooLarge));
        } catch (Throwable t) {
            log.info("app state not captured: " + t);
        }
        return null;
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
                    saved.add(new Saved(e.base, e.ended ? e.last : captureLast(e)));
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
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(MAGIC);
                out.writeInt(saved.size());
                for (Saved s : saved) {
                    out.writeBoolean(s.base() != null);
                    if (s.base() != null) {
                        s.base().write(out);
                    }
                    out.writeBoolean(s.last() != null);
                    if (s.last() != null) {
                        s.last().write(out);
                    }
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp); // only there when it failed, e.g. on a full disk
        }
    }

    static List<Saved> read(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("not a state file of this DevTools version");
            }
            int count = in.readInt();
            List<Saved> saved = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                StateSnapshot base = in.readBoolean() ? StateSnapshot.read(in) : null;
                StateSnapshot last = in.readBoolean() ? StateSnapshot.read(in) : null;
                saved.add(new Saved(base, last));
            }
            return saved;
        }
    }

    /** Forgets everything (tests). */
    static synchronized void reset() {
        enabled = false;
        ENTRIES.clear();
        previous = null;
        tooManyRunsLogged = false;
    }
}
