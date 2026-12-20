package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Accepts "scan now" pokes from the supervisor on a loopback port. The supervisor pokes right
 * after it published compiled classes or a new compile status, so the agent reacts at once
 * instead of waiting for file events to settle. File watching stays in place for changes made
 * by others (IDE builds). A poke carries no data, so a stray connection can do no harm.
 */
final class PokeServer {

    private static final int READ_TIMEOUT_MILLIS = 250;

    private PokeServer() {}

    /** @return the server socket, or null if it could not be opened */
    static ServerSocket start(Path session, Runnable onPoke, AgentLogger log) {
        try {
            ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Path portFile = session.resolve(SessionLayout.AGENT_PORT_FILE);
            Path tmp = session.resolve(SessionLayout.AGENT_PORT_FILE + ".tmp");
            Files.writeString(tmp, Integer.toString(server.getLocalPort()));
            Files.move(tmp, portFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Thread thread = new Thread(
                    () -> {
                        while (true) {
                            try (Socket socket = server.accept()) {
                                // The supervisor writes at once; don't let a silent stray connection
                                // hold up the pokes queued behind it.
                                socket.setSoTimeout(READ_TIMEOUT_MILLIS);
                                try {
                                    socket.getInputStream().read();
                                } catch (SocketTimeoutException e) {
                                    continue;
                                }
                                try {
                                    onPoke.run();
                                } catch (Throwable t) {
                                    log.info("handling a poke failed: " + t);
                                }
                                socket.getOutputStream().write('\n'); // done: lets the poker measure / wait
                            } catch (IOException | RuntimeException e) {
                                if (server.isClosed()) {
                                    return;
                                }
                            }
                        }
                    },
                    "tamboui-dev-poke");
            thread.setDaemon(true);
            thread.start();
            return server;
        } catch (IOException e) {
            log.info("poke server unavailable, relying on file watching: " + e);
            return null;
        }
    }
}
