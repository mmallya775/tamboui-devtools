package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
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
     * @param outputs    internal names of the classes javac wrote, by the source they came from
     */
    record Result(boolean success, String firstError, String report, Map<Path, Set<String>> outputs) {

        Result(boolean success, String firstError, String report) {
            this(success, firstError, report, Map.of());
        }
    }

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
        return compile(sources, outputDir, Set.of());
    }

    /**
     * @param hidden internal names of classes on the classpath that javac must not see: classes
     *               that no longer have a source but are still in the classes directory
     */
    Result compile(List<Path> sources, Path outputDir, Set<String> hidden) throws IOException {
        Files.createDirectories(outputDir);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Charset charset = Charset.forName(config.encoding);
        try (StandardJavaFileManager standard =
                        javac.getStandardFileManager(diagnostics, Locale.getDefault(), charset);
                RecordingFileManager files = new RecordingFileManager(standard, hidden)) {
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
            Iterable<? extends JavaFileObject> units = standard.getJavaFileObjectsFromPaths(sources);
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
            return new Result(ok, first, report, files.outputs());
        }
    }

    /**
     * Records which source each class file comes from (javac passes it as the "sibling"), and
     * hides classes from the classpath.
     */
    private static final class RecordingFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {

        private final Set<String> hiddenBinaryNames;
        private final Map<Path, Set<String>> outputs = new HashMap<>();

        RecordingFileManager(StandardJavaFileManager standard, Set<String> hidden) {
            super(standard);
            this.hiddenBinaryNames = new HashSet<>();
            hidden.forEach(name -> hiddenBinaryNames.add(name.replace('/', '.')));
        }

        @Override
        public JavaFileObject getJavaFileForOutput(
                Location location, String className, JavaFileObject.Kind kind, FileObject sibling) throws IOException {
            if (kind == JavaFileObject.Kind.CLASS && sibling != null) {
                try {
                    Path source = fileManager.asPath(sibling).toAbsolutePath().normalize();
                    outputs.computeIfAbsent(source, k -> new LinkedHashSet<>()).add(className.replace('.', '/'));
                } catch (UnsupportedOperationException | IllegalArgumentException e) {
                    // not a file on disk
                }
            }
            return super.getJavaFileForOutput(location, className, kind, sibling);
        }

        @Override
        public Iterable<JavaFileObject> list(
                Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse)
                throws IOException {
            Iterable<JavaFileObject> all = super.list(location, packageName, kinds, recurse);
            if (hiddenBinaryNames.isEmpty() || location != StandardLocation.CLASS_PATH) {
                return all;
            }
            List<JavaFileObject> visible = new ArrayList<>();
            for (JavaFileObject file : all) {
                if (file.getKind() != JavaFileObject.Kind.CLASS
                        || !hiddenBinaryNames.contains(inferBinaryName(location, file))) {
                    visible.add(file);
                }
            }
            return visible;
        }

        Map<Path, Set<String>> outputs() {
            return Map.copyOf(outputs);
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
