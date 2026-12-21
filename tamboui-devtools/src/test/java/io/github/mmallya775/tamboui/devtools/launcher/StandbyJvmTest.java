package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.DevLog;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.File;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The supervisor's side of standby JVMs, with a small stand-in for the agent's side. */
class StandbyJvmTest {

    /** Connects like the agent's {@code Standby}, slowly enough for starts to overlap. */
    static final class FakeStandby {
        public static void main(String[] args) throws Exception {
            String[] spec = System.getProperty(SessionLayout.STANDBY_PROPERTY).split(":", 4);
            boolean probe = spec.length > 3;
            if (!probe) {
                Files.createFile(
                        Path.of(args[0], Long.toString(ProcessHandle.current().pid())));
                Thread.sleep(300);
            }
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(spec[0]))) {
                socket.getOutputStream().write((spec[1] + "\nready\n").getBytes(StandardCharsets.UTF_8));
                if (args.length > 1) {
                    Thread.sleep(60_000); // hangs: neither answers nor notices a closed connection
                }
                if (socket.getInputStream().read() != 'G') {
                    Runtime.getRuntime().halt(0);
                }
                socket.getOutputStream().write("go\n".getBytes(StandardCharsets.UTF_8));
            }
            Thread.sleep(60_000); // "the app"
        }
    }

    @TempDir
    Path dir;

    private Path started;
    private StandbyJvm standby;
    private Process app;

    @BeforeEach
    void setUp() throws Exception {
        started = Files.createDirectory(dir.resolve("started"));
        Path log = dir.resolve(SessionLayout.classInitLog(1));
        Files.writeString(log, "up\n"); // the running app, long done starting
        standby = new StandbyJvm(dir, DevLog.fileOnly(dir.resolve(SessionLayout.LOG_FILE), "dev"));
    }

    @AfterEach
    void tearDown() {
        standby.close();
        if (app != null) {
            app.destroyForcibly();
        }
    }

    @Test
    void neverStartsTwoStandbysAtOnce() throws Exception {
        // Restarts and resource changes faster than a standby starts: each asks for the next one.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        for (int i = 0; i < 6; i++) {
            prepare();
            Thread.sleep(50);
        }
        while (!log().contains("standby JVM started") && System.nanoTime() < deadline) {
            assertTrue(alive().size() <= 1, () -> "standby JVMs running at once: " + aliveUnchecked());
            Thread.sleep(5);
        }
        app = standby.take(false);
        assertNotNull(app, log());
        assertEquals(Set.of(app.pid()), startedPids(), "more standby JVMs were started than needed");
    }

    @Test
    void aStandbyStillStartingIsDiscardedToo() throws Exception {
        prepare();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (startedPids().isEmpty()) {
            if (System.nanoTime() > deadline) {
                fail("no standby started: " + log());
            }
            Thread.sleep(5);
        }
        Set<Long> early = startedPids();

        // A resource changed: a library in the JVM just starting may have read the old one.
        standby.discard();
        prepare();
        while (app == null && System.nanoTime() < deadline) {
            app = standby.take(false);
            Thread.sleep(20);
        }
        assertNotNull(app, log());
        assertFalse(early.contains(app.pid()), "the restart ran a JVM prepared before the resource changed");
        for (long pid : early) {
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "discarded JVM still running");
        }
    }

    @Test
    void closingEndsATakeThatGetsNoAnswer() throws Exception {
        prepare("hang");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!log().contains("standby JVM started")) {
            if (System.nanoTime() > deadline) {
                fail("no standby started: " + log());
            }
            Thread.sleep(5);
        }
        CompletableFuture<Process> take = CompletableFuture.supplyAsync(() -> standby.take(false));
        Thread.sleep(300); // well into the wait
        assertFalse(take.isDone(), "the standby answered");

        // The session's shutdown hook closes this first, then needs the lock the launch holds.
        CompletableFuture<Void> close = CompletableFuture.runAsync(standby::close);
        assertNull(take.get(10, TimeUnit.SECONDS));
        close.get(10, TimeUnit.SECONDS);
        assertEquals(Set.of(), alive());
    }

    @Test
    void anErrorWhileStartingTurnsStandbysOff() throws Exception {
        // Such as "unable to create native thread". Otherwise nothing would be started any more
        // without a word in the log, and the error would be printed over the app.
        standby.prepare(
                List.of("java"),
                command -> {
                    throw new OutOfMemoryError("no more threads");
                },
                1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!log().contains("standby JVM turned off for this session")) {
            if (System.nanoTime() > deadline) {
                fail("not turned off: " + log());
            }
            Thread.sleep(5);
        }
    }

    private void prepare(String... extraArgs) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = Path.of("target/test-classes").toAbsolutePath()
                + File.pathSeparator
                + Path.of("target/classes").toAbsolutePath();
        List<String> command = new ArrayList<>(List.of(
                java.toString(),
                "-XX:TieredStopAtLevel=1",
                "-cp",
                classpath,
                FakeStandby.class.getName(),
                started.toString()));
        command.addAll(List.of(extraArgs));
        standby.prepare(command, ProcessBuilder::new, 1);
    }

    private String log() throws Exception {
        Path log = dir.resolve(SessionLayout.LOG_FILE);
        return Files.exists(log) ? Files.readString(log) : "";
    }

    private Set<Long> startedPids() throws Exception {
        try (Stream<Path> files = Files.list(started)) {
            return files.map(f -> Long.parseLong(f.getFileName().toString())).collect(Collectors.toSet());
        }
    }

    private Set<Long> alive() throws Exception {
        return startedPids().stream()
                .filter(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                .collect(Collectors.toSet());
    }

    private Set<Long> aliveUnchecked() {
        try {
            return alive();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
