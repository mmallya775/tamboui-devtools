package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Analysis;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Built;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.History;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.MovedIndex;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.MovedMethod;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Refusal;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Class-file level checks of what {@link SwapPlanner} accepts and what it builds. */
class SwapPlannerTest {

    @TempDir
    Path tmp;

    private final AtomicInteger versions = new AtomicInteger();

    private byte[] compile(String body) throws Exception {
        Path dir = tmp.resolve("v" + versions.incrementAndGet());
        String source = "package app;\nimport java.util.*;\nimport java.util.function.*;\n" + body;
        Javac.compile(dir.resolve("src"), dir.resolve("out"), "app.View", source);
        return Files.readAllBytes(dir.resolve("out/app/View.class"));
    }

    private static Analysis analyze(byte[] v1, byte[] v2) {
        return SwapPlanner.analyze(History.loaded(v1), v2);
    }

    private static Built build(Analysis a) {
        return SwapPlanner.build(
                a,
                MovedIndex.of(Map.of(a.host(), List.copyOf(a.moved().keySet()))),
                CompanionAccess.ANY,
                "app/View$$C",
                ClassFile.of());
    }

    private static int flags(byte[] bytes, String method) {
        return ClassFile.of().parse(bytes).methods().stream()
                .filter(m -> m.methodName().equalsString(method))
                .findFirst()
                .orElseThrow()
                .flags()
                .flagsMask();
    }

    private static Set<String> members(byte[] bytes) {
        ClassModel m = ClassFile.of().parse(bytes);
        Set<String> s = new TreeSet<>();
        m.methods()
                .forEach(
                        x -> s.add(x.methodName().stringValue() + x.methodType().stringValue()));
        m.fields()
                .forEach(x ->
                        s.add(x.fieldName().stringValue() + " " + x.fieldType().stringValue()));
        return s;
    }

    @Test
    void bodyChangeKeepsTheShape() throws Exception {
        Analysis a = analyze(
                compile("public class View { String r() { return \"a\"; } }"),
                compile("public class View { String r() { return \"b\"; } }"));
        assertTrue(a.sameShape());
    }

    @Test
    void addedLambdaMovesToTheCompanionAndTheHostKeepsItsShape() throws Exception {
        byte[] v1 = compile("public class View { List<String> r(List<String> l) { return l; } }");
        byte[] v2 = compile("""
            public class View {
                List<String> r(List<String> l) { return l.stream().map(s -> s + "!").toList(); }
            }
            """);
        Analysis a = analyze(v1, v2);
        assertFalse(a.sameShape());
        assertEquals(1, a.moved().size());
        MovedMethod m = a.moved().keySet().iterator().next();
        assertTrue(m.name().startsWith("lambda$r$"), m.name());
        assertTrue(m.isStatic());

        Built built = build(a);
        assertEquals(members(v1), members(built.hostBytes()));
        assertNotNull(built.companionBytes());
        Set<String> companion = members(built.companionBytes());
        assertEquals(2, companion.size(), companion.toString()); // implementation + lambda bridge
        assertTrue(linkerCalls(built.hostBytes(), "r").contains("lambda"), "lambda factory not relinked");
    }

    @Test
    void instanceHelperTakesTheReceiverAsFirstParameter() throws Exception {
        byte[] v1 = compile("public class View { int n; String r() { return \"\"; } }");
        byte[] v2 = compile(
                "public class View { int n; String r() { return f(); } private String f() { return \"\" + n; } }");
        Analysis a = analyze(v1, v2);
        MovedMethod m = a.moved().keySet().iterator().next();
        assertEquals("f", m.name());
        assertFalse(m.isStatic());
        assertEquals("(Lapp/View;)Ljava/lang/String;", m.companionType().descriptorString());
        Built built = build(a);
        assertEquals(members(v1), members(built.hostBytes()));
        assertTrue(linkerCalls(built.hostBytes(), "r").contains("call"));
    }

    @Test
    void removedPrivateMethodsAreKeptForOldCallers() throws Exception {
        byte[] v1 = compile("public class View { String r() { return f(); } private String f() { return \"f\"; } }");
        byte[] v2 = compile("public class View { String r() { return \"\"; } }");
        Analysis a = analyze(v1, v2);
        assertEquals(1, a.keptMethods().size());
        assertEquals(members(v1), members(build(a).hostBytes()));
    }

    @Test
    void privateHelperMadeStaticMovesToTheCompanion() throws Exception {
        // An IDE's "make static" on a helper: same name and descriptor, other kind. The JVM can't
        // change a method's modifiers, so the static version is a new method.
        byte[] v1 = compile(
                "public class View { String r() { return f(\"a\"); } private String f(String s) { return s; } }");
        byte[] v2 = compile("public class View { String r() { return f(\"a\"); } private static String f(String s) {"
                + " return s + s; } }");
        Analysis a = analyze(v1, v2);
        MovedMethod m = a.moved().keySet().iterator().next();
        assertEquals("f", m.name());
        assertTrue(m.isStatic());
        assertEquals(1, a.keptMethods().size());
        Built built = build(a);
        assertEquals(members(v1), members(built.hostBytes()));
        assertEquals(flags(v1, "f"), flags(built.hostBytes(), "f"));
        assertTrue(linkerCalls(built.hostBytes(), "r").contains("call"));
    }

    @Test
    void modifiersWithoutRuntimeMeaningKeepTheJvmVersion() throws Exception {
        byte[] v1 = compile("public class View { String r(String[] a) { return f(a); } private String f(String[] a) {"
                + " return a[0]; } }");
        byte[] v2 =
                compile("public class View { String r(String... a) { return f(a); } private final String f(String..."
                        + " a) { return a[0] + a.length; } }");
        Analysis a = analyze(v1, v2);
        assertTrue(a.moved().isEmpty());
        assertFalse(a.sameShape());
        byte[] host = build(a).hostBytes();
        assertEquals(flags(v1, "f"), flags(host, "f"));
        assertEquals(flags(v1, "r"), flags(host, "r"));
    }

    @Test
    void modifierChangesWithRuntimeMeaningAreRefused() throws Exception {
        byte[] v1 = compile("public class View { private void p() {} public void q() {} }");
        Refusal r = assertThrows(
                Refusal.class,
                () -> analyze(
                        v1, compile("public class View { private synchronized void p() {} public" + " void q() {} }")));
        assertTrue(r.getMessage().contains("modifiers of p()V"), r.getMessage());
        assertThrows(
                Refusal.class,
                () -> analyze(v1, compile("public class View { private void p() {} public final void q() {} }")));
        assertThrows(
                Refusal.class,
                () -> analyze(v1, compile("public class View { private void p() {} public static void q() {} }")));
    }

    @Test
    void addedConstantsAreDropped() throws Exception {
        byte[] v1 = compile("public class View { String r() { return \"\"; } }");
        byte[] v2 = compile("public class View { private static final String T = \"t\"; String r() { return T; } }");
        Analysis a = analyze(v1, v2);
        assertEquals(Set.of("T"), a.droppedFields());
        assertEquals(members(v1), members(build(a).hostBytes()));
    }

    @Test
    void otherStructuralChangesAreRefused() throws Exception {
        byte[] v1 = compile("public class View { String r() { return \"\"; } }");
        assertThrows(
                Refusal.class, () -> analyze(v1, compile("public class View { int x; String r() { return \"\"; } }")));
        assertThrows(
                Refusal.class,
                () -> analyze(
                        v1,
                        compile("public class View { static final Object O = new Object(); String r() { return \"\"; }"
                                + " }")));
        assertThrows(
                Refusal.class,
                () -> analyze(v1, compile("public class View { String r() { return \"\"; } public void added() {} }")));
        assertThrows(
                Refusal.class,
                () -> analyze(
                        v1,
                        compile("public class View { String r() { return \"\"; } private synchronized void s() {} }")));
        byte[] withPublic = compile("public class View { String r() { return \"\"; } public void gone() {} }");
        assertThrows(Refusal.class, () -> analyze(withPublic, v1));
    }

    @Test
    void changedStaticInitializersAreRefused() throws Exception {
        // The JVM never runs a static initializer again, so the class would keep the old values.
        byte[] v1 = compile(
                "public class View { static final List<String> L = List.of(\"a\"); String r() { return L.get(0); } }");
        Refusal r = assertThrows(
                Refusal.class,
                () -> analyze(
                        v1,
                        compile("public class View { static final List<String> L = List.of(\"b\");"
                                + " String r() { return L.get(0); } }")));
        assertTrue(r.getMessage().contains("static initializer"), r.getMessage());
        assertFalse(r.enhancedRedefinitionHelps(), "the JetBrains Runtime doesn't run it again either");
        // Moved lines and edits elsewhere leave it alone.
        analyze(
                v1,
                compile("\n\npublic class View {\n static final List<String> L = List.of(\"a\");"
                        + " String r() { return L.get(0) + 1; } }"));
    }

    @Test
    void codeRunByTheStaticInitializerIsPartOfIt() throws Exception {
        // A lambda may run while the initializer computes a value (Stream.map), and a helper builds
        // one: either way the static field keeps what the old code computed.
        String v1 = """
            public class View {
                static final List<String> L = Stream.of("a").map(s -> s + "1").toList();
                static final String S = make();
                private static String make() { return "m1"; }
                String r() { return L + S; }
                Supplier<String> h() { return () -> "h1"; }
            }
            """;
        byte[] old = compile(v1.replace("Stream", "java.util.stream.Stream"));
        for (String edit : List.of("s + \"2\"", "\"m2\"")) {
            String changed = v1.replace(edit.contains("m2") ? "\"m1\"" : "s + \"1\"", edit);
            Refusal r = assertThrows(
                    Refusal.class, () -> analyze(old, compile(changed.replace("Stream", "java.util.stream.Stream"))));
            assertTrue(r.getMessage().contains("static initializer"), r.getMessage());
        }
        // Lambdas and methods the initializer doesn't use are free to change.
        analyze(old, compile(v1.replace("\"h1\"", "\"h2\"").replace("Stream", "java.util.stream.Stream")));
    }

    @Test
    void initializersStayTheSameWhenTheConstantPoolGrows() throws Exception {
        // Past 255 constants javac loads them with ldc_w instead of ldc: the same code all the same.
        String v1 = """
            public class View {
                static final List<String> L = List.of("a");
                private final Supplier<String> s = () -> "b";
                private final String t = s.get();
                String r() { return L.get(0) + t; }
            }
            """;
        StringBuilder many = new StringBuilder("private Object many() { return new String[] {\"c\"");
        for (int i = 0; i < 300; i++) {
            many.append(", \"c").append(i).append('"');
        }
        many.append("}; }\n");
        byte[] old = compile(v1);
        analyze(old, compile(v1.replace("String r()", many + "String r()")));
    }

    @Test
    void debugInformationIsNotCode() throws Exception {
        // The build may compile without -g (no local variable table), the session always with it.
        String source = """
            package app;
            public class View {
                static final int N;
                static { int x = 2; N = x * 2; }
                private final int m;
                View() { int y = N; m = y + 1; }
                String r() { int z = m; return "" + z; }
            }
            """;
        Path src = Files.createDirectories(tmp.resolve("g/src/app"));
        Files.writeString(src.resolve("View.java"), source);
        byte[][] versions = new byte[2][];
        for (int i = 0; i < 2; i++) {
            Path out = Files.createDirectories(tmp.resolve("g/out" + i));
            List<String> args = new java.util.ArrayList<>(List.of("-d", out.toString()));
            if (i == 1) {
                args.add("-g");
            }
            args.add(src.resolve("View.java").toString());
            assertEquals(
                    0,
                    javax.tools.ToolProvider.getSystemJavaCompiler()
                            .run(null, null, null, args.toArray(String[]::new)));
            versions[i] = Files.readAllBytes(out.resolve("app/View.class"));
        }
        analyze(versions[0], versions[1]);
        analyze(versions[1], versions[0]);
    }

    @Test
    void anonymousClassesKeepWhereTheyAreDeclared() throws Exception {
        String a = "Runnable a() { return new Runnable() { public void run() { System.out.println(1); } }; }";
        String b = "Runnable b() { return new Runnable() { public void run() { System.out.println(2); } }; }";
        Path one = tmp.resolve("one");
        Path two = tmp.resolve("two");
        Javac.compile(
                one.resolve("src"), one.resolve("out"), "app.View", "package app; public class View { " + a + b + " }");
        Javac.compile(
                two.resolve("src"), two.resolve("out"), "app.View", "package app; public class View { " + b + a + " }");
        byte[] v1 = Files.readAllBytes(one.resolve("out/app/View$1.class"));
        byte[] v2 = Files.readAllBytes(two.resolve("out/app/View$1.class"));
        Refusal r = assertThrows(Refusal.class, () -> analyze(v1, v2));
        assertTrue(r.getMessage().contains("now declared in"), r.getMessage());
        assertFalse(r.enhancedRedefinitionHelps());
    }

    @Test
    void movedCodeCannotCallSuper() throws Exception {
        byte[] v1 = compile("public class View { String r() { return \"\"; } }");
        byte[] v2 = compile(
                "public class View { String r() { return s(); } private String s() { return super.toString(); } }");
        Refusal r = assertThrows(Refusal.class, () -> build(analyze(v1, v2)));
        assertTrue(r.getMessage().contains("super"), r.getMessage());
    }

    @Test
    void renumberedLambdasGetTheirJvmNamesBack() throws Exception {
        byte[] v1 = compile("""
            public class View {
                Supplier<String> handler() { return () -> "h1"; }
            }
            """);
        byte[] v2 = compile("""
            public class View {
                Supplier<String> handler() { Runnable r = () -> {}; r.run(); return () -> "h1"; }
            }
            """);
        Analysis a = analyze(v1, v2);
        String jvmName = ClassFile.of().parse(v1).methods().stream()
                .filter(SwapPlanner::isLambda)
                .findFirst()
                .orElseThrow()
                .methodName()
                .stringValue();
        // The supplier keeps the JVM name of the old supplier; the runnable is new.
        String supplier = lambdaOfType(v2, "()Ljava/lang/String;");
        assertEquals(jvmName, a.renames().get(supplier), a.renames().toString());
        assertEquals(1, a.moved().size());
        assertEquals("()V", a.moved().keySet().iterator().next().desc());
    }

    private static String lambdaOfType(byte[] bytes, String desc) {
        return ClassFile.of().parse(bytes).methods().stream()
                .filter(m ->
                        SwapPlanner.isLambda(m) && m.methodType().stringValue().equals(desc))
                .findFirst()
                .orElseThrow()
                .methodName()
                .stringValue();
    }

    /** Names of the HotSwapLinker bootstraps used in a method. */
    private static String linkerCalls(byte[] bytes, String method) {
        StringBuilder s = new StringBuilder();
        for (MethodModel m : ClassFile.of().parse(bytes).methods()) {
            if (m.methodName().equalsString(method)) {
                for (CodeElement e : m.code().orElseThrow()) {
                    if (e instanceof InvokeDynamicInstruction d
                            && d.bootstrapMethod().owner().displayName().equals("HotSwapLinker")) {
                        s.append(d.bootstrapMethod().methodName()).append(' ');
                    }
                }
            }
        }
        return s.toString();
    }
}
