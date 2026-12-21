package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HotSwapLinkerTest {

    /**
     * An exception leaving a method added by a hot swap: its trace has only the method's callers.
     * One line, so that a new exception and the call below come from the same one.
     */
    private static Throwable leave(Throwable t) {
        return HotSwapLinker.restoreFrame(t == null ? new Error() : t, "app.View", "label", "View.java", 7);
    }

    @Test
    void anExceptionThrownAgainAndAgainDoesNotGrowForever() {
        // An app may create an exception once and throw it from its render code every frame.
        Throwable t = null;
        for (int frame = 0; frame < 5_000; frame++) {
            t = leave(t);
        }
        assertEquals("label", t.getStackTrace()[0].getMethodName());
        assertTrue(t.getStackTrace().length <= 1_024, "frames: " + t.getStackTrace().length);
    }
}
