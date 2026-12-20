package cloud.mallya.tamboui.devtools.agent;

import cloud.mallya.tamboui.devtools.launcher.AgentPoke;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PokeServerTest {

    @Test
    void pokeRunsTheHandlerBeforeReturning(@TempDir Path session) {
        AtomicInteger scans = new AtomicInteger();
        PokeServer.start(session, scans::incrementAndGet, m -> { });

        assertTrue(AgentPoke.poke(session));
        assertEquals(1, scans.get(), "poke must wait until the agent handled it");
        assertTrue(AgentPoke.poke(session));
        assertEquals(2, scans.get());
    }

    @Test
    void pokeWithoutARunningAppIsHarmless(@TempDir Path session) {
        assertFalse(AgentPoke.poke(session));
    }
}
