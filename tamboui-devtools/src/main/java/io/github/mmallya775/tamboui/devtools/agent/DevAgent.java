package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.DevState;
import io.github.mmallya775.tamboui.devtools.internal.DevLog;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.DirectoryWatcher;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Java agent loaded into the application JVM by the dev supervisor
 * ({@code -javaagent:tamboui-devtools.jar=<session dir>}).
 * <p>
 * It watches the compiled-class directories. Changed classes are hot-swapped and the UI is
 * repainted, keeping all in-memory state. When a change cannot be swapped (or a resource changed),
 * it asks the supervisor for a restart: it drops a marker file, quits the running {@code TuiRunner}s
 * so the terminal is restored normally, and exits; {@link DevState} values are saved on the way out.
 */
public final class DevAgent {

    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static final AtomicBoolean RESTARTING = new AtomicBoolean();

    /** Less than the supervisor waits for the answer to a poke (5 s). */
    private static final long HALF_WRITTEN_WAIT_NANOS = 2_000_000_000L;

    /** How long the app's shutdown hooks may take (the supervisor waits as long when it stops the app). */
    private static final long EXIT_MAX_MILLIS = 3_000;

    /**
     * Exit code of an app that had to be ended: the one of a killed process (128 + SIGKILL), so that
     * the supervisor puts back the terminal, which the app may not have done.
     */
    private static final int KILLED = 137;

    private static AgentConfig config;
    private static AgentLogger log = message -> {};
    private static HotSwapper swapper;
    private static UiHooks ui = UiHooks.NONE;

    private DevAgent() {}

    /**
     * Agent entry point.
     *
     * @param args the session directory
     * @param inst instrumentation
     */
    public static void premain(String args, Instrumentation inst) {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        Path session = args != null && !args.isBlank() ? Path.of(args) : SessionLayout.currentSession();
        if (session == null) {
            System.err.println("[tamboui-devtools] agent loaded without a session directory; disabled");
            return;
        }
        if (System.getProperty(SessionLayout.SESSION_PROPERTY) == null) {
            System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        }
        DevLog fileLog = DevLog.fileOnly(session.resolve(SessionLayout.LOG_FILE), "agent");
        log = fileLog::info;
        try {
            config = AgentConfig.load(session);
        } catch (IOException e) {
            log.info("cannot read session config, agent disabled: " + e);
            return;
        }
        // Before anything can load TuiRunner: a standby JVM initializes it ahead of time.
        inst.addTransformer(new TuiRunnerTransformer(log));
        String standby = System.getProperty(SessionLayout.STANDBY_PROPERTY);
        if (standby != null) {
            Standby.await(standby, config, inst, log); // returns once this JVM is to run the app
        }
        exitWithSupervisor();
        // The callback runs inside class loading (a transformer): restart from another thread.
        StructuralSwap structural = new StructuralSwap(
                config.classesDirs(),
                log,
                reason -> Thread.ofPlatform()
                        .daemon()
                        .name("tamboui-dev-restart-request")
                        .start(() -> requestRestart(reason)));
        inst.addTransformer(structural);
        swapper = new HotSwapper(inst, structural, log);
        FinalFields.setLogger(log);
        LinkageProblems.setLogger(log);
        AutoRestore.install(session, config.restoreState(), log);
        RunnerRegistry.onRegister(DevAgent::runnerStarted);

        DirectoryWatcher watcher;
        try {
            watcher = new DirectoryWatcher(
                            "tamboui-dev-classes",
                            config.classesDirs(),
                            Duration.ofMillis(250),
                            DevAgent::onClassesChanged,
                            t -> log.info("handling changed classes failed: " + t))
                    .start();
        } catch (IOException e) {
            log.info("cannot watch " + config.classesDirs() + ": " + e);
            return;
        }
        java.net.ServerSocket pokeServer = PokeServer.start(
                session,
                () -> {
                    ui.refreshStatus();
                    watcher.scanNow();
                },
                log);
        // A thread blocked in native I/O (the watch service poll, accept) makes JVM exit take
        // ~300 ms longer; closing them first keeps quitting and restarting the app fast.
        Runtime.getRuntime()
                .addShutdownHook(new Thread(
                        () -> {
                            if (RESTARTING.get()) {
                                haltIfShutdownHangs();
                            }
                            watcher.close();
                            if (pokeServer != null) {
                                try {
                                    pokeServer.close();
                                } catch (IOException ignored) {
                                    // exiting anyway
                                }
                            }
                        },
                        "tamboui-dev-agent-shutdown"));
        Standby.recordSettings(session, log);
        log.info("agent ready (hotswap=" + config.hotswap() + ", pid="
                + ProcessHandle.current().pid() + ")");
    }

    /**
     * Ends the app when the supervisor that started it dies without stopping it (kill -9, a
     * forced stop in an IDE). Otherwise the app lives on in the background, holding the terminal
     * in raw mode while the shell reads from it too. System.exit runs the shutdown hooks, which
     * restore the terminal.
     */
    private static void exitWithSupervisor() {
        // Set up on its own thread: loading the process API in premain would delay every start.
        Thread thread = new Thread(
                () -> supervisor()
                        .ifPresentOrElse(
                                process -> process.onExit().thenRun(DevAgent::supervisorExited),
                                DevAgent::supervisorExited),
                "tamboui-dev-parent-watch");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The supervisor's process, or empty if it is gone. Not simply the parent: when the supervisor
     * dies while this JVM boots, the parent is already another process, one that never exits.
     */
    private static Optional<ProcessHandle> supervisor() {
        return config.supervisorPid() > 0
                ? ProcessHandle.of(config.supervisorPid())
                : ProcessHandle.current().parent();
    }

    private static void supervisorExited() {
        log.info("supervisor exited, stopping the app");
        haltIfShutdownHangs();
        System.exit(1);
    }

    /**
     * Ends the app if it is still shutting down after {@link #EXIT_MAX_MILLIS}. For the cases where
     * the supervisor doesn't kill an app that hangs in a shutdown hook: it is gone itself, or it
     * waits for the app to exit so that it can start it again.
     */
    private static void haltIfShutdownHangs() {
        Thread halt = new Thread(
                () -> {
                    try {
                        Thread.sleep(EXIT_MAX_MILLIS);
                    } catch (InterruptedException ignored) {
                        // end now
                    }
                    log.info("the app hangs in shutdown, ending it");
                    Runtime.getRuntime().halt(KILLED);
                },
                "tamboui-dev-halt");
        halt.setDaemon(true);
        halt.start();
    }

    static void runnerStarted(Object runner) {
        log.info("TuiRunner started");
        Standby.checkSettings(config.session(), log);
        if (config.overlay()) {
            ui = UiHooks.install(runner, config, log, ui);
        }
    }

    static void onClassesChanged(List<FileChange> changes) {
        if (RESTARTING.get()) {
            return;
        }
        List<FileChange> classes = new ArrayList<>();
        List<FileChange> resources = new ArrayList<>();
        for (FileChange c : changes) {
            (c.hasExtension(".class") ? classes : resources).add(c);
        }
        // Before anything that may restart: the new JVM would load the broken class.
        leaveOutHalfWritten(classes);
        if (!resources.isEmpty() && config.restartOnResourceChange()) {
            requestRestart("resources changed: " + describe(resources));
            return;
        }
        if (classes.isEmpty()) {
            return;
        }
        if (!config.hotswap()) {
            requestRestart("classes changed (hot swap disabled)");
            return;
        }
        switch (swapper.swap(classes)) {
            case HotSwapper.Result.NothingToDo n ->
                log.info("compiled classes not loaded yet, nothing to swap: " + describe(classes));
            case HotSwapper.Result.Swapped s -> {
                log.info("hot-swapped " + s.classNames().size() + " class(es): " + s.classNames());
                boolean recovered = false;
                for (Object runner : RunnerRegistry.runners()) {
                    try {
                        recovered |= TamboUiBridge.clearErrorState(runner);
                    } catch (Throwable t) { // the bridge itself may not link against this TamboUI
                        log.info("leaving the error screen failed: " + t);
                    }
                }
                ui.notifySwap(s.classNames().size(), recovered);
                repaintAll();
            }
            case HotSwapper.Result.NeedsRestart r -> requestRestart(r.reason());
        }
    }

    /**
     * Waits a moment for class files that are still being written (an IDE or build writes them in
     * place), then leaves out those that still aren't complete. No edit gets lost: writing the rest
     * is a change of its own, reported by the watcher.
     */
    private static void leaveOutHalfWritten(List<FileChange> classes) {
        long deadline = System.nanoTime() + HALF_WRITTEN_WAIT_NANOS;
        for (FileChange c : List.copyOf(classes)) {
            while (isHalfWritten(c)) {
                if (System.nanoTime() >= deadline) {
                    log.info("class file is incomplete, waiting for the rest: " + c.unixPath());
                    classes.remove(c);
                    break;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // the watcher is closing
                    return;
                }
            }
        }
    }

    private static boolean isHalfWritten(FileChange c) {
        try {
            return c.kind() != FileChange.Kind.REMOVED && ClassFiles.isTruncated(Files.readAllBytes(c.path()));
        } catch (IOException e) {
            return false; // deleted meanwhile, or unreadable: the swap deals with it
        }
    }

    static void repaintAll() {
        for (Object runner : RunnerRegistry.runners()) {
            try {
                TamboUiBridge.repaint(runner);
            } catch (Throwable t) {
                log.info("repaint failed: " + t);
            }
        }
    }

    /**
     * Restarts the application through the supervisor.
     *
     * @param reason logged reason
     */
    static void requestRestart(String reason) {
        if (!RESTARTING.compareAndSet(false, true)) {
            return;
        }
        log.info("restarting: " + reason);
        Standby.checkSettings(config.session(), log);
        try {
            Files.writeString(config.session().resolve(SessionLayout.RESTART_MARKER), reason);
        } catch (IOException e) {
            log.info("could not write restart marker: " + e);
        }
        List<Object> runners = RunnerRegistry.runners();
        for (Object runner : runners) {
            try {
                TamboUiBridge.quit(runner);
            } catch (Throwable t) {
                log.info("quit failed: " + t);
            }
        }
        // Give the app a moment to leave its run loop and restore the terminal itself; then make
        // sure the JVM goes away even if non-daemon threads keep it alive. Shutdown hooks (TamboUI's
        // terminal cleanup, DevState) run either way.
        Thread exit = new Thread(
                () -> {
                    try {
                        Thread.sleep(runners.isEmpty() ? 0 : 1_500);
                    } catch (InterruptedException ignored) {
                        // exit now
                    }
                    System.exit(0);
                },
                "tamboui-dev-restart");
        exit.setDaemon(true);
        exit.start();
    }

    private static String describe(List<FileChange> changes) {
        List<String> names = changes.stream().limit(5).map(FileChange::unixPath).toList();
        return changes.size() > 5 ? names + " and " + (changes.size() - 5) + " more" : names.toString();
    }
}
