package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Compiles source files into an output directory, in process, with the JDK compiler, against the
 * classes directory and the classpath.
 * Only the changed files are passed to javac; everything else is resolved from the classes
 * directory and the classpath (and, if newer, from the source path).
 */
final class SourceCompiler {

    /**
     * @param success    whether javac succeeded
     * @param firstError one-line summary of the first error, or null
     * @param report     full diagnostics text
     */
    record Result(boolean success, String firstError, String report) {}

    private final DevConfig config;
    private final JavaCompiler javac;

    SourceCompiler(DevConfig config) {
        this.config = config;
        this.javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            throw new IllegalStateException("No Java compiler available: run the dev session on a JDK, not a JRE");
        }
    }

    Result compile(List<Path> sources, Path outputDir) throws IOException {
        Files.createDirectories(outputDir);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Charset charset = Charset.forName(config.encoding);
        try (StandardJavaFileManager files = javac.getStandardFileManager(diagnostics, Locale.getDefault(), charset)) {
            List<String> options = new ArrayList<>();
            options.add("-d");
            options.add(outputDir.toString());
            options.add("-classpath");
            options.add(join(withClassesFirst(config.compileClasspath)));
            if (!config.sourceDirs.isEmpty()) {
                options.add("-sourcepath");
                options.add(join(config.sourceDirs));
            }
            if (config.release != null) {
                options.add("--release");
                options.add(config.release);
            }
            options.add("-encoding");
            options.add(config.encoding);
            options.add("-g");
            options.addAll(config.compilerArgs);

            StringWriter out = new StringWriter();
            Iterable<? extends JavaFileObject> units = files.getJavaFileObjectsFromPaths(sources);
            boolean ok =
                    javac.getTask(out, files, diagnostics, options, null, units).call();

            String report = diagnostics.getDiagnostics().stream()
                    .map(SourceCompiler::format)
                    .collect(Collectors.joining(System.lineSeparator()));
            if (!out.toString().isBlank()) {
                report = report + System.lineSeparator() + out;
            }
            String first = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .findFirst()
                    .map(SourceCompiler::summary)
                    .orElse(ok ? null : "javac failed");
            return new Result(ok, first, report);
        }
    }

    private List<Path> withClassesFirst(List<Path> classpath) {
        List<Path> result = new ArrayList<>();
        result.add(config.classesDir);
        for (Path p : classpath) {
            if (!p.equals(config.classesDir)) {
                result.add(p);
            }
        }
        return result;
    }

    private static String join(List<Path> paths) {
        return paths.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    }

    private static String format(Diagnostic<? extends JavaFileObject> d) {
        String where = d.getSource() == null ? "" : d.getSource().getName() + ":" + d.getLineNumber() + ": ";
        return d.getKind().toString().toLowerCase(Locale.ROOT) + ": " + where + d.getMessage(Locale.getDefault());
    }

    private static String summary(Diagnostic<? extends JavaFileObject> d) {
        String message = d.getMessage(Locale.getDefault()).lines().findFirst().orElse("");
        if (d.getSource() == null) {
            return message;
        }
        String name = Path.of(d.getSource().getName()).getFileName().toString();
        return name + ":" + d.getLineNumber() + ": " + message;
    }
}
