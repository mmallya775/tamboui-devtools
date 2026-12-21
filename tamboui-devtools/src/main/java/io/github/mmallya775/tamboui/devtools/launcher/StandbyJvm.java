package io.github.mmallya775.tamboui.devtools.launcher;

import io.github.mmallya775.tamboui.devtools.internal.DevLog;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Keeps one app JVM started ahead of the next restart (see the agent's {@code Standby}): it boots,
 * prepares the classes the app needs and then waits, before the app's main class is loaded, until
 * {@link #take()} releases it. A restart then costs little more than loading the app's own classes.
 * <p>
 * The standby is started with the app's exact command line, environment and working directory,
 * plus one system property the agent removes. It inherits the terminal, so it must never write to
 * it: the first standby of a session is a probe whose output goes to a file, and if the JVM prints
 * anything there (a {@code JAVA_TOOL_OPTIONS} notice, a warning about an option), standby JVMs are
 * turned off for the session. Everything that goes wrong only means "start the app the normal way".
 */
final class StandbyJvm implements AutoCloseable {

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;

    /** How long the app's class-init log must stay quiet before its startup counts as done. */
    private static final long STARTUP_QUIET_MILLIS = 100;

    /** Starting a standby waits at most this long for the app to finish starting. */
    private static final long STARTUP_MAX_MILLIS = 2_000;

    private final Path sessionDir;
    private final DevLog log;
    private final ServerSocket server;
    private final String token;
    private volatile boolean enabled = true;
    private volatile Boolean probed;
    private Waiting waiting;
    /** The newest call of {@link #prepare} not handled yet. */
    private volatile Request pending;
    /** Whether a thread is starting a standby (it handles {@link #pending} too). */
    private boolean starting;
    /** Counts {@link #discard()} calls: a standby being started during one must not be used. */
    private int discards;
    /** Every standby process not released (yet), including those still starting. */
    private final List<Process> unreleased = new ArrayList<>();

    /** What {@link #prepare} was asked for. */
    private record Request(List<String> command, Function<List<String>, ProcessBuilder> builder, long sourcePid) {}

    /** A standby process and its connection. */
    private static final class Waiting {
        final Process process;
        final Socket socket;
        /** Whether it ran static initializers ahead of time. */
        volatile boolean initialized;
        /** "go" once released and running the app, "refused ..." or null (gone) otherwise. */
        final java.util.concurrent.CompletableFuture<String> outcome = new java.util.concurrent.CompletableFuture<>();

        Waiting(Process process, Socket socket) {
            this.process = process;
            this.socket = socket;
        }
    }

    StandbyJvm(Path sessionDir, DevLog log) throws IOException {
        this.sessionDir = sessionDir;
        this.log = log;
        this.server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        byte[] secret = new byte[16];
        new SecureRandom().nextBytes(secret);
        this.token = HexFormat.of().formatHex(secret);
    }

    /**
     * JVM options that a second JVM running next to the app (the standby) would clash with: a fixed
     * debug or management port, other agents (they may open ports or files at startup), log and
     * recording files.
     *
     * @return the first such option, or null
     */
    static String conflictingOption(List<String> jvmArgs) {
        for (String arg : jvmArgs) {
            if (arg.startsWith("-agentlib:")
                    || arg.startsWith("-agentpath:")
                    || arg.startsWith("-javaagent:")
                    || arg.startsWith("-Xrunjdwp")
                    || arg.startsWith("-Xdebug")
                    || arg.startsWith("-Xloggc")
                    || (arg.startsWith("-Xlog") && arg.contains("file="))
                    || arg.contains("StartFlightRecording")
                    || arg.startsWith("-Dcom.sun.management.jmxremote")) {
                return arg;
            }
        }
        return null;
    }

    /**
     * Starts the next standby in the background, unless one is waiting already. While one is being
     * started, only the newest call is remembered.
     *
     * @param command   the app's command line (java, its options, main class, arguments)
     * @param builder   makes a process builder for a command, with the app's directory and environment
     * @param sourcePid the running app, whose class-init log the standby follows
     */
    void prepare(List<String> command, Function<List<String>, ProcessBuilder> builder, long sourcePid) {
        if (!enabled) {
            return;
        }
        synchronized (this) {
            if (waiting != null && waiting.process.isAlive()) {
                return;
            }
            pending = new Request(command, builder, sourcePid);
            if (starting) {
                return; // picked up once the standby being started is there
            }
            starting = true;
        }
        Thread.ofPlatform().daemon().name("tamboui-dev-standby").start(this::startPending);
    }

    /**
     * Starts the standby asked for last. One at a time: restarts and resource changes can come
     * faster than a standby starts, and JVMs starting side by side would not only pile up, they
     * could also be taken for each other when they connect.
     */
    private void startPending() {
        try {
            while (true) {
                Request request;
                int discardsBefore;
                synchronized (this) {
                    request = pending;
                    pending = null;
                    if (request == null || !enabled || (waiting != null && waiting.process.isAlive())) {
                        starting = false;
                        return;
                    }
                    discardsBefore = discards;
                }
                awaitStartup(request.sourcePid);
                if (pending != null) {
                    continue; // the app was restarted meanwhile: follow the new run
                }
                if (probed == null && !probe(request.command, request.builder)) {
                    return; // turned off
                }
                Waiting next = start(request.command, request.builder, request.sourcePid, false);
                if (next == null) {
                    return; // turned off
                }
                boolean usable;
                Waiting dead = null;
                synchronized (this) {
                    usable = enabled && discards == discardsBefore;
                    if (usable) {
                        dead = waiting;
                        waiting = next;
                    }
                }
                if (dead != null) {
                    discard(dead);
                }
                if (!usable) {
                    discard(next);
                    continue;
                }
                log.info("standby JVM started (pid " + next.process.pid() + ")");
                watch(next);
            }
        } catch (IOException | RuntimeException | Error e) {
            // Leaving with "starting" still set is only right when standbys are off for good.
            disable("could not start a standby JVM: " + e);
        }
    }

    /**
     * Waits until the app has started up (its class-init log has been quiet for a moment), so that
     * starting another JVM doesn't slow the app's own start down.
     */
    private void awaitStartup(long pid) {
        Path classInitLog = sessionDir.resolve(SessionLayout.classInitLog(pid));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_MAX_MILLIS);
        long lastSize = -1;
        long quietSince = System.nanoTime();
        while (System.nanoTime() < deadline && enabled && pending == null) {
            long size;
            try {
                size = Files.size(classInitLog);
            } catch (IOException e) {
                size = -1;
            }
            if (size != lastSize) {
                lastSize = size;
                quietSince = System.nanoTime();
            } else if (size > 0
                    && System.nanoTime() - quietSince > TimeUnit.MILLISECONDS.toNanos(STARTUP_QUIET_MILLIS)) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Releases the waiting standby to run the app.
     *
     * @return the app process, or null if there is no usable standby (start the app normally)
     */
    synchronized Process take(boolean settingsChanged) {
        Waiting w = waiting;
        waiting = null;
        if (w == null) {
            return null;
        }
        if (settingsChanged && w.initialized) {
            // The run it prepared from changed JVM-wide settings after it was followed: static
            // initializers run ahead of time may not have seen them.
            discard(w);
            log.info("standby JVM not used: the app changed JVM-wide settings since it was prepared");
            return null;
        }
        if (!w.process.isAlive()) {
            discard(w); // its connection and files
            return null;
        }
        String outcome;
        try {
            w.socket.getOutputStream().write('G');
            w.socket.getOutputStream().flush();
            // It answers once its current class is prepared: a few milliseconds, longer on a busy
            // machine. No time limit: once it has the release it may already run the app, and
            // starting another app next to it would put two apps on the terminal. Only a refusal
            // or its end (the connection closes) means "start the app the normal way".
            outcome = null;
            while (enabled) {
                try {
                    outcome = w.outcome.get(100, TimeUnit.MILLISECONDS);
                    break;
                } catch (java.util.concurrent.TimeoutException e) {
                    // still preparing its current class; the session closing ends the wait
                }
            }
        } catch (IOException | java.util.concurrent.ExecutionException e) {
            outcome = null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = null;
        }
        if (!"go".equals(outcome)) {
            log.info("standby JVM could not take over: " + (outcome == null ? "no answer" : outcome));
            discard(w);
            return null;
        }
        close(w.socket);
        synchronized (unreleased) {
            unreleased.remove(w.process); // the app now: stopped like any app run
        }
        return w.process;
    }

    /**
     * Throws the standby away, waiting or still starting, e.g. because a resource it may have read
     * changed.
     */
    synchronized void discard() {
        discards++;
        if (waiting != null) {
            discard(waiting);
            waiting = null;
        }
    }

    @Override
    public void close() {
        enabled = false;
        discard();
        close(server);
        // Standby JVMs still starting up: they would halt by themselves once they can't connect,
        // but the session must not end with a JVM of its own still around.
        List<Process> starting;
        synchronized (unreleased) {
            starting = new ArrayList<>(unreleased);
        }
        for (Process p : starting) {
            p.destroyForcibly();
        }
        for (Process p : starting) {
            try {
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void disable(String reason) {
        if (enabled) {
            enabled = false;
            log.info("standby JVM turned off for this session: " + reason);
        }
        discard();
    }

    /**
     * Starts a standby whose output goes to a file and checks that it prints nothing up to the
     * point where it waits for its release.
     */
    private boolean probe(List<String> command, Function<List<String>, ProcessBuilder> builder) throws IOException {
        Waiting probe = start(command, builder, -1, true);
        try {
            if (probe == null) {
                return false;
            }
            Path output = sessionDir.resolve(SessionLayout.STANDBY_PROBE_OUTPUT);
            String printed = Files.exists(output) ? Files.readString(output, StandardCharsets.UTF_8) : "";
            if (!printed.isEmpty()) {
                disable("the JVM prints at startup, which would show over the app: "
                        + printed.lines().findFirst().orElse(""));
                return false;
            }
            probed = true;
            return true;
        } finally {
            if (probe != null) {
                discard(probe);
            }
        }
    }

    /** Starts a standby and waits for it to connect, and for a probe to get ready. */
    private Waiting start(
            List<String> command, Function<List<String>, ProcessBuilder> builder, long sourcePid, boolean probe)
            throws IOException {
        List<String> withSpec = new ArrayList<>(command);
        withSpec.add(
                1,
                "-D" + SessionLayout.STANDBY_PROPERTY + "=" + server.getLocalPort() + ":" + token + ":" + sourcePid
                        + (probe ? ":probe" : ""));
        ProcessBuilder pb = builder.apply(withSpec);
        if (probe) {
            Path output = sessionDir.resolve(SessionLayout.STANDBY_PROBE_OUTPUT);
            Files.deleteIfExists(output);
            pb.redirectInput(ProcessBuilder.Redirect.from(new File(DevConfig.isWindows() ? "NUL" : "/dev/null")))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile());
        } else {
            pb.inheritIO();
        }
        Process process;
        synchronized (unreleased) {
            if (!enabled) {
                return null;
            }
            process = pb.start();
            unreleased.add(process);
        }
        process.onExit().thenRun(() -> {
            synchronized (unreleased) {
                unreleased.remove(process);
            }
        });
        Socket socket = accept(process);
        if (socket == null) {
            process.destroyForcibly();
            disable("a standby JVM did not connect");
            return null;
        }
        Waiting w = new Waiting(process, socket);
        if (probe) {
            String status = readLine(socket, CONNECT_TIMEOUT_MILLIS);
            if (status == null || !status.startsWith("ready")) {
                discard(w);
                disable("the probe standby JVM " + (status == null ? "did not get ready" : status));
                return null;
            }
        }
        return w;
    }

    /** Accepts the connection of {@code process}, checking the token. */
    private Socket accept(Process process) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MILLIS);
        synchronized (server) {
            while (System.nanoTime() < deadline && process.isAlive()) {
                server.setSoTimeout(200);
                Socket socket;
                try {
                    socket = server.accept();
                } catch (SocketTimeoutException e) {
                    continue;
                }
                if (token.equals(readLine(socket, 2_000))) {
                    return socket;
                }
                close(socket); // a stray connection or a standby given up on earlier
            }
        }
        return null;
    }

    /** Reads what the standby reports until it runs the app, refuses or is gone. */
    private void watch(Waiting w) {
        Thread.ofPlatform().daemon().name("tamboui-dev-standby-watch").start(() -> {
            String status;
            do {
                status = readLine(w.socket, 0);
                if ("ready initialized".equals(status)) {
                    w.initialized = true;
                }
            } while (status != null && status.startsWith("ready"));
            w.outcome.complete(status);
            if (status != null && status.startsWith("refused")) {
                log.info("standby JVM " + status);
                synchronized (this) {
                    if (waiting == w) {
                        waiting = null;
                    }
                }
                discard(w);
                disable("it could not prepare the app safely");
            }
        });
    }

    private static String readLine(Socket socket, int timeoutMillis) {
        try {
            socket.setSoTimeout(timeoutMillis);
            // Unbuffered: the reader must not swallow bytes meant for a later read.
            StringBuilder line = new StringBuilder();
            var in = socket.getInputStream();
            int c;
            while ((c = in.read()) >= 0 && c != '\n') {
                line.append((char) c);
            }
            return c < 0 && line.isEmpty() ? null : line.toString();
        } catch (IOException e) {
            return null;
        }
    }

    private void discard(Waiting w) {
        close(w.socket); // the standby halts at once when its connection closes
        try {
            if (!w.process.waitFor(1, TimeUnit.SECONDS)) {
                w.process.destroyForcibly();
                w.process.waitFor(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            w.process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        try {
            Files.deleteIfExists(sessionDir.resolve(SessionLayout.classInitLog(w.process.pid())));
            Files.deleteIfExists(sessionDir.resolve(SessionLayout.classInitSettings(w.process.pid())));
        } catch (IOException ignored) {
            // removed with the next session's leftovers
        }
    }

    private static void close(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }
}
