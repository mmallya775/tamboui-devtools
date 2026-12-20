package devtools.tamboui.agent;

/**
 * In-app feedback about the dev session. The default does nothing; the status overlay replaces it.
 */
interface UiHooks {

    UiHooks NONE = new UiHooks() {
    };

    /** A hot swap happened. */
    default void notifySwap(int classCount, boolean recoveredFromError) {
    }

    static UiHooks install(Object runner, AgentConfig config, AgentLogger log, UiHooks current) {
        return current;
    }
}
