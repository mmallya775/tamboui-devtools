package io.github.mmallya775.tamboui.devtools.internal;

import java.nio.file.Path;

/**
 * Names shared between the supervisor (which owns the dev session) and the agent / {@code DevState}
 * running inside the application JVM. Everything is exchanged through files in a session directory,
 * which keeps the two processes decoupled and leaves the terminal entirely to the application.
 */
public final class SessionLayout {

    /** System property, set on the application JVM, pointing at the session directory. */
    public static final String SESSION_PROPERTY = "tamboui.devtools.session";

    /**
     * System property, set to {@code true} on the application JVM when reflection may write final
     * fields there without a warning (JDK 26 and later, JEP 500: the supervisor passes
     * {@code --enable-final-field-mutation=ALL-UNNAMED} with it).
     */
    public static final String FINAL_FIELD_MUTATION_PROPERTY = "tamboui.devtools.finalFieldMutation";

    /** Properties file written by the supervisor and read by the agent. */
    public static final String CONFIG_FILE = "session.properties";

    /** Serialized {@code DevState} values, kept between restarts. */
    public static final String STATE_FILE = "state.bin";

    /**
     * The app's object graph, captured by the agent when it restarts the app and merged into the
     * next run (automatic state restore, no app code involved).
     */
    public static final String APP_STATE_FILE = "app-state.bin";

    /** Marker written by the agent when the app has to be restarted (as opposed to quitting). */
    public static final String RESTART_MARKER = "restart.requested";

    /** Compile status published by the supervisor: first line OK or ERROR, then details. */
    public static final String STATUS_FILE = "compile.status";

    /**
     * Loopback port on which the agent accepts "scan now" pokes from the supervisor, so that
     * freshly compiled classes are swapped at once instead of after file-watch debouncing.
     */
    public static final String AGENT_PORT_FILE = "agent.port";

    /** Log file of the dev session (the terminal belongs to the app while it runs). */
    public static final String LOG_FILE = "dev.log";

    /**
     * System property on a standby JVM, the one the supervisor starts ahead of the next restart:
     * {@code port:token:sourcePid[:probe]}. The agent removes it before the app runs.
     */
    public static final String STANDBY_PROPERTY = "tamboui.devtools.standby";

    /**
     * The class-init log ({@code -Xlog:class+init}) of the last finished run: which classes it
     * initialized, in order. A standby JVM initializes the same ones ahead of time.
     */
    public static final String CLASS_INIT_LOG = "class-init.log";

    /** The settings verdict (see {@link #classInitSettings}) of the last finished run. */
    public static final String CLASS_INIT_SETTINGS = "class-init.settings";

    /** Where the JVM's output goes while the supervisor checks that a standby JVM starts silently. */
    public static final String STANDBY_PROBE_OUTPUT = "standby-probe.out";

    /** The class-init log a running app writes; {@code %p} in {@code -Xlog} is the process id. */
    public static String classInitLog(long pid) {
        return "class-init-" + pid + ".log";
    }

    /** {@code -Xlog} file name pattern of {@link #classInitLog}. */
    public static final String CLASS_INIT_LOG_PATTERN = "class-init-%p.log";

    /**
     * Written by the agent of a run: {@link #SETTINGS_UNCHANGED}, or the JVM-wide settings (system
     * properties, default locale or time zone) the app changed after it started. Static
     * initializers run ahead of time in a standby JVM would not see such changes.
     */
    public static String classInitSettings(long pid) {
        return "class-init-" + pid + ".settings";
    }

    /** Content of {@link #classInitSettings} when the app changed none. */
    public static final String SETTINGS_UNCHANGED = "unchanged";

    // Keys of session.properties
    public static final String KEY_CLASSES_DIRS = "classesDirs";
    public static final String KEY_HOTSWAP = "hotswap";
    public static final String KEY_RESTART_ON_RESOURCE_CHANGE = "restartOnResourceChange";
    public static final String KEY_OVERLAY = "overlay";
    public static final String KEY_RESTORE_STATE = "restoreState";

    /** Process id of the supervisor; the app ends when that process does. */
    public static final String KEY_SUPERVISOR_PID = "supervisorPid";

    private SessionLayout() {}

    /**
     * Returns the session directory of the current JVM, or {@code null} when not running under the
     * dev supervisor.
     *
     * @return the session directory or null
     */
    public static Path currentSession() {
        String dir = System.getProperty(SESSION_PROPERTY);
        return dir == null || dir.isBlank() ? null : Path.of(dir);
    }
}
