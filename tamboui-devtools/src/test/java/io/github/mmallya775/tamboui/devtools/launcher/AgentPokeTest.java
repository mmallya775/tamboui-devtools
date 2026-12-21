package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A port file that doesn't lead to an agent: the poke reports false, it never throws. */
class AgentPokeTest {

    @TempDir
    Path session;

    @Test
    void aBrokenPortFileIsNoAgent() throws Exception {
        // empty or cut short while the agent writes it, or damaged
        for (String content : List.of("", "  ", "not a port", "-1", "70000", "99999999999")) {
            Files.writeString(session.resolve(SessionLayout.AGENT_PORT_FILE), content);
            assertFalse(AgentPoke.poke(session), content);
        }
    }

    @Test
    void aPortNobodyListensOnIsNoAgent() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Files.writeString(session.resolve(SessionLayout.AGENT_PORT_FILE), Integer.toString(port));
        assertFalse(AgentPoke.poke(session));
    }

    @Test
    void anUnreadablePortFileIsNoAgent() throws Exception {
        Files.createDirectories(session.resolve(SessionLayout.AGENT_PORT_FILE));
        assertFalse(AgentPoke.poke(session));
    }

    @Test
    void aMissingSessionDirectoryIsNoAgent() {
        assertFalse(AgentPoke.poke(session.resolve("gone")));
    }
}
