package devtools.tamboui;

import devtools.tamboui.internal.SessionLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DevStateTest {

    static final class Counter implements Serializable {
        int value;
    }

    record Settings(String theme, int width) implements Serializable {
    }

    @TempDir
    Path session;

    @AfterEach
    void tearDown() {
        System.clearProperty(SessionLayout.SESSION_PROPERTY);
        DevState.reset();
    }

    @Test
    void outsideDevModeReturnsInitialAndWritesNothing() {
        Counter initial = new Counter();
        assertFalse(DevState.isDevMode());
        assertSame(initial, DevState.retain("c", () -> initial));
        DevState.save();
        assertFalse(Files.exists(session.resolve(SessionLayout.STATE_FILE)));
    }

    @Test
    void mutatedValueSurvivesARestart() {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        Counter counter = DevState.retain("counter", Counter::new);
        counter.value = 42;
        DevState.save();

        simulateRestart();

        Counter restored = DevState.retain("counter", Counter::new);
        assertNotSame(counter, restored);
        assertEquals(42, restored.value);
    }

    @Test
    void putReplacesImmutableValues() {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        DevState.retain("settings", () -> new Settings("dark", 80));
        DevState.put("settings", new Settings("light", 120));
        DevState.save();

        simulateRestart();

        assertEquals(new Settings("light", 120), DevState.retain("settings", () -> new Settings("x", 0)));
    }

    @Test
    void valuesNotRetainedInARunAreKept() {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        ArrayList<String> list = DevState.retain("list", ArrayList::new);
        list.add("a");
        DevState.save();

        simulateRestart();
        DevState.retain("other", Counter::new); // this run never asks for "list"
        DevState.save();

        simulateRestart();
        assertEquals(java.util.List.of("a"), DevState.retain("list", ArrayList::new));
    }

    @Test
    void unreadableValueFallsBackToInitial() throws Exception {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        Files.write(session.resolve(SessionLayout.STATE_FILE), new byte[] {1, 2, 3});
        Counter c = DevState.retain("counter", Counter::new);
        assertEquals(0, c.value);
        assertTrue(DevState.isDevMode());
    }

    private static void simulateRestart() {
        DevState.reset();
    }
}
