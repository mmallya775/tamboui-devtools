package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.launcher.AgentJarLocator;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Hot swaps of changes that add or remove methods, which standard HotSpot can't redefine as
 * compiled, in a real JVM with the agent attached. Every swap must keep the process (same pid) and
 * its state, and show the new behaviour.
 */
@Execution(ExecutionMode.CONCURRENT) // every test starts its own JVM in its own directory
class StructuralSwapIT {

    /** Prints the view, plus a lambda created once at startup (like a handler passed to tui.run). */
    private static final String MAIN = """
        package app;
        public class Main {
            public static void main(String[] args) throws Exception {
                View view = new View();
                java.util.function.Supplier<String> once = view.handler();
                for (int i = 0; i < 1000; i++) {
                    System.out.println(ProcessHandle.current().pid() + " " + view.render() + " | " + once.get());
                    Thread.sleep(20);
                }
            }
        }
        """;

    private static final String HANDLER =
            "public java.util.function.Supplier<String> handler() { return () -> \"h\"; }";

    private static String view(String body) {
        return """
            package app;
            import java.util.*;
            import java.util.stream.*;
            public class View {
            %s
            }
            """.formatted(body);
    }

    @TempDir
    Path tmp;

    private Path src;
    private Path classes;
    private Path session;
    private Process process;
    private String pid;
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final List<String> seen = new ArrayList<>();

    @AfterEach
    void kill() {
        if (process != null) {
            process.destroyForcibly();
        }
    }

    @Test
    void addingAndRemovingALambdaIsSwapped() throws Exception {
        start(view(HANDLER + """
            public String render() { return String.join(",", List.of("a", "b")) + " v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            public String render() {
                return List.of("a", "b").stream().map(s -> s.toUpperCase()).collect(Collectors.joining(",")) + " v2";
            }
            """), "A,B v2 | h");
        swap(view(HANDLER + """
            public String render() { return String.join("+", List.of("a", "b")) + " v3"; }
            """), "a+b v3 | h");
        assertLogged("hot swap kept the JVM's class shape");
    }

    @Test
    void privateHelpersCanBeAddedEditedAndRemoved() throws Exception {
        start(view(HANDLER + """
            private int count;
            public String render() { count++; return "v1"; }
            """), " v1 | h");
        // An instance helper using a private field (whose value must survive the swap), and a static one.
        swap(view(HANDLER + """
            private int count;
            public String render() { count++; return label("v2"); }
            private String label(String s) { return s + (count > 5 ? " counting" : " fresh") + suffix(); }
            private static String suffix() { return "!"; }
            """), "v2 counting! | h");
        swap(view(HANDLER + """
            private int count;
            public String render() { count++; return label("v3"); }
            private String label(String s) { return s + " edited" + suffix(); }
            private static String suffix() { return "?"; }
            """), "v3 edited? | h");
        swap(view(HANDLER + """
            private int count;
            public String render() { count++; return "v4"; }
            """), " v4 | h");
    }

    @Test
    void lambdasCapturingLocalsAndThisInANewHelper() throws Exception {
        start(view(HANDLER + """
            private final String name = "view";
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            private final String name = "view";
            public String render() { return lines(List.of("x", "y"), "-"); }
            private String lines(List<String> items, String sep) {
                String prefix = "<";
                return items.stream().map(s -> prefix + s + ":" + name).map(this::close)
                        .collect(Collectors.joining(sep));
            }
            private String close(String s) { return s + ">"; }
            """), "<x:view>-<y:view> | h");
    }

    @Test
    void helperWithLoopsBranchesAndExceptionHandling() throws Exception {
        start(view(HANDLER + """
            static class Row { final String name; Row(String n) { name = n; } }
            private final List<Row> rows = List.of(new Row("a"), new Row("bb"), new Row("x"));
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            static class Row { final String name; Row(String n) { name = n; } }
            private final List<Row> rows = List.of(new Row("a"), new Row("bb"), new Row("x"));
            public String render() { return summary(rows); }
            private String summary(List<Row> items) {
                StringBuilder out = new StringBuilder();
                for (Row r : items) {
                    Object o = r.name.length() > 1 ? r : r.name;
                    switch (r.name) {
                        case "a" -> out.append('A');
                        case "x" -> {
                            try {
                                Integer.parseInt(r.name);
                            } catch (NumberFormatException e) {
                                out.append("!");
                            }
                        }
                        default -> out.append(o instanceof Row row ? row.name.toUpperCase() : "?");
                    }
                }
                return out.toString();
            }
            """), " ABB! | h");
    }

    @Test
    void helperMadeStaticAndBackIsSwapped() throws Exception {
        // An IDE's "make static" keeps name and descriptor but changes the modifiers, which the JVM
        // can't redefine; varargs and final have no runtime meaning and keep the JVM's value.
        start(view(HANDLER + """
            public String render() { return label(new String[] {"v1"}); }
            private String label(String[] s) { return s[0]; }
            """), " v1 | h");
        swap(view(HANDLER + """
            public String render() { return label("v2"); }
            private static String label(String... s) { return s[0] + " static"; }
            """), "v2 static | h");
        swap(view(HANDLER + """
            public String render() { return label("v3"); }
            private final String label(String... s) { return s[0] + " instance"; }
            """), "v3 instance | h");
    }

    @Test
    void addedConstantsAreInlined() throws Exception {
        start(view(HANDLER + """
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            private static final String TITLE = "Title";
            static final int WIDTH = 42;
            public String render() { return TITLE + WIDTH; }
            """), "Title42 | h");
    }

    @Test
    void removingAConstantDeclaredBeforeOtherFieldsIsSwapped() throws Exception {
        // HotSpot compares fields in declaration order: the constant kept from the JVM version must
        // stay where the JVM has it, not move behind the fields declared after it.
        start(view(HANDLER + """
            private static final String TITLE = "Title";
            private int count;
            private static int total;
            public String render() { count++; total++; return TITLE + " v1"; }
            """), "Title v1 | h");
        swap(view(HANDLER + """
            private int count;
            private static int total;
            public String render() { count++; total++; return "v2 " + (count > 3 && total > 3); }
            """), "v2 true | h");
    }

    @Test
    void nestedClassCallingANewHelperOfItsOuterClass() throws Exception {
        start(view(HANDLER + """
            static class Row { String text() { return "row"; } }
            private final Row row = new Row();
            public String render() { return row.text(); }
            """), " row | h");
        swap(view(HANDLER + """
            static class Row { String text() { return decorate("row"); } }
            private final Row row = new Row();
            public String render() { return row.text(); }
            private static String decorate(String s) { return "[" + s + "]"; }
            """), "[row] | h");
    }

    @Test
    void lambdaObjectsOfAnAddedLambdaRunItsLaterEdits() throws Exception {
        // The lambda added by the first swap is created once and cached; editing it again must reach
        // the cached object, as a plain redefinition would.
        start(view(HANDLER + """
            private java.util.function.Supplier<String> cached;
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            private java.util.function.Supplier<String> cached;
            public String render() { if (cached == null) cached = () -> "c2"; return cached.get(); }
            """), " c2 | h");
        swap(view(HANDLER + """
            private java.util.function.Supplier<String> cached;
            public String render() { if (cached == null) cached = () -> "c3"; return cached.get(); }
            """), " c3 | h");
    }

    @Test
    void classLoadedAfterTheSwapCanCallANewHelper() throws Exception {
        start(view(HANDLER + """
            static class Late { static String text() { return "late"; } }
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            static class Late { static String text() { return decorate("late"); } }
            public String render() { return Late.text(); }
            private static String decorate(String s) { return "(" + s + ")"; }
            """), " (late) | h");
        assertLogged("linked app/View$Late to methods added by hot swap");
    }

    @Test
    void renumberedLambdasKeepTheirIdentity() throws Exception {
        // The lambda in handler() is created once and kept by Main. Adding a lambda before it makes
        // javac renumber it (lambda$handler$0 -> lambda$handler$1); the kept object must run the
        // handler's new body, not the new lambda's.
        start(view("""
            public java.util.function.Supplier<String> handler() { return () -> "h1"; }
            public String render() { return "v1"; }
            """), " v1 | h1");
        swap(view("""
            private java.util.function.Supplier<String> extra() { return () -> "extra"; }
            public java.util.function.Supplier<String> handler() { return () -> "h2"; }
            public String render() { return "v2 " + extra().get(); }
            """), "v2 extra | h2");
        swap(view("""
            public java.util.function.Supplier<String> handler() { return () -> "h3"; }
            public String render() { return "v3"; }
            """), " v3 | h3");
    }

    @Test
    void ambiguousLambdaChangesNeverRunAnotherLambdasCode() throws Exception {
        // One lambda edited and one added in the same method with the same signature: no way to tell
        // which new lambda the kept object is. It keeps its old code rather than run the wrong one.
        start(view("""
            public java.util.function.Supplier<String> handler() {
                java.util.function.Supplier<String> s = () -> "h1";
                return s;
            }
            public String render() { return "v1"; }
            """), " v1 | h1");
        swap(view("""
            public java.util.function.Supplier<String> handler() {
                java.util.function.Supplier<String> pre = () -> "pre";
                java.util.function.Supplier<String> s = () -> "h2" + pre.get();
                return s;
            }
            public String render() { return "v2 " + handler().get(); }
            """), "v2 h2pre | h1");
    }

    @Test
    void exceptionsThrownInAddedMethodsShowTheirFrames() throws Exception {
        // Methods moved to the companion live in a hidden class, whose frames the JVM leaves out of
        // stack traces. An exception from new render code must still point at the line that threw.
        start(view(HANDLER + """
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            public String render() {
                try {
                    return check(2);
                } catch (IllegalStateException e) {
                    String trace = "";
                    for (int i = 0; i < 5 && i < e.getStackTrace().length; i++) trace += e.getStackTrace()[i] + ";";
                    return trace.replace("app.View.", "").replace("View.java:", "");
                }
            }
            private String check(int n) {
                java.util.function.IntSupplier s = () -> {
                    if (n == 0) {
                        throw new IllegalStateException("zero");
                    }
                    return n;
                };
                return check(n - s.getAsInt() / n);
            }
            """), "lambda$check$0(17);check(21);check(21);check(21);render(7); | h");
    }

    @Test
    void classLoadedWhilePreparingTheSwapIsLinkedToTheNewMethods() throws Exception {
        // Checking what the new lambda may access loads In, before the swap is applied; In must still
        // be linked to the new helper it calls.
        start(view(HANDLER + """
            private class In { String go() { return "in"; } }
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            private class In { String go() { return helper() + "!"; } }
            private String helper() { return "in"; }
            public String render() { java.util.function.Supplier<String> s = () -> new In().go(); return s.get() + " v2"; }
            """), "in! v2 | h");
    }

    @Test
    void classLoadedAfterTheSwapThatCannotBeLinkedRestarts() throws Exception {
        // A serializable method reference to a moved method can't be rewritten. The class must not
        // load as compiled (its first use would fail with a linkage error): the app restarts.
        start(view(HANDLER + """
            static int ticks;
            static class Late { static String text() { return "late"; } }
            public String render() { return "v1"; }
            """), " v1 | h");
        swap(view(HANDLER + """
            static int ticks;
            static class Late {
                static String text() {
                    Runnable r = (Runnable & java.io.Serializable) View::tick;
                    r.run();
                    return "late" + ticks;
                }
            }
            public String render() { return "v2"; }
            private static void tick() { ticks++; }
            """), " v2 | h");
        Javac.compile(src, classes, "app.View", view(HANDLER + """
            static int ticks;
            static class Late {
                static String text() {
                    Runnable r = (Runnable & java.io.Serializable) View::tick;
                    r.run();
                    return "late" + ticks;
                }
            }
            public String render() {
                try {
                    return Late.text();
                } catch (Throwable t) { // like TamboUI's error screen
                    return t.toString();
                }
            }
            private static void tick() { ticks++; }
            """));
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart: " + log());
        assertTrue(Files.exists(session.resolve(SessionLayout.RESTART_MARKER)), "restart marker missing");
        assertLogged("restarting: app/View$Late can't be linked to methods added by hot swap");
    }

    @Test
    void addedFieldStillRestarts() throws Exception {
        start(view(HANDLER + """
            public String render() { return "v1"; }
            """), " v1 | h");
        Javac.compile(src, classes, "app.View", view(HANDLER + """
            private int added = 1;
            public String render() { return "v2" + added; }
            """));
        expectRestart("added field added");
    }

    @Test
    void changedStaticInitializerRestarts() throws Exception {
        start(view(HANDLER + """
            private static final List<String> ITEMS = List.of("a", "b");
            public String render() { return String.join("", ITEMS) + " v1"; }
            """), "ab v1 | h");
        Javac.compile(src, classes, "app.View", view(HANDLER + """
            private static final List<String> ITEMS = List.of("a", "c");
            public String render() { return String.join("", ITEMS) + " v2"; }
            """));
        expectRestart("changed static initializer");
    }

    @Test
    void changedFieldInitializerRestarts() throws Exception {
        // The view was created once at startup: swapping its constructor would leave step at 1.
        start(view(HANDLER + """
            private int step = 1;
            private int count;
            public String render() { count += step; return "step " + step; }
            """), "step 1 | h");
        Javac.compile(src, classes, "app.View", view(HANDLER + """
            private int step = 5;
            private int count;
            public String render() { count += step; return "step " + step; }
            """));
        expectRestart("constructor or field initializer changed in app.View");
    }

    @Test
    void lambdaStoredInAFieldIsSwappedForObjectsThatExist() throws Exception {
        start(view("""
            private final java.util.function.Supplier<String> handler = () -> "h1";
            public java.util.function.Supplier<String> handler() { return handler; }
            public String render() { return "v1"; }
            """), "v1 | h1");
        swap(view("""
            private final java.util.function.Supplier<String> handler = () -> "h2";
            public java.util.function.Supplier<String> handler() { return handler; }
            public String render() { return "v2"; }
            """), "v2 | h2");
    }

    @Test
    void newCaseInAnEnumSwitchRestarts() throws Exception {
        // javac maps the enum's ordinals to case numbers in a synthetic class (View$1), filled by its
        // static initializer; redefined, its map would lack the new case.
        String old = """
            public String render() { return label(Thread.State.NEW) + label(Thread.State.RUNNABLE) + " v1"; }
            private static String label(Thread.State s) {
                switch (s) { case NEW: return "n"; default: return "?"; }
            }
            """;
        start(view(HANDLER + old), "n? v1 | h");
        Javac.compile(
                src,
                classes,
                "app.View",
                view(HANDLER
                        + old.replace("v1", "v2")
                                .replace(
                                        "case NEW: return \"n\";",
                                        "case NEW: return \"n\"; case RUNNABLE: return \"r\";")));
        expectRestart("changed static initializer");
    }

    @Test
    void anonymousClassMovedToAnotherMethodRestarts() throws Exception {
        // javac numbers anonymous classes in source order: after moving a method, View$1 is the class
        // that used to be View$2, and objects created earlier would run the other class's code.
        String a = "public Supplier<String> a() { return new Supplier<String>() { public String get() { return \"a\"; }"
                + " }; }\n";
        String b = "public Supplier<String> b() { return new Supplier<String>() { public String get() { return \"b\"; }"
                + " }; }\n";
        String render = "public String render() { return a().get() + b().get() + \" vN\"; }\n";
        start(
                view(HANDLER + a + b + render.replace("vN", "v1"))
                        .replace("import java.util.*;", "import java.util.*;\nimport java.util.function.*;"),
                "ab v1 | h");
        Javac.compile(
                src,
                classes,
                "app.View",
                view(HANDLER + b + a + render.replace("vN", "v2"))
                        .replace("import java.util.*;", "import java.util.*;\nimport java.util.function.*;"));
        expectRestart("now declared in");
    }

    @Test
    void reorderedAnonymousClassesOfOneMethodRestart() throws Exception {
        String both = """
            public List<Supplier<String>> both() {
                return List.of(new Supplier<String>() { public String get() { return "a"; } },
                        new Supplier<String>() { public String get() { return "b"; } });
            }
            """;
        String render = "public String render() { return both().get(0).get() + both().get(1).get() + \" vN\"; }\n";
        String imports = "import java.util.*;\nimport java.util.function.*;";
        start(view(HANDLER + both + render.replace("vN", "v1")).replace("import java.util.*;", imports), "ab v1 | h");
        String swapped =
                both.replace("\"a\"", "\"x\"").replace("\"b\"", "\"a\"").replace("\"x\"", "\"b\"");
        Javac.compile(
                src,
                classes,
                "app.View",
                view(HANDLER + swapped + render.replace("vN", "v2")).replace("import java.util.*;", imports));
        expectRestart("can't tell");
    }

    @Test
    void protectedMemberOfAnotherPackageInANewHelperRestarts() throws Exception {
        // The companion isn't a subclass, so it can't reach AbstractList.modCount.
        String list = "public int size() { return 0; } public String get(int i) { return null; }";
        start(
                view(HANDLER + list + """
                    public String render() { return "v1"; }
                    """)
                        .replace("public class View", "public class View extends AbstractList<String>"),
                " v1 | h");
        Javac.compile(
                src,
                classes,
                "app.View",
                view(HANDLER + list + """
                    public String render() { return "v2" + mods(); }
                    private int mods() { return modCount; }
                    """)
                        .replace("public class View", "public class View extends AbstractList<String>"));
        expectRestart("protected member java.util.AbstractList.modCount");
    }

    // ----------------------------------------------------------------------------------------------

    private void start(String viewSource, String expected) throws Exception {
        src = tmp.resolve("src");
        classes = tmp.resolve("classes");
        session = Files.createDirectories(tmp.resolve("session"));
        Javac.compile(src, classes, "app.View", viewSource);
        Javac.compile(src, classes, "app.Main", MAIN);
        Files.writeString(
                session.resolve(SessionLayout.CONFIG_FILE),
                SessionLayout.KEY_CLASSES_DIRS + "=" + classes.toString().replace("\\", "\\\\") + "\n");
        process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-javaagent:" + AgentJarLocator.locate(tmp) + "=" + session,
                        "-cp",
                        classes.toString(),
                        "app.Main")
                .redirectErrorStream(true)
                .start();
        Thread.ofVirtual().start(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(lines::add);
            } catch (Exception ignored) {
                // process ended
            }
        });
        pid = await(expected).split(" ")[0];
    }

    private void swap(String viewSource, String expected) throws Exception {
        Javac.compile(src, classes, "app.View", viewSource);
        String line = await(expected);
        assertEquals(pid, line.split(" ")[0], "hot swap must not restart the JVM: " + log());
        assertFalse(log().contains("restarting"), log());
    }

    private void expectRestart(String reason) throws Exception {
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "app did not exit for restart: " + log());
        assertTrue(Files.exists(session.resolve(SessionLayout.RESTART_MARKER)), "restart marker missing");
        assertLogged("restarting: structural change");
        assertLogged(reason);
    }

    private void assertLogged(String text) throws Exception {
        String log = log();
        assertTrue(log.contains(text), log);
    }

    private String log() throws Exception {
        Path file = session.resolve(SessionLayout.LOG_FILE);
        return Files.exists(file) ? Files.readString(file) : "";
    }

    private String await(String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line != null) {
                seen.add(line);
                if (line.endsWith(expected)) {
                    return line;
                }
            }
        }
        List<String> tail = seen.subList(Math.max(0, seen.size() - 15), seen.size());
        fail("never saw output ending with '" + expected + "'; last lines:\n" + String.join("\n", tail) + "\nlog:\n"
                + log());
        return null;
    }
}
