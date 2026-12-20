package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/** Writing final fields by reflection on JDK 26 and later (JEP 500). */
@Isolated // changes how every state restore in this JVM treats final fields
class FinalFieldsTest {

    static class Counter {
        int count;
        final int limit;

        Counter() {
            this.limit = Integer.parseInt("10"); // not a compile-time constant
        }
    }

    @AfterEach
    void reset() {
        FinalFields.overrideForTesting(null);
        FinalFields.setLogger(message -> {});
    }

    @Test
    void finalFieldsAreWritableBeforeJdk26OrWhenTheSupervisorEnabledIt() {
        assertTrue(FinalFields.writable(25, null));
        assertFalse(FinalFields.writable(26, null));
        assertFalse(FinalFields.writable(27, "false"));
        assertTrue(FinalFields.writable(27, "true"));
    }

    @Test
    void whereFinalFieldsMustNotBeWrittenTheyKeepTheirValueAndTheRestIsRestored() throws Exception {
        List<String> log = new ArrayList<>();
        FinalFields.setLogger(log::add);
        FinalFields.overrideForTesting(false);

        Counter old = new Counter();
        StateSnapshot base = StateCapture.capture(List.of(old)).snapshot;
        old.count = 3;
        var limit = Counter.class.getDeclaredField("limit");
        limit.setAccessible(true);
        limit.setInt(old, 20); // allowed on JDK 25, which the build runs on
        StateSnapshot last = StateCapture.capture(List.of(old)).snapshot;

        Counter fresh = new Counter();
        Counter another = new Counter();
        StateMerger.merge(
                StateCapture.capture(List.of(fresh)), base, last, getClass().getClassLoader());
        StateMerger.merge(
                StateCapture.capture(List.of(another)), base, last, getClass().getClassLoader());

        assertEquals(3, fresh.count);
        assertEquals(10, fresh.limit);
        assertEquals(3, another.count);
        assertEquals(10, another.limit);
        assertEquals(1, log.size(), log.toString());
        assertTrue(log.getFirst().contains("--enable-final-field-mutation=ALL-UNNAMED"), log.toString());
    }
}
