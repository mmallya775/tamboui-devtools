package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * What the supervisor told the agent, read from {@code session.properties}.
 *
 * @param session                 the session directory
 * @param classesDirs             compiled-class directories to watch
 * @param hotswap                 whether to try redefining classes before restarting
 * @param restartOnResourceChange whether a changed non-class file restarts the app
 * @param overlay                 whether to draw the status badge into the app
 * @param restoreState            whether to carry the app's objects across restarts automatically
 * @param supervisorPid           process id of the supervisor, or -1 if unknown
 */
record AgentConfig(
        Path session,
        List<Path> classesDirs,
        boolean hotswap,
        boolean restartOnResourceChange,
        boolean overlay,
        boolean restoreState,
        long supervisorPid) {

    static AgentConfig load(Path session) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(session.resolve(SessionLayout.CONFIG_FILE))) {
            p.load(in);
        }
        List<Path> dirs = Arrays.stream(
                        p.getProperty(SessionLayout.KEY_CLASSES_DIRS, "").split(File.pathSeparator))
                .filter(s -> !s.isBlank())
                .map(Path::of)
                .toList();
        return new AgentConfig(
                session,
                dirs,
                Boolean.parseBoolean(p.getProperty(SessionLayout.KEY_HOTSWAP, "true")),
                Boolean.parseBoolean(p.getProperty(SessionLayout.KEY_RESTART_ON_RESOURCE_CHANGE, "true")),
                Boolean.parseBoolean(p.getProperty(SessionLayout.KEY_OVERLAY, "true")),
                Boolean.parseBoolean(p.getProperty(SessionLayout.KEY_RESTORE_STATE, "true")),
                Long.parseLong(p.getProperty(SessionLayout.KEY_SUPERVISOR_PID, "-1")));
    }
}
