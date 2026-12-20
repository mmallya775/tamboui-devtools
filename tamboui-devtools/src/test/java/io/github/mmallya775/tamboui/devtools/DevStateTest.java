package io.github.mmallya775.tamboui.devtools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES) // the session property; DevState is a singleton
class DevStateTest {

    static final class Counter implements Serializable {
        int value;
    }

    record Settings(String theme, int width) implements Serializable {}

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

    @Test
    void editedClassesAreRestoredFieldByField(@TempDir Path work) throws Exception {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        Path v1 = work.resolve("v1");
        Path v2 = work.resolve("v2");
        io.github.mmallya775.tamboui.devtools.testsupport.Javac.compile(
                work.resolve("src1"),
                v1,
                "s.State",
                "package s; public class State implements java.io.Serializable { public int count; }");
        // v2 adds a field and a method: a different default serialVersionUID
        io.github.mmallya775.tamboui.devtools.testsupport.Javac.compile(work.resolve("src2"), v2, "s.State", """
            package s;
            public class State implements java.io.Serializable {
                public int count;
                public String label = "init";
                public int twice() { return count * 2; }
            }
            """);

        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader1 = new java.net.URLClassLoader(
                        new java.net.URL[] {v1.toUri().toURL()}, null);
                var loader2 = new java.net.URLClassLoader(
                        new java.net.URL[] {v2.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader1);
            Serializable before = DevState.retain("state", () -> newInstance(loader1));
            before.getClass().getField("count").setInt(before, 7);
            DevState.save();

            simulateRestart();
            Thread.currentThread().setContextClassLoader(loader2);
            Serializable after = DevState.retain("state", () -> newInstance(loader2));
            assertSame(loader2, after.getClass().getClassLoader());
            assertEquals(7, after.getClass().getField("count").getInt(after));
            assertEquals(null, after.getClass().getField("label").get(after), "new fields start at default");
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    static final class WithThread implements Serializable {
        int value = 1;
        Object worker = new Thread(() -> {}); // not serializable
    }

    static final class Exploding implements Serializable {
        private void writeObject(java.io.ObjectOutputStream out) {
            throw new IllegalStateException("boom");
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR) // replaces System.err for a moment
    void aValueThatCantBeSavedIsLoggedAndTheOthersAreStillSaved() throws Exception {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        DevState.retain("threaded", WithThread::new);
        DevState.retain("exploding", Exploding::new);
        Counter counter = DevState.retain("counter", Counter::new);
        counter.value = 5;
        java.io.PrintStream err = System.err;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true));
        try {
            DevState.save();
        } finally {
            System.setErr(err);
        }
        assertEquals("", captured.toString(), "nothing is written to the app's terminal");
        String log = Files.readString(session.resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("'threaded'") && log.contains("java.lang.Thread"), log);
        assertTrue(log.contains("'exploding'") && log.contains("boom"), log);

        simulateRestart();
        assertEquals(5, DevState.retain("counter", Counter::new).value);
        assertEquals(1, DevState.retain("threaded", WithThread::new).value, "falls back to the initial value");
    }

    static final class Gadget implements Serializable {
        static volatile boolean readObjectRan;

        private void readObject(java.io.ObjectInputStream in) throws java.io.IOException, ClassNotFoundException {
            in.defaultReadObject();
            readObjectRan = true;
        }
    }

    @Test
    void theStateFileCantCreateOtherClasses() throws Exception {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        java.util.HashMap<String, Object> tampered = new java.util.HashMap<>();
        tampered.put("counter", new Gadget());
        try (var out =
                new java.io.ObjectOutputStream(Files.newOutputStream(session.resolve(SessionLayout.STATE_FILE)))) {
            out.writeObject(tampered);
        }
        assertEquals(0, DevState.retain("counter", Counter::new).value);
        assertFalse(Gadget.readObjectRan);
    }

    private static Serializable newInstance(ClassLoader loader) {
        try {
            return (Serializable) loader.loadClass("s.State").getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void simulateRestart() {
        DevState.reset();
    }
}
