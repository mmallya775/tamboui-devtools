package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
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
        assertEquals("rewritten", probe("lateClassLoadedBeforeCommit", """
            package app;
            public class View {
                static class Late { static String text() { return "late"; } }
                public String render() { return "v1"; }
            }
            """));
    }

    @Test
    void supersededCompanionsOfALambdaAreCollected() throws Exception {
        // The JVM never unloads the class it makes for a lambda while the app's class loader lives, so
        // that class must not hold the companion of a later swap: every swap would leave one behind.
        assertEquals("collected", probe("companionOfASupersededLambda", VIEW_WITHOUT_LAMBDA));
    }

    @Test
    void constantsOfMovedMethodsStayOutOfTheHost() throws Exception {
        // Redefining a class only ever adds to its constant pool in the JVM, which copies the whole pool
        // each time. What only the companion uses must not make the host's pool grow.
        assertEquals("same host", probe("hostAfterAnEditOfAMovedLambda", VIEW_WITHOUT_LAMBDA));
    }

    private static final String VIEW_WITHOUT_LAMBDA = """
        package app;
        public class View {
            public String render() { return "v0"; }
        }
        """;

    /** Calls a method of {@link Probe} inside a {@link Loader} whose app.View has the given source. */
    private Object probe(String method, String viewSource) throws Exception {
        Path classes = tmp.resolve("classes");
        Javac.compile(tmp.resolve("src1"), classes, "app.View", viewSource);
        try (Loader loader = new Loader(classes)) {
            ProtectionDomain pd = new ProtectionDomain(
                    new CodeSource(classes.toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            Function<byte[], Class<?>> define = bytes -> loader.define("app.View", bytes, pd);
            Method probe = loader.loadClass(Probe.class.getName())
                    .getDeclaredMethod(method, Path.class, Path.class, ProtectionDomain.class, Function.class);
            probe.setAccessible(true); // another runtime package: other class loader
            return probe.invoke(null, classes, tmp.resolve("src2"), pd, define);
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

        static String companionOfASupersededLambda(
                Path classes, Path src, ProtectionDomain pd, Function<byte[], Class<?>> define) throws Throwable {
            StructuralSwap structural = new StructuralSwap(List.of(classes), m -> {}, r -> {});
            Class<?> view = load(structural, classes, pd, define);
            swapLambda(structural, view, classes, src, 1);
            linkLambda(view);
            swapLambda(structural, view, classes, src, 2);
            WeakReference<Class<?>> second = new WeakReference<>(linkLambda(view));
            swapLambda(structural, view, classes, src, 3);
            linkLambda(view);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (second.get() != null && System.nanoTime() < deadline) {
                System.gc();
                Thread.sleep(20);
            }
            return second.get() == null ? "collected" : "still reachable";
        }

        static String hostAfterAnEditOfAMovedLambda(
                Path classes, Path src, ProtectionDomain pd, Function<byte[], Class<?>> define) throws Exception {
            StructuralSwap structural = new StructuralSwap(List.of(classes), m -> {}, r -> {});
            Class<?> view = load(structural, classes, pd, define);
            byte[] first = swapLambda(structural, view, classes, src, 1);
            byte[] second = swapLambda(structural, view, classes, src, 2);
            return Arrays.equals(first, second) ? "same host" : "another host";
        }

        private static Class<?> load(
                StructuralSwap structural, Path classes, ProtectionDomain pd, Function<byte[], Class<?>> define)
                throws Exception {
            byte[] bytes = Files.readAllBytes(classes.resolve("app/View.class"));
            structural.transform(Probe.class.getClassLoader(), "app/View", null, pd, bytes);
            return define.apply(bytes);
        }

        /** A hot swap, but for the redefinition, that adds or edits a lambda; returns the bytes to redefine. */
        private static byte[] swapLambda(StructuralSwap structural, Class<?> view, Path classes, Path src, int version)
                throws Exception {
            Javac.compile(src, classes, "app.View", """
                package app;
                public class View {
                    public String render() {
                        java.util.function.Supplier<String> s = () -> "v%d";
                        return s.get();
                    }
                }
                """.formatted(version));
            StructuralSwap.Batch batch =
                    structural.prepare(Map.of(view, Files.readAllBytes(classes.resolve("app/View.class"))));
            batch.commit().run();
            return batch.definitions().getFirst().getDefinitionClassFile();
        }

        /** Creates and calls the lambda like the redefined method; returns the companion with its body. */
        private static Class<?> linkLambda(Class<?> view) throws Throwable {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(view, MethodHandles.lookup());
            MethodType string = MethodType.methodType(String.class);
            String key = "lambda$render$0()Ljava/lang/String;";
            CallSite factory = HotSwapLinker.lambda(
                    lookup,
                    "get",
                    MethodType.methodType(Supplier.class),
                    MethodType.methodType(Object.class),
                    view,
                    key,
                    string);
            ((Supplier<?>) factory.getTarget().invoke()).get();
            MethodHandle body =
                    HotSwapLinker.call(lookup, "render", string, view, key).getTarget();
            return lookup.revealDirect(body).getDeclaringClass();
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
