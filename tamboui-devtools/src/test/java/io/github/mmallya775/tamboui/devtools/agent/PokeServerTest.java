package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.launcher.AgentPoke;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PokeServerTest {

    @Test
    void pokeRunsTheHandlerBeforeReturning(@TempDir Path session) {
        AtomicInteger scans = new AtomicInteger();
        PokeServer.start(session, scans::incrementAndGet, m -> {});

        assertTrue(AgentPoke.poke(session));
        assertEquals(1, scans.get(), "poke must wait until the agent handled it");
        assertTrue(AgentPoke.poke(session));
        assertEquals(2, scans.get());
    }

    @Test
    void aConnectionThatSendsNothingDoesNotBlockLaterPokes(@TempDir Path session) throws Exception {
        AtomicInteger scans = new AtomicInteger();
        ServerSocket server = PokeServer.start(session, scans::incrementAndGet, m -> {});
        try (Socket silent = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
            long start = System.nanoTime();
            assertTrue(AgentPoke.poke(session));
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(millis < 1_500, "poke waited " + millis + " ms behind a silent connection");
        }
    }

    @Test
    void anErrorInTheHandlerDoesNotStopTheServer(@TempDir Path session) {
        AtomicInteger scans = new AtomicInteger();
        PokeServer.start(
                session,
                () -> {
                    if (scans.incrementAndGet() == 1) {
                        throw new NoSuchMethodError("from a mismatched library");
                    }
                },
                m -> {});
        AgentPoke.poke(session);
        assertTrue(AgentPoke.poke(session));
        assertEquals(2, scans.get());
    }

    @Test
    void pokeWithoutARunningAppIsHarmless(@TempDir Path session) {
        assertFalse(AgentPoke.poke(session));
    }
}
