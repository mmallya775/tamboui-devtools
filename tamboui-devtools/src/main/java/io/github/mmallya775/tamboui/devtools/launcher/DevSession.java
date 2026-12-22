package io.github.mmallya775.tamboui.devtools.launcher;

import io.github.mmallya775.tamboui.devtools.internal.DevLog;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.DirectoryWatcher;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import io.github.mmallya775.tamboui.devtools.watch.IgnoredFiles;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The dev-mode supervisor.
 * <p>
 * Runs the application in a child JVM that inherits this process's terminal (so the TUI gets a
 * real TTY), with the hot-swap agent attached. Meanwhile it watches the source and resource
 * directories: changed sources are compiled into the classes directory and changed resources are
 * copied there, where the agent picks them up. When the app exits the supervisor decides:
 * <ul>
 *     <li>the agent asked for a restart: launch it again right away;</li>
 *     <li>exit code 0: the user quit, the session ends;</li>
 *     <li>anything else (crash): wait for the next successful change, then launch again.</li>
 * </ul>
 * While the app runs, nothing is printed to the terminal; everything goes to the session log.
 */
public final class DevSession {

    private final DevConfig config;
    private final PrintStream console;
    private final DevLog log;
    private final Semaphore relaunch = new Semaphore(0);
    private volatile boolean appRunning;
    private volatile Process process;
    private final SourceCompiler compiler;
    private final IncrementalBuild build;
    private boolean processorHintGiven;
    private StandbyJvm standby;
    private volatile List<String> lastCommand;
    private boolean resourcesChanged;
    private TerminalModes terminal;
    /** Held while starting the app and recording it in {@link #process}. */
    private final Object launching = new Object();
    /** This JVM is being stopped: no app may be started any more. */
    private volatile boolean closing;

    /**
     * @param config  session configuration
     * @param console where to print when the app is not running (normally System.err)
     */
    public DevSession(DevConfig config, PrintStream console) {
        this.config = config;
        this.console = console;
        this.log = new DevLog(config.sessionDir.resolve(SessionLayout.LOG_FILE), "dev", console, () -> !appRunning);
        this.compiler = new SourceCompiler(config);
        this.build = new IncrementalBuild(config, compiler);
    }

    /**
     * Runs the session until the app quits normally (or this thread is interrupted).
     *
     * @return the exit code of the last app run
     * @throws IOException          if the session cannot be set up
     * @throws InterruptedException if interrupted
     */
    public int run() throws IOException, InterruptedException {
        SessionLock lock;
        try {
            lock = SessionLock.acquire(config.sessionDir);
        } catch (FileSystemException e) {
            throw unusableSessionDir(e);
        }
        try (lock) {
            try {
                prepareSessionDir();
            } catch (FileSystemException e) {
                throw unusableSessionDir(e);
            }
            return runLocked();
        }
    }

    /**
     * A file system error's message is often just the file's path ("/p/target/tamboui-dev"), which
     * doesn't say what went wrong.
     */
    private IOException unusableSessionDir(FileSystemException e) {
        String reason = e instanceof AccessDeniedException
                ? "permission denied"
                : e instanceof FileAlreadyExistsException
                        ? "a file is in the way"
                        : e.getReason() != null ? e.getReason() : e.getClass().getSimpleName();
        return new IOException(
                "Cannot use the session directory " + config.sessionDir + ": " + reason + " (" + e.getFile() + ")", e);
    }

    private int runLocked() throws IOException, InterruptedException {
        Path agentJar = AgentJarLocator.locate(config.sessionDir);
        Thread killChild = new Thread(this::shutDown, "tamboui-dev-shutdown");
        terminal = TerminalModes.save();
        Runtime.getRuntime().addShutdownHook(killChild);

        List<Path> watched = new ArrayList<>();
        for (DevConfig.Module module : config.modules) {
            watched.addAll(module.sourceDirs());
            watched.addAll(module.resourceDirs());
        }
        log.info("dev session started: main=" + config.mainClass + ", watching " + watched);
        log.info("log file: " + config.sessionDir.resolve(SessionLayout.LOG_FILE));

        try (DirectoryWatcher watcher = new DirectoryWatcher(
                        "tamboui-dev-sources",
                        watched,
                        Duration.ofMillis(50),
                        this::onSourcesChanged,
                        e -> log.info("handling a change failed: " + e))
                .start()) {
            if (config.standby) {
                String conflict = StandbyJvm.conflictingOption(config.jvmArgs);
                if (conflict != null) {
                    log.info("no standby JVM for restarts: two JVMs at once can't both use " + conflict);
                } else if (!JavaRuntime.isHotSpot(config.javaExecutable)) {
                    log.info("no standby JVM for restarts: " + config.javaExecutable + " is not a HotSpot JVM");
                } else {
                    // Its news is never worth interrupting the user for: the session log only.
                    standby = new StandbyJvm(
                            config.sessionDir,
                            DevLog.fileOnly(config.sessionDir.resolve(SessionLayout.LOG_FILE), "dev"));
                }
            }
            Thread warmUp = build.warmUp();
            if (build.runsAnnotationProcessors()) {
                // Let processors load (and print any JDK warnings) before the app owns the terminal.
                warmUp.join(5_000);
            }
            int exitCode;
            while (true) {
                Files.deleteIfExists(restartMarker());
                Files.deleteIfExists(config.sessionDir.resolve(SessionLayout.AGENT_PORT_FILE));
                // Only changes made after this launch may trigger the next one; draining here (not
                // after the app exits) keeps a fix saved right as the app crashed from being lost.
                relaunch.drainPermits();
                exitCode = launch(agentJar);
                while (closing) {
                    relaunch.acquire(); // the JVM is about to end; a restart or message now would outlive it
                }
                // No agent listens there any more; a poke must not reach whatever takes the port next.
                Files.deleteIfExists(config.sessionDir.resolve(SessionLayout.AGENT_PORT_FILE));
                if (Files.exists(restartMarker())) {
                    String reason = Files.readString(restartMarker()).strip();
                    log.info("restarting app (" + reason + ")");
                    continue;
                }
                if (exitCode == 0) {
                    log.info("app exited, dev session finished");
                    break;
                }
                log.info("app exited with code " + exitCode
                        + ". Save a change to restart it, or press Ctrl+C to stop the dev session.");
                relaunch.acquire();
            }
            return exitCode;
        } finally {
            if (standby != null) {
                standby.close();
            }
            Files.deleteIfExists(config.sessionDir.resolve(SessionLayout.STATE_FILE));
            Files.deleteIfExists(config.sessionDir.resolve(SessionLayout.APP_STATE_FILE));
            try {
                Runtime.getRuntime().removeShutdownHook(killChild);
            } catch (IllegalStateException ignored) {
                // already shutting down
            }
        }
    }

    private int launch(Path agentJar) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(config.javaExecutable.toString());
        command.add("@" + writeArgFile(agentJar));
        command.add(config.mainClass);
        command.addAll(config.appArgs);

        appRunning = true;
        try {
            Process started;
            synchronized (launching) {
                if (closing) {
                    return 1;
                }
                started = standby != null ? standby.take(lastRunChangedSettings()) : null;
                if (started != null) {
                    log.info("app started (pid " + started.pid() + ") in the standby JVM");
                } else if (closing) {
                    return 1; // stopped while the standby was asked
                } else {
                    started = processBuilder(command).inheritIO().start();
                    log.info("app started (pid " + started.pid() + ")");
                }
                process = started;
            }
            lastCommand = command;
            if (standby != null) {
                standby.prepare(command, this::processBuilder, started.pid());
            }
            int exitCode = started.waitFor();
            terminal.restore(exitCode); // before anything is printed
            keepClassInitLog(started.pid());
            return exitCode;
        } finally {
            appRunning = false;
            // From here on shutDown() leaves the terminal alone: it was restored above, and doing it
            // again after a message would move the cursor back over it.
            process = null;
        }
    }

    /** Whether the last finished run reported changed JVM-wide settings (or nothing at all). */
    private boolean lastRunChangedSettings() {
        try {
            return !Files.readString(config.sessionDir.resolve(SessionLayout.CLASS_INIT_SETTINGS))
                    .strip()
                    .equals(SessionLayout.SETTINGS_UNCHANGED);
        } catch (IOException e) {
            return true;
        }
    }

    private ProcessBuilder processBuilder(List<String> command) {
        ProcessBuilder builder = new ProcessBuilder(command).directory(config.workingDir.toFile());
        builder.environment().putAll(config.environment);
        return builder;
    }

    /**
     * The finished run's class-init log becomes the one standby JVMs prepare from, until a newer run
     * is far enough along to be followed itself.
     */
    private void keepClassInitLog(long pid) {
        try {
            Path settings = config.sessionDir.resolve(SessionLayout.classInitSettings(pid));
            if (standby == null) {
                Files.deleteIfExists(settings); // the agent writes it without knowing that nobody needs it
                return;
            }
            Path runLog = config.sessionDir.resolve(SessionLayout.classInitLog(pid));
            Path keptSettings = config.sessionDir.resolve(SessionLayout.CLASS_INIT_SETTINGS);
            if (Files.exists(runLog) && Files.size(runLog) > 0) {
                Files.move(
                        runLog,
                        config.sessionDir.resolve(SessionLayout.CLASS_INIT_LOG),
                        StandardCopyOption.REPLACE_EXISTING);
                if (Files.exists(settings)) {
                    Files.move(settings, keptSettings, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(keptSettings); // unknown: standby JVMs won't initialize
                }
            }
            Files.deleteIfExists(runLog);
            Files.deleteIfExists(settings);
        } catch (IOException e) {
            // no log (the run did not get far): keep the previous one
        }
    }

    /**
     * JVM options go into an argument file so long classpaths work on every OS.
     */
    private Path writeArgFile(Path agentJar) throws IOException {
        List<String> args = new ArrayList<>();
        if (config.fastStartup) {
            args.add("-XX:TieredStopAtLevel=1");
            args.add("-Xshare:auto");
        }
        if (standby != null) {
            // Which classes the run initializes, in order: the next standby JVM prepares the same.
            args.add("-Xlog:class+init=info:file=\"" + config.sessionDir.resolve(SessionLayout.CLASS_INIT_LOG_PATTERN)
                    + "\":none:filecount=0");
        }
        args.add("-javaagent:" + agentJar + "=" + config.sessionDir);
        // Lets DevState restore values of classes edited since they were saved (see DevState).
        args.add("--add-opens=java.base/java.io=ALL-UNNAMED");
        args.add("-D" + SessionLayout.SESSION_PROPERTY + "=" + config.sessionDir);
        // Terminal libraries (JLine's FFM provider) call native code. Without this the JDK prints a
        // warning onto the terminal on every start; the mvn launcher passes the same to Maven itself.
        if (config.jvmArgs.stream().noneMatch(arg -> arg.startsWith("--enable-native-access"))) {
            args.add("--enable-native-access=ALL-UNNAMED");
        }
        args.addAll(JavaRuntime.hotSwapOptions(config.javaExecutable, config.jvmArgs));
        // JDK 26+ warns on the terminal when state restore writes a final field (JEP 500).
        args.addAll(JavaRuntime.finalFieldOptions(config.javaExecutable, config.jvmArgs));
        if (JavaRuntime.finalFieldMutationAllowed(config.javaExecutable, config.jvmArgs)) {
            args.add("-D" + SessionLayout.FINAL_FIELD_MUTATION_PROPERTY + "=true");
        }
        args.addAll(config.jvmArgs);
        args.add("-classpath");
        args.add(String.join(
                File.pathSeparator,
                config.runtimeClasspath.stream().map(Path::toString).toList()));

        StringBuilder out = new StringBuilder();
        for (String arg : args) {
            out.append('"')
                    .append(arg.replace("\\", "\\\\").replace("\"", "\\\""))
                    .append('"')
                    .append(System.lineSeparator());
        }
        // Written atomically: a standby JVM may be reading it right now.
        Path file = config.sessionDir.resolve("jvm.args");
        Path tmp = config.sessionDir.resolve("jvm.args.tmp");
        Files.writeString(tmp, out, argFileCharset(out, System.getProperty("sun.jnu.encoding")));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return file;
    }

    /**
     * The java launcher passes the bytes of an argument file on as they are, and the JVM decodes
     * them like the rest of its command line: in the platform's encoding for that (the ANSI code
     * page on Windows), not in UTF-8. Content that encoding can't hold stays UTF-8, which is right
     * on Linux and macOS and no worse elsewhere.
     */
    static Charset argFileCharset(CharSequence content, String commandLineEncoding) {
        try {
            Charset charset = Charset.forName(commandLineEncoding);
            if (charset.newEncoder().canEncode(content)) {
                return charset;
            }
        } catch (RuntimeException e) {
            // unknown or missing: UTF-8
        }
        return StandardCharsets.UTF_8;
    }

    private void prepareSessionDir() throws IOException {
        Files.createDirectories(config.sessionDir);
        for (String stale : List.of(
                SessionLayout.STATE_FILE,
                SessionLayout.APP_STATE_FILE,
                SessionLayout.RESTART_MARKER,
                SessionLayout.STATUS_FILE,
                SessionLayout.LOG_FILE)) {
            Files.deleteIfExists(config.sessionDir.resolve(stale));
        }
        try (var files = Files.list(config.sessionDir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                // Logs of runs of an earlier session; the last finished one (class-init.log) is kept.
                if (name.startsWith("class-init-")) {
                    Files.deleteIfExists(file);
                }
            }
        }
        Properties p = new Properties();
        p.setProperty(SessionLayout.KEY_CLASSES_DIRS, String.join(File.pathSeparator, watchedClassesDirs()));
        p.setProperty(SessionLayout.KEY_HOTSWAP, Boolean.toString(config.hotswap));
        p.setProperty(SessionLayout.KEY_RESTART_ON_RESOURCE_CHANGE, Boolean.toString(config.restartOnResourceChange));
        p.setProperty(SessionLayout.KEY_OVERLAY, Boolean.toString(config.overlay));
        p.setProperty(SessionLayout.KEY_RESTORE_STATE, Boolean.toString(config.restoreState));
        p.setProperty(
                SessionLayout.KEY_SUPERVISOR_PID,
                Long.toString(ProcessHandle.current().pid()));
        try (var out = Files.newOutputStream(config.sessionDir.resolve(SessionLayout.CONFIG_FILE))) {
            p.store(out, "TamboUI dev session");
        }
    }

    /**
     * The agent watches the classes directory and every other directory on the runtime classpath
     * (e.g. sibling modules), so classes rebuilt there by an IDE are hot-swapped too.
     */
    List<String> watchedClassesDirs() {
        List<String> dirs = new ArrayList<>();
        dirs.add(config.classesDir.toString());
        for (Path entry : config.runtimeClasspath) {
            if (!Files.isDirectory(entry) || entry.equals(config.classesDir)) {
                continue;
            }
            if (config.sessionDir.startsWith(entry)) {
                // The agent would take the session files (its own log) for changed resources and
                // restart the app over and over.
                log.info("not watching " + entry + " for changed classes: it holds the session directory");
                continue;
            }
            dirs.add(entry.toString());
        }
        return dirs;
    }

    // ------------------------------------------------------------------ change handling

    void onSourcesChanged(List<FileChange> changes) {
        resourcesChanged = false;
        List<Path> saved = new ArrayList<>();
        List<Path> removed = new ArrayList<>();
        boolean anyChange = false;
        for (FileChange change : changes) {
            if (IgnoredFiles.isIgnored(change.relative())) {
                continue;
            }
            if (config.allSourceDirs().contains(change.root())) {
                if (!change.hasExtension(".java")) {
                    continue;
                }
                if (change.kind() == FileChange.Kind.REMOVED) {
                    log.info("source removed: " + change.unixPath());
                    removed.add(change.path());
                } else {
                    saved.add(change.path());
                }
            } else {
                syncResource(change);
                anyChange = true;
                if (standby != null) {
                    // Its libraries may have read the old resource (a logging config, say).
                    standby.discard();
                    resourcesChanged = true;
                }
            }
        }
        if (!saved.isEmpty() || !removed.isEmpty()) {
            boolean compiled = compile(saved, removed);
            AgentPoke.poke(config.sessionDir); // swap now / show the new status now
            if (!compiled) {
                return;
            }
            anyChange = true;
        } else if (anyChange) {
            AgentPoke.poke(config.sessionDir);
        }
        if (resourcesChanged) {
            Process running = process;
            if (running != null && lastCommand != null) {
                standby.prepare(lastCommand, this::processBuilder, running.pid());
            }
        }
        if (anyChange && !appRunning) {
            relaunch.release();
        }
    }

    boolean compile(List<Path> saved, List<Path> removed) {
        long start = System.nanoTime();
        try {
            IncrementalBuild.Outcome outcome = build.build(saved, removed);
            SourceCompiler.Result result = outcome.result();
            long millis = (System.nanoTime() - start) / 1_000_000;
            if (result.success()) {
                writeStatus("OK", null, "");
                if (!outcome.compiled().isEmpty()) {
                    log.info("compiled " + names(outcome.compiled()) + " in " + millis + " ms");
                }
                if (!result.report().isBlank()) {
                    log.info(result.report());
                }
                return true;
            }
            writeStatus("ERROR", result.firstError(), result.report());
            log.info("compilation failed (" + result.firstError() + "):" + System.lineSeparator() + result.report());
            hintAtProcessors();
            return false;
        } catch (IOException | RuntimeException e) {
            writeStatus("ERROR", e.toString(), "");
            log.info("compiler crashed: " + e);
            return false;
        }
    }

    private void hintAtProcessors() {
        if (processorHintGiven) {
            return;
        }
        List<String> processors = compiler.processorsNotRun();
        if (!processors.isEmpty()) {
            processorHintGiven = true;
            log.info("note: annotation processors on the classpath are not run in dev mode " + processors
                    + ". If the error is in code they generate, add -proc:full to the DevTools plugin's"
                    + " compilerArgs (see the guide).");
        }
    }

    private void syncResource(FileChange change) {
        Path classesDir = config.modules.stream()
                .filter(m -> m.resourceDirs().contains(change.root()))
                .map(DevConfig.Module::classesDir)
                .findFirst()
                .orElse(config.classesDir);
        Path target = classesDir.resolve(change.relative());
        try {
            if (change.kind() == FileChange.Kind.REMOVED) {
                IncrementalBuild.deleteWithEmptyParents(target, classesDir);
            } else {
                Files.createDirectories(target.getParent());
                Files.copy(change.path(), target, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("resource " + change.kind().name().toLowerCase() + ": " + change.unixPath());
        } catch (IOException e) {
            log.info("could not sync resource " + change.unixPath() + ": " + e);
        }
    }

    private void writeStatus(String state, String summary, String report) {
        String text = state
                + System.lineSeparator()
                + (summary == null ? "" : summary.replace('\n', ' '))
                + System.lineSeparator()
                + report;
        // The agent reads the file at any time: it must see the old or the new status, never an
        // empty or half-written one (which hid an error badge, or showed a wrong one, for a moment).
        Path file = config.sessionDir.resolve(SessionLayout.STATUS_FILE);
        Path tmp = config.sessionDir.resolve(SessionLayout.STATUS_FILE + ".tmp");
        try {
            Files.writeString(tmp, text);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.info("could not write status: " + e);
        }
    }

    private Path restartMarker() {
        return config.sessionDir.resolve(SessionLayout.RESTART_MARKER);
    }

    /** Stops the app and the standby JVM when this JVM is being stopped, and keeps them stopped. */
    void shutDown() {
        closing = true;
        if (standby != null) {
            standby.close(); // also ends a launch waiting for the standby
        }
        Process p;
        synchronized (launching) {
            p = process;
        }
        if (p == null) {
            return;
        }
        p.destroy(); // SIGTERM: lets TamboUI's shutdown hook restore the terminal
        try {
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly().waitFor(1, TimeUnit.SECONDS);
            }
            if (!p.isAlive()) {
                terminal.restore(p.exitValue());
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
        }
    }

    private static String names(List<Path> sources) {
        return sources.stream()
                .map(p -> p.getFileName().toString())
                .sorted(Comparator.naturalOrder())
                .toList()
                .toString();
    }
}
