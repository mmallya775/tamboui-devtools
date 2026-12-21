package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link StructuralSwap} in this JVM, without redefining anything. The agent and the app classes are
 * loaded by one class loader, as in an app, so that companions can be defined.
 */
class StructuralSwapTest {

    @TempDir
    Path tmp;

    @Test
    void classesLoadedWhileTheJvmRedefinesAreLinkedToTheNewMethods() throws Exception {
        // Once redefineClasses returns, the app may run the new code at once and load a class that
        // calls a moved method, before the swapping thread gets to commit. The moved methods must be
        // known to the transformer before the redefinition.
        Path classes = tmp.resolve("classes");
        Javac.compile(tmp.resolve("src1"), classes, "app.View", """
            package app;
            public class View {
                static class Late { static String text() { return "late"; } }
                public String render() { return "v1"; }
            }
            """);
        try (Loader loader = new Loader(classes)) {
            ProtectionDomain pd = new ProtectionDomain(
                    new CodeSource(classes.toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            Function<byte[], Class<?>> define = bytes -> loader.define("app.View", bytes, pd);
            Method probe = loader.loadClass(Probe.class.getName())
                    .getDeclaredMethod(
                            "lateClassLoadedBeforeCommit",
                            Path.class,
                            Path.class,
                            ProtectionDomain.class,
                            Function.class);
            probe.setAccessible(true); // another runtime package: other class loader
            Object result = probe.invoke(null, classes, tmp.resolve("src2"), pd, define);
            assertEquals("rewritten", result);
        }
    }

    @Test
    void codeFromEverNewPlacesIsNotRememberedForever() throws Exception {
        // An app that loads its plugins or scripts from a new directory or jar every time.
        StructuralSwap structural = new StructuralSwap(List.of(tmp.resolve("classes")), m -> {}, r -> {});
        for (int i = 0; i < 5_000; i++) {
            CodeSource source = new CodeSource(
                    tmp.resolve("plugin" + i + ".jar").toUri().toURL(), (java.security.cert.Certificate[]) null);
            structural.transform(
                    getClass().getClassLoader(), "plugin/Main", null, new ProtectionDomain(source, null), new byte[0]);
        }
        assertTrue(structural.rememberedLocations() <= 1_000, "remembered: " + structural.rememberedLocations());
    }

    /** Runs inside {@link Loader}. */
    static final class Probe {
        static String lateClassLoadedBeforeCommit(
                Path classes, Path src, ProtectionDomain pd, Function<byte[], Class<?>> define) throws Exception {
            StructuralSwap structural = new StructuralSwap(List.of(classes), m -> {}, r -> {});
            ClassLoader loader = Probe.class.getClassLoader();
            byte[] viewV1 = Files.readAllBytes(classes.resolve("app/View.class"));
            structural.transform(loader, "app/View", null, pd, viewV1);
            Class<?> view = define.apply(viewV1);

            Javac.compile(src, classes, "app.View", """
                package app;
                public class View {
                    static class Late { static String text() { return decorate("late"); } }
                    public String render() { return Late.text(); }
                    private static String decorate(String s) { return "(" + s + ")"; }
                }
                """);
            StructuralSwap.Batch batch =
                    structural.prepare(Map.of(view, Files.readAllBytes(classes.resolve("app/View.class"))));
            // ... the JVM redefines View here, and the app loads View$Late before commit runs.
            byte[] late = Files.readAllBytes(classes.resolve("app/View$Late.class"));
            byte[] loaded = structural.transform(loader, "app/View$Late", null, pd, late);
            batch.commit().run();
            return loaded != null ? "rewritten" : "loaded as compiled";
        }
    }

    /** Loads the agent, the tests and the app itself, like the app class loader does in an app. */
    static final class Loader extends URLClassLoader {
        private static final String OWN = "io.github.mmallya775.tamboui.devtools.";

        Loader(Path appClasses) throws Exception {
            super(new URL[] {
                appClasses.toUri().toURL(),
                Path.of("target/classes").toAbsolutePath().toUri().toURL(),
                Path.of("target/test-classes").toAbsolutePath().toUri().toURL()
            });
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(OWN)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                return c != null ? c : findClass(name);
            }
        }

        Class<?> define(String name, byte[] bytes, ProtectionDomain pd) {
            return defineClass(name, bytes, 0, bytes.length, pd);
        }
    }
}
