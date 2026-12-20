package cloud.mallya.tamboui.devtools.agent;

/** Logging seam of the agent (file-backed in practice, replaceable in tests). */
@FunctionalInterface
interface AgentLogger {
    void info(String message);
}
