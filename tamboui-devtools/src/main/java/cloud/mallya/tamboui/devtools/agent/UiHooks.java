package cloud.mallya.tamboui.devtools.agent;

/**
 * In-app feedback about the dev session. {@link #NONE} does nothing; the TamboUI status overlay is
 * installed once a {@code TuiRunner} exists.
 */
interface UiHooks {

    UiHooks NONE = new UiHooks() {
    };

    /**
     * A hot swap happened.
     *
     * @param classCount         number of redefined classes
     * @param recoveredFromError whether the swap took the app out of TamboUI's error screen
     */
    default void notifySwap(int classCount, boolean recoveredFromError) {
    }

    /** The supervisor may have published a new compile status: read it now. */
    default void refreshStatus() {
    }

    /**
     * Installs the overlay into {@code runner}; keeps {@code current} if that fails.
     */
    static UiHooks install(Object runner, AgentConfig config, AgentLogger log, UiHooks current) {
        try {
            return StatusOverlay.install(runner, config, log);
        } catch (Throwable t) {
            log.info("status overlay unavailable: " + t);
            return current;
        }
    }
}
