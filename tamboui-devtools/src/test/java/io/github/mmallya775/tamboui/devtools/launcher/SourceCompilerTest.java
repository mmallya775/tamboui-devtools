package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceCompilerTest {

    @TempDir
    Path project;

    @Test
    void compilesOnlyTheGivenFileAgainstExistingClasses() throws Exception {
        Path src = project.resolve("src");
        Path classes = project.resolve("classes");
        Path a = write(src, "p/A.java", "package p; public class A { public static int x() { return 1; } }");
        Path b = write(src, "p/B.java", "package p; public class B { int y() { return A.x(); } }");
        SourceCompiler compiler = new SourceCompiler(DevConfig.builder()
                .mainClass("p.B")
                .classesDir(classes)
                .sourceDirs(List.of(src))
                .release("25")
                .build());

        SourceCompiler.Result first = compiler.compile(List.of(a, b), classes);
        assertTrue(first.success(), first.report());

        Files.writeString(b, "package p; public class B { int y() { return A.x() + 1; } }");
        SourceCompiler.Result second = compiler.compile(List.of(b), classes);
        assertTrue(second.success(), second.report());
        assertTrue(Files.exists(classes.resolve("p/B.class")));
    }

    @Test
    void reportsTheFirstErrorOnOneLine() throws Exception {
        Path src = project.resolve("src");
        Path broken = write(src, "p/C.java", "package p;\npublic class C {\n  int z() { return missing(); }\n}\n");
        SourceCompiler compiler = new SourceCompiler(DevConfig.builder()
                .mainClass("p.C")
                .classesDir(project.resolve("classes"))
                .sourceDirs(List.of(src))
                .build());

        SourceCompiler.Result result = compiler.compile(List.of(broken), project.resolve("classes"));
        assertFalse(result.success());
        assertTrue(result.firstError().startsWith("C.java:3: cannot find symbol"), result.firstError());
        assertEquals(1, result.firstError().lines().count());
    }

    private static Path write(Path root, String rel, String content) throws Exception {
        Path file = root.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }
}
