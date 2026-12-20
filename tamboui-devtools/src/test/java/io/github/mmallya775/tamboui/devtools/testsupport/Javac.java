package io.github.mmallya775.tamboui.devtools.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/** Writes and compiles small test sources. */
public final class Javac {

    private Javac() {}

    public static void compile(Path src, Path out, String className, String source) throws IOException {
        Path file = src.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        Files.createDirectories(out);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = javac.run(
                null,
                null,
                err,
                "-d",
                out.toString(),
                "-cp",
                out + java.io.File.pathSeparator + Path.of("target/classes").toAbsolutePath(),
                file.toString());
        if (rc != 0) {
            throw new IllegalStateException("compilation failed: " + err);
        }
    }
}
