package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which edits change a class's API fingerprint, i.e. make the supervisor recompile its users. */
class ClassApiTest {

    @TempDir
    Path work;

    private int version;

    @Test
    void supertypesAndSignaturesArePartOfTheApi() throws Exception {
        assertChanged("public class A { }", "public class A implements Runnable { public void run() { } }");
        assertChanged("public class A<T> { }", "public class A<T extends Number> { }");
        assertChanged(
                "public class A { public java.util.List<String> l; }",
                "public class A { public java.util.List<Integer> l; }");
        assertChanged(
                "public class A { public java.util.List<String> m() { return null; } }",
                "public class A { public java.util.List<Integer> m() { return null; } }");
        assertChanged(
                "public class A { public void m() { } }",
                "public class A { public void m() throws java.io.IOException { } }");
        assertChanged(
                "public sealed interface A permits A.X { final class X implements A { } }",
                "public sealed interface A permits A.X, A.Y { final class X implements A { } final class Y implements"
                        + " A { } }");
        assertChanged("public record A(int x) { }", "public record A(long x) { }");
        assertChanged(
                "public class A { public static final int K = 1; }",
                "public class A { public static final int K = 2; }");
    }

    @Test
    void bodiesAndPrivateMembersAreNot() throws Exception {
        assertSame(
                "public class A { public int m() { return 1; } }",
                "public class A { public int m() { return 2; } private int helper; private void h() { } }");
    }

    private void assertChanged(String before, String after) throws Exception {
        assertNotEquals(fingerprint(before), fingerprint(after), before + "  ->  " + after);
    }

    private void assertSame(String before, String after) throws Exception {
        assertEquals(fingerprint(before), fingerprint(after), before + "  ->  " + after);
    }

    private String fingerprint(String source) throws Exception {
        Path out = work.resolve("out" + ++version);
        Javac.compile(work.resolve("src" + version), out, "p.A", "package p; " + source);
        return ClassApi.fingerprint(Files.readAllBytes(out.resolve("p/A.class")));
    }
}
