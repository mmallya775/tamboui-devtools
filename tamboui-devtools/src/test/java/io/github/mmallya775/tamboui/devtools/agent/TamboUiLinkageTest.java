package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The agent's TamboUI-linked classes against a TamboUI whose API differs from the one they were
 * built with (methods and classes missing): they must degrade, never throw into the app or the agent.
 */
class TamboUiLinkageTest {

    /** A TuiRunner with the internals DevTools reads by name, but none of the public API it calls. */
    private static final String OTHER_TUI_RUNNER = """
        package dev.tamboui.tui;
        public class TuiRunner {
            private volatile Object lastError = "boom";
            private volatile boolean inErrorState = true;
            public boolean isRunning() { return true; }
        }
        """;

    private static final String EVENT = """
        package dev.tamboui.tui.event;
        public interface Event {}
        """;

    /** No {@code of(int, int)} factory. */
    private static final String RESIZE_EVENT = """
        package dev.tamboui.tui.event;
        public final class ResizeEvent implements Event {}
        """;

    @TempDir
    Path tmp;

    private Class<?> bridgeAgainstOtherTamboUi() throws Exception {
        Path classes = tmp.resolve("classes");
        Javac.compile(tmp.resolve("src"), classes, "dev.tamboui.tui.event.Event", EVENT);
        Javac.compile(tmp.resolve("src"), classes, "dev.tamboui.tui.event.ResizeEvent", RESIZE_EVENT);
        Javac.compile(tmp.resolve("src"), classes, "dev.tamboui.tui.TuiRunner", OTHER_TUI_RUNNER);
        URL agentClasses =
                TamboUiBridge.class.getProtectionDomain().getCodeSource().getLocation();
        // Not delegating to the test class path, which has the real TamboUI.
        ClassLoader loader = new URLClassLoader(
                new URL[] {classes.toUri().toURL(), agentClasses}, ClassLoader.getPlatformClassLoader());
        return Class.forName(TamboUiBridge.class.getName(), true, loader);
    }

    private static Object call(Class<?> bridge, String method, Object runner) throws Throwable {
        Method m = bridge.getDeclaredMethod(method, Object.class);
        m.setAccessible(true);
        try {
            return m.invoke(null, runner);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void bridgeCallsFailSoftlyWhenTheTamboUiApiDiffers() throws Throwable {
        Class<?> bridge = bridgeAgainstOtherTamboUi();
        Object runner = bridge.getClassLoader()
                .loadClass("dev.tamboui.tui.TuiRunner")
                .getConstructor()
                .newInstance();

        assertDoesNotThrow(() -> call(bridge, "repaint", runner));
        assertDoesNotThrow(() -> call(bridge, "quit", runner));
        // The error state is still cleared; only the extra event can't be sent.
        assertEquals(true, call(bridge, "clearErrorState", runner));
        assertEquals(false, call(bridge, "clearErrorState", runner));
        var field = runner.getClass().getDeclaredField("inErrorState");
        field.setAccessible(true);
        assertFalse(field.getBoolean(runner));
    }
}
