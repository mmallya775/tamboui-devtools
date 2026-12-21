package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
    /** Classes javac produced from each source during this session. */
    private final Map<Path, Set<String>> origins = new HashMap<>();
    /** Sources that annotation processors generated during this session, with what they came from. */
    private final Map<Path, Set<Path>> generatedFrom = new HashMap<>();
    /** Classes directory of each class in staging, from the source javac compiled it from. */
    private final Map<String, Path> routes = new HashMap<>();

    IncrementalBuild(DevConfig config, SourceCompiler compiler) {
        this.config = config;
        this.compiler = compiler;
        this.staging = config.sessionDir.resolve("staging");
    }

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
     * @param deleted sources that were deleted; their classes are removed from the classes
     *                directory right away
     */
    synchronized Outcome build(List<Path> saved, List<Path> deleted) throws IOException {
        Set<Path> batch = new LinkedHashSet<>(saved);
        try {
            return build(batch, deleted);
        } catch (IOException | RuntimeException | Error e) {
            // Nothing was compiled, or not published: keep the batch for the next build, as after
            // a compile error. Otherwise a file saved once would stay unapplied until saved again.
            failed.addAll(batch);
            throw e;
        }
    }

    /** @param batch the saved sources; what else gets compiled is added to it */
    private Outcome build(Set<Path> batch, List<Path> deleted) throws IOException {
        Set<String> removed = new LinkedHashSet<>();
        for (Path source : deleted) {
            removed.addAll(deleteClassesOf(source));
        }
        failed.removeIf(p -> !Files.isRegularFile(p));
        batch.addAll(failed);
        if (!removed.isEmpty()) {
            batch.addAll(dependentsOf(removed, Set.of()));
        }
        if (batch.isEmpty()) {
            return new Outcome(new SourceCompiler.Result(true, null, ""), List.of());
        }

        SourceCompiler.Result result = compiler.compile(List.copyOf(batch), clean(staging));
        generatedFrom.putAll(result.generated());
        Set<String> stale = Set.of();
        if (result.success()) {
            route(result.outputs());
            // Classes the batch no longer declares (a removed nested class, a second top-level
            // class) must vanish too, and whatever still uses them must fail to compile now
            // rather than at runtime: compile again without them on the classpath.
            stale = staleClasses(batch, result.outputs());
            Set<String> apiChanged = apiChanges();
            apiChanged.addAll(stale);
            Set<Path> dependents = apiChanged.isEmpty() ? Set.of() : dependentsOf(apiChanged, batch);
            if (!dependents.isEmpty() || !stale.isEmpty()) {
                batch.addAll(dependents);
                result = compiler.compile(List.copyOf(batch), clean(staging), stale);
                generatedFrom.putAll(result.generated());
                if (result.success()) {
                    route(result.outputs());
                }
            }
        }
        if (!result.success()) {
            failed.addAll(batch);
            return new Outcome(result, List.copyOf(batch));
        }
        failed.clear();
        publish();
        for (String name : stale) {
            Path file = publishedFile(name);
            for (Path classesDir : config.allClassesDirs()) {
                if (file.startsWith(classesDir)) {
                    deleteWithEmptyParents(file, classesDir);
                    break;
                }
            }
        }
        remember(result.outputs());
        return new Outcome(result, List.copyOf(batch));
    }

    /**
     * Published classes that came from one of {@code compiled} but were not produced again.
     */
    private Set<String> staleClasses(Set<Path> compiled, Map<Path, Set<String>> outputs) throws IOException {
        Set<String> stale = new LinkedHashSet<>();
        for (Path source : compiled) {
            Set<String> produced = outputs.getOrDefault(source.toAbsolutePath().normalize(), Set.of());
            for (String name : publishedClassesOf(source, produced)) {
                if (!produced.contains(name)) {
                    stale.add(name);
                }
            }
        }
        return stale;
    }

    /**
     * Classes in the classes directory compiled from {@code source}. Once javac compiled it in this
     * session, that is what it produced then. Before that (classes from the build that started the
     * session), the classes in its package whose class file names it as their source file.
     *
     * @param hints internal names known to come from the source, used to find its package
     */
    private Set<String> publishedClassesOf(Path source, Set<String> hints) throws IOException {
        Path key = source.toAbsolutePath().normalize();
        Set<String> known = origins.get(key);
        if (known != null) {
            Set<String> result = new LinkedHashSet<>();
            for (String name : known) {
                if (Files.isRegularFile(publishedFile(name))) {
                    result.add(name);
                }
            }
            return result;
        }
        Set<String> packages = new LinkedHashSet<>();
        for (String name : hints) {
            packages.add(packageOf(name));
        }
        relativeToSourceDir(key)
                .ifPresent(rel -> packages.add(
                        rel.getParent() == null
                                ? ""
                                : rel.getParent().toString().replace('\\', '/') + "/"));
        Path classesDir = moduleOf(key).classesDir();

        Set<String> result = new LinkedHashSet<>();
        String fileName = key.getFileName().toString();
        for (String pkg : packages) {
            Path dir = pkg.isEmpty() ? classesDir : classesDir.resolve(pkg);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(dir)) {
                for (Path classFile : files.toList()) {
                    String file = classFile.getFileName().toString();
                    if (!file.endsWith(".class") || !Files.isRegularFile(classFile)) {
                        continue;
                    }
                    if (declaredIn(classFile, fileName)) {
                        result.add(pkg + file.substring(0, file.length() - ".class".length()));
                    }
                }
            }
        }
        return result;
    }

    private static boolean declaredIn(Path classFile, String sourceFileName) throws IOException {
        try {
            return ClassApi.sourceFile(Files.readAllBytes(classFile))
                    .filter(sourceFileName::equals)
                    .isPresent();
        } catch (IllegalArgumentException e) {
            return false; // not a valid class file: not ours
        }
    }

    /**
     * Deletes the classes compiled from a deleted source, and what annotation processors generated
     * from it alone.
     *
     * @return the internal names of the deleted classes
     */
    private Set<String> deleteClassesOf(Path source) throws IOException {
        Set<String> deleted = publishedClassesOf(source, Set.of());
        Path classesDir = moduleOf(source.toAbsolutePath().normalize()).classesDir();
        for (String name : deleted) {
            deleteWithEmptyParents(classesDir.resolve(name + ".class"), classesDir);
        }
        Path key = source.toAbsolutePath().normalize();
        origins.remove(key);
        List<Path> orphans = new ArrayList<>();
        generatedFrom.forEach((file, from) -> {
            if (from.remove(key) && from.isEmpty()) {
                orphans.add(file);
            }
        });
        for (Path orphan : orphans) {
            generatedFrom.remove(orphan);
            Files.deleteIfExists(orphan);
            deleted.addAll(deleteClassesOf(orphan)); // other sources may be generated from it in turn
        }
        return deleted;
    }

    /**
     * Deletes a file from a classes directory, and the directories this leaves empty: otherwise
     * every renamed or deleted package would stay there, and be watched by the app's agent, until
     * the next clean build.
     */
    static void deleteWithEmptyParents(Path file, Path classesDir) throws IOException {
        Files.deleteIfExists(file);
        Path dir = file.getParent();
        while (dir != null && dir.startsWith(classesDir) && !dir.equals(classesDir)) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                return; // a linked folder is not ours to remove
            }
            try {
                Files.delete(dir);
            } catch (IOException e) {
                return; // still in use
            }
            dir = dir.getParent();
        }
    }

    private void remember(Map<Path, Set<String>> outputs) {
        origins.putAll(outputs);
    }

    private java.util.Optional<Path> relativeToSourceDir(Path source) {
        return config.allSourceDirs().stream()
                .filter(source::startsWith)
                .findFirst()
                .map(dir -> dir.relativize(source));
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** The module a source belongs to; the app module for sources outside every module. */
    private DevConfig.Module moduleOf(Path source) {
        for (DevConfig.Module module : config.modules) {
            if (module.sourceDirs().stream().anyMatch(source::startsWith)) {
                return module;
            }
        }
        // The same directories through another path (a symbolic link, such as macOS's /var).
        Path real = real(source);
        for (DevConfig.Module module : config.modules) {
            if (module.sourceDirs().stream().map(IncrementalBuild::real).anyMatch(real::startsWith)) {
                return module;
            }
        }
        return config.modules.getFirst();
    }

    /**
     * Records where each class javac just wrote belongs: the classes directory of its source's
     * module.
     */
    private void route(Map<Path, Set<String>> outputs) {
        routes.clear();
        outputs.forEach((source, names) -> {
            Path dir = moduleOf(source).classesDir();
            names.forEach(name -> routes.put(name, dir));
        });
    }

    /**
     * Where a class is (or goes) in the classes directories: where javac's last output was routed,
     * else the first classes directory that has it, else the app module's.
     */
    private Path publishedFile(String internalName) {
        Path dir = routes.get(internalName);
        if (dir == null) {
            dir = config.allClassesDirs().stream()
                    .filter(d -> Files.isRegularFile(d.resolve(internalName + ".class")))
                    .findFirst()
                    .orElse(config.classesDir);
        }
        return dir.resolve(internalName + ".class");
    }

    private static String packageOf(String internalName) {
        return internalName.substring(0, internalName.lastIndexOf('/') + 1);
    }

    /** Internal names of staged classes whose visible API differs from the published version. */
    private Set<String> apiChanges() throws IOException {
        Set<String> changed = new LinkedHashSet<>();
        for (Path staged : classFiles(staging)) {
            Path rel = staging.relativize(staged);
            Path published = publishedFile(internalName(rel));
            if (!Files.exists(published)) {
                continue; // a new class: nothing was compiled against it yet
            }
            if (!ClassApi.fingerprint(Files.readAllBytes(staged)).equals(fingerprint(published))) {
                changed.add(internalName(rel));
            }
        }
        return changed;
    }

    /** The published class's fingerprint, or null if it isn't a readable class file (then it changed). */
    private static String fingerprint(Path published) throws IOException {
        try {
            return ClassApi.fingerprint(Files.readAllBytes(published));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Sources of classes that may have been compiled against any of {@code classes}: those whose
     * class files refer to them, plus those that mention them by name (references to constants
     * leave no trace in the class file).
     */
    private Set<Path> dependentsOf(Set<String> classes, Set<Path> exclude) throws IOException {
        Set<Path> result = new LinkedHashSet<>();
        for (Path classesDir : config.allClassesDirs()) {
            for (Path classFile : classFiles(classesDir)) {
                String self = internalName(classesDir.relativize(classFile));
                if (classes.contains(self)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(classFile);
                try {
                    Set<String> refs = ClassApi.referencedClasses(bytes);
                    if (classes.stream().anyMatch(refs::contains)) {
                        sourceOf(self, bytes).ifPresent(result::add);
                    }
                } catch (IllegalArgumentException e) {
                    // Not a readable class file (half written by an IDE build): nothing depends on
                    // it. Its source, if any, is still found by name below.
                }
            }
        }
        Pattern names = namePattern(classes);
        if (names != null) {
            Charset charset = sourceCharset();
            for (Path source : javaFiles()) {
                byte[] text;
                try {
                    text = Files.readAllBytes(source);
                } catch (IOException e) {
                    // Unreadable (another user's file) or gone since the listing: javac couldn't
                    // compile it either, and it must not fail the build of the saved files.
                    continue;
                }
                // Decoded leniently: a byte the charset can't map only matters if it is in a name.
                if (names.matcher(new String(text, charset)).find()) {
                    result.add(source);
                }
            }
        }
        result.removeAll(exclude);
        return result;
    }

    /** The project's source encoding, as javac uses it; UTF-8 if the name is unknown. */
    private Charset sourceCharset() {
        try {
            return Charset.forName(config.encoding);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }

    private java.util.Optional<Path> sourceOf(String internalName, byte[] bytes) {
        int slash = internalName.lastIndexOf('/');
        String pkg = slash < 0 ? "" : internalName.substring(0, slash + 1);
        return ClassApi.sourceFile(bytes)
                .flatMap(file -> config.allSourceDirs().stream()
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
            Path rel = staging.relativize(staged);
            Path target = rel.toString().endsWith(".class")
                    ? publishedFile(internalName(rel))
                    : config.classesDir.resolve(rel);
            Files.createDirectories(target.getParent());
            try {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // staging on another file system (custom session dir)
                Files.copy(staged, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /**
     * The sources in the source roots, following linked folders as the watcher does (a change saved
     * there is compiled, so its users there must be found too). A folder that can't be read, or a
     * link back up the tree, is skipped.
     */
    private List<Path> javaFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : config.allSourceDirs()) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            Files.walkFileTree(
                    dir, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile()
                                    && file.getFileName().toString().endsWith(".java")) {
                                files.add(file);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException e) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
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
