package io.github.mmallya775.tamboui.devtools.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/** Writes and compiles small test sources. */
public final class Javac {

    private Javac() {}

    /**
     * Compiles one class into {@code out}. The class files appear there whole, by atomic moves as the
     * supervisor makes them: an agent may be watching the directory.
     */
    public static void compile(Path src, Path out, String className, String source) throws IOException {
        Path file = src.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        Files.createDirectories(out);
        Path staging = Files.createTempDirectory(out.toAbsolutePath().getParent(), "staging");
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = javac.run(
                null,
                null,
                err,
                "-d",
                staging.toString(),
                "-cp",
                out + java.io.File.pathSeparator + Path.of("target/classes").toAbsolutePath(),
                file.toString());
        if (rc != 0) {
            throw new IllegalStateException("compilation failed: " + err);
        }
        List<Path> compiled;
        try (Stream<Path> files = Files.walk(staging)) {
            compiled = files.filter(Files::isRegularFile).toList();
        }
        for (Path classFile : compiled) {
            Path target = out.resolve(staging.relativize(classFile).toString());
            Files.createDirectories(target.getParent());
            Files.move(classFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /** Writes a source file of the class under {@code src}. */
    public static void write(Path src, String className, String source) throws IOException {
        Path file = src.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    /** Compiles every source under {@code src} in one javac run. */
    public static void compileAll(Path src, Path out) throws IOException {
        Files.createDirectories(out);
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("-d", out.toString()));
        try (var files = Files.walk(src)) {
            files.filter(f -> f.toString().endsWith(".java")).forEach(f -> args.add(f.toString()));
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new));
        if (rc != 0) {
            throw new IllegalStateException("compilation failed: " + err);
        }
    }
}
