package io.github.mmallya775.tamboui.devtools.launcher;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tells the running app's agent to look for changes now (see the agent's PokeServer). Internal API. */
public final class AgentPoke {

    private AgentPoke() {}

    /**
     * @return whether an agent was reached; false if no app is running or it has no poke server
     */
    public static boolean poke(Path sessionDir) {
        Path portFile = sessionDir.resolve(SessionLayout.AGENT_PORT_FILE);
        try {
            if (!Files.isRegularFile(portFile)) {
                return false;
            }
            int port = Integer.parseInt(Files.readString(portFile).strip());
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 200);
                socket.setSoTimeout(5_000);
                socket.getOutputStream().write('\n');
                socket.getInputStream().read(); // wait until the agent has handled it
                return true;
            }
        } catch (IOException | IllegalArgumentException e) {
            // not a number, or not a port: no agent to reach (NumberFormatException included)
            return false;
        }
    }
}
