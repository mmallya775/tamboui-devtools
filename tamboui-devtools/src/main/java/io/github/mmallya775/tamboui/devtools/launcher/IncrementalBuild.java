package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Compiles saved sources into the classes directory without leaving it inconsistent.
 * <ul>
 *     <li>Output goes to a staging directory first and is only copied over when the whole batch
 *     compiled, so the agent never sees half of a change.</li>
 *     <li>When the visible API of a recompiled class changed (members, signatures, constant
 *     values), the classes that depend on it are recompiled too: otherwise a renamed method would
 *     only fail at runtime, and a changed {@code static final} constant would never show up,
 *     since javac copies constant values into the classes that use them.</li>
 *     <li>Sources that failed to compile are retried with every later batch until they compile,
 *     so an unrelated successful save does not hide their error.</li>
 * </ul>
 */
final class IncrementalBuild {

    /**
     * @param result   javac outcome of the last pass
     * @param compiled every source that was compiled (saved, retried and dependent ones)
     */
    record Outcome(SourceCompiler.Result result, List<Path> compiled) {}

    private final DevConfig config;
    private final SourceCompiler compiler;
    private final Path staging;
    private final Set<Path> failed = new LinkedHashSet<>();

    IncrementalBuild(DevConfig config, SourceCompiler compiler) {
        this.config = config;
        this.compiler = compiler;
        this.staging = config.sessionDir.resolve("staging");
    }

    /**
     * Compiles a throwaway class in the background, so that javac's classes are loaded and
     * JIT-compiled before the first real save instead of during it.
     */
    /**
     * Compiles a throwaway class in the background, so the first real compile doesn't pay for
     * loading javac (and any annotation processors).
     *
     * @return the warm-up thread
     */
    Thread warmUp() {
        Thread thread = new Thread(
                () -> {
                    try {
                        Path dir = clean(config.sessionDir.resolve("warmup"));
                        Path source = dir.resolve("Warmup.java");
                        Files.writeString(
                                source, "class Warmup { String s() { return java.util.List.of(1).toString(); } }");
                        compiler.compile(List.of(source), dir.resolve("out"));
                        clean(dir);
                        Files.delete(dir);
                    } catch (IOException | RuntimeException ignored) {
                        // only an optimisation
                    }
                },
                "tamboui-dev-javac-warmup");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
        return thread;
    }

    /**
     * Whether compiles run annotation processors. Processors load into this JVM and may print
     * one-time JDK warnings (Lombok: sun.misc.Unsafe), which must not land on the app's screen.
     */
    boolean runsAnnotationProcessors() {
        return config.compilerArgs.stream()
                .anyMatch(arg -> arg.equals("-processorpath")
                        || arg.equals("--processor-path")
                        || arg.equals("--processor-module-path")
                        || arg.equals("-processor")
                        || arg.equals("-proc:full")
                        || arg.equals("-proc:only"));
    }

    /**
     * @param saved   sources that were added or modified
     * @param removed internal names of classes whose source was deleted (already removed from
     *                the classes directory)
     */
    synchronized Outcome build(List<Path> saved, Set<String> removed) throws IOException {
        Set<Path> batch = new LinkedHashSet<>(saved);
        failed.removeIf(p -> !Files.isRegularFile(p));
        batch.addAll(failed);
        if (!removed.isEmpty()) {
            batch.addAll(dependentsOf(removed, Set.of()));
        }
        if (batch.isEmpty()) {
            return new Outcome(new SourceCompiler.Result(true, null, ""), List.of());
        }

        SourceCompiler.Result result = compiler.compile(List.copyOf(batch), clean(staging));
        if (result.success()) {
            Set<String> apiChanged = apiChanges();
            if (!apiChanged.isEmpty()) {
                Set<Path> dependents = dependentsOf(apiChanged, batch);
                if (!dependents.isEmpty()) {
                    batch.addAll(dependents);
                    result = compiler.compile(List.copyOf(batch), clean(staging));
                }
            }
        }
        if (!result.success()) {
            failed.addAll(batch);
            return new Outcome(result, List.copyOf(batch));
        }
        failed.clear();
        publish();
        return new Outcome(result, List.copyOf(batch));
    }

    /** Internal names of staged classes whose visible API differs from the published version. */
    private Set<String> apiChanges() throws IOException {
        Set<String> changed = new LinkedHashSet<>();
        for (Path staged : classFiles(staging)) {
            Path rel = staging.relativize(staged);
            Path published = config.classesDir.resolve(rel);
            if (!Files.exists(published)) {
                continue; // a new class: nothing was compiled against it yet
            }
            if (!ClassApi.fingerprint(Files.readAllBytes(staged))
                    .equals(ClassApi.fingerprint(Files.readAllBytes(published)))) {
                changed.add(internalName(rel));
            }
        }
        return changed;
    }

    /**
     * Sources of classes that may have been compiled against any of {@code classes}: those whose
     * class files refer to them, plus those that mention them by name (references to constants
     * leave no trace in the class file).
     */
    private Set<Path> dependentsOf(Set<String> classes, Set<Path> exclude) throws IOException {
        Set<Path> result = new LinkedHashSet<>();
        for (Path classFile : classFiles(config.classesDir)) {
            String self = internalName(config.classesDir.relativize(classFile));
            if (classes.contains(self)) {
                continue;
            }
            byte[] bytes = Files.readAllBytes(classFile);
            Set<String> refs = ClassApi.referencedClasses(bytes);
            if (classes.stream().anyMatch(refs::contains)) {
                sourceOf(self, bytes).ifPresent(result::add);
            }
        }
        Pattern names = namePattern(classes);
        if (names != null) {
            for (Path source : javaFiles()) {
                if (names.matcher(Files.readString(source)).find()) {
                    result.add(source);
                }
            }
        }
        result.removeAll(exclude);
        return result;
    }

    private java.util.Optional<Path> sourceOf(String internalName, byte[] bytes) {
        int slash = internalName.lastIndexOf('/');
        String pkg = slash < 0 ? "" : internalName.substring(0, slash + 1);
        return ClassApi.sourceFile(bytes)
                .flatMap(file -> config.sourceDirs.stream()
                        .map(dir -> dir.resolve(pkg + file))
                        .filter(Files::isRegularFile)
                        .findFirst());
    }

    /** Matches the simple names of the classes as whole words, ignoring anonymous classes. */
    private static Pattern namePattern(Set<String> classes) {
        Set<String> simple = new LinkedHashSet<>();
        for (String name : classes) {
            String last = name.substring(name.lastIndexOf('/') + 1);
            for (String part : last.split("\\$")) {
                if (!part.isEmpty() && !Character.isDigit(part.charAt(0))) {
                    simple.add(Pattern.quote(part));
                }
            }
        }
        return simple.isEmpty() ? null : Pattern.compile("\\b(" + String.join("|", simple) + ")\\b");
    }

    /**
     * Moves the staged files into the classes directory. Each file appears there in one atomic
     * step, and no temporary files are created in the directory the agent is watching.
     */
    private void publish() throws IOException {
        for (Path staged : allFiles(staging)) {
            Path target = config.classesDir.resolve(staging.relativize(staged));
            Files.createDirectories(target.getParent());
            try {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // staging on another file system (custom session dir)
                Files.copy(staged, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private List<Path> javaFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : config.sourceDirs) {
            for (Path p : allFiles(dir)) {
                if (p.getFileName().toString().endsWith(".java")) {
                    files.add(p);
                }
            }
        }
        return files;
    }

    private static List<Path> classFiles(Path dir) throws IOException {
        return allFiles(dir).stream()
                .filter(p -> p.getFileName().toString().endsWith(".class"))
                .toList();
    }

    private static List<Path> allFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static Path clean(Path dir) throws IOException {
        if (Files.exists(dir)) {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
        return Files.createDirectories(dir);
    }

    private static String internalName(Path relativeClassFile) {
        String s = relativeClassFile.toString().replace('\\', '/');
        return s.substring(0, s.length() - ".class".length());
    }
}
