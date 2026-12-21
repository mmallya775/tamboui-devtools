package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Analysis;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Built;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.History;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.MovedIndex;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.MovedMethod;
import io.github.mmallya775.tamboui.devtools.agent.SwapPlanner.Refusal;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Lets the agent hot-swap changes that add or remove lambdas and private helper methods, or add
 * constants, on a JVM that only redefines method bodies (see {@link SwapPlanner} for how).
 * <p>
 * As a {@link ClassFileTransformer} it remembers the bytes of every application class when it
 * loads, so later versions can be compared with the shape the JVM has. It also rewrites classes
 * loaded after a swap that call methods the swap moved.
 */
final class StructuralSwap implements ClassFileTransformer {

    /**
     * Classes ready for {@code redefineClasses}; {@code commit} must run once it succeeded, and
     * {@code rollback} if it failed.
     */
    record Batch(List<ClassDefinition> definitions, Runnable commit, Runnable rollback, List<String> notes) {}

    private static final AtomicInteger COMPANIONS = new AtomicInteger();

    /** An app may load code from ever new places (plugins, scripts compiled to temporary jars). */
    private static final int MAX_LOCATIONS = 1_000;

    private final List<Path> classesDirs;
    private final AgentLogger log;
    private final Map<ClassLoader, Map<String, History>> histories = new WeakHashMap<>();
    private final Map<String, Optional<Path>> locations = new ConcurrentHashMap<>();
    private final Consumer<String> restart;
    private volatile Map<String, List<MovedMethod>> moved = Map.of();
    /** Set while {@link #prepare} has published moved methods it may still take back. */
    private volatile boolean preparing;
    /** A class was linked to moved methods while {@link #preparing}. */
    private volatile boolean linkedWhilePreparing;

    /**
     * @param classesDirs the app's compiled-class directories
     * @param log         agent log
     * @param restart     asks for a restart, with the reason; called when a class loaded after a swap
     *                    can't be linked to the methods the swap moved
     */
    StructuralSwap(List<Path> classesDirs, AgentLogger log, Consumer<String> restart) {
        this.classesDirs = classesDirs.stream().map(StructuralSwap::real).toList();
        this.log = log;
        this.restart = restart;
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (loader == null
                || className == null
                || classBeingRedefined != null
                || !isAppClass(className, protectionDomain)) {
            return null;
        }
        byte[] rewritten = null;
        Map<String, List<MovedMethod>> current = moved;
        if (!current.isEmpty()) {
            try {
                rewritten = SwapPlanner.rewriteReferences(classfileBuffer, MovedIndex.of(current), classFile(loader));
            } catch (Throwable t) {
                // Loaded as compiled, its calls to moved methods would fail with a linkage error when
                // they run. Only a restart can make it consistent again.
                restart.accept(className + " can't be linked to methods added by hot swap: " + t.getMessage());
                return null;
            }
        }
        try {
            History h = History.loaded(classfileBuffer);
            if (rewritten != null) {
                if (preparing) {
                    linkedWhilePreparing = true;
                }
                h = new History(rewritten, h.lastBytes(), h.renames(), h.lambdaNamesUsed());
                log.info("linked " + className + " to methods added by hot swap");
            }
            synchronized (histories) {
                histories.computeIfAbsent(loader, l -> new HashMap<>()).put(className, h);
            }
            return rewritten;
        } catch (Throwable t) {
            log.info("could not prepare " + className + " for hot swap: " + t);
            return null;
        }
    }

    private boolean isAppClass(String className, ProtectionDomain pd) {
        CodeSource source = pd == null ? null : pd.getCodeSource();
        if (source == null || source.getLocation() == null) {
            return false;
        }
        Optional<Path> dir = classesDirAt(source.getLocation().toString());
        // Lambda proxies share their host's protection domain, but have no class file.
        return dir.isPresent() && Files.isRegularFile(dir.get().resolve(className + ".class"));
    }

    int rememberedLocations() {
        return locations.size();
    }

    private Optional<Path> classesDirAt(String location) {
        if (locations.size() >= MAX_LOCATIONS) {
            locations.clear();
        }
        return locations.computeIfAbsent(location, this::classesDir);
    }

    private Optional<Path> classesDir(String location) {
        try {
            Path path = real(Path.of(URI.create(location)));
            return classesDirs.contains(path) ? Optional.of(path) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The path with symbolic links resolved: the JVM may report a class's location through another
     * path than the configured one (macOS: /var is a link to /private/var).
     */
    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * Writes rewritten classes with a constant pool of only what they use. By default a rewritten host
     * would keep the constants of the methods that moved, and the JVM, which only ever adds to a
     * class's pool when it redefines the class, would copy those of every past version at each swap.
     */
    private static ClassFile classFile(ClassLoader loader) {
        return ClassFile.of(
                ClassFile.ConstantPoolSharingOption.NEW_POOL,
                ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.defaultResolver()
                        .orElse(ClassHierarchyResolver.ofResourceParsing(loader))
                        .cached()));
    }

    private History history(Class<?> c) {
        synchronized (histories) {
            Map<String, History> byName = histories.get(c.getClassLoader());
            return byName == null ? null : byName.get(c.getName().replace('.', '/'));
        }
    }

    /**
     * Prepares a batch of changed classes for redefinition.
     *
     * @param changed loaded classes and their newly compiled bytes
     * @return the definitions to pass to the JVM
     * @throws Refusal if the change can't be made swappable on this JVM
     */
    synchronized Batch prepare(Map<Class<?>, byte[]> changed) {
        Map<Class<?>, Analysis> analyses = new HashMap<>();
        Map<String, List<MovedMethod>> nextMoved = new HashMap<>(moved);
        for (Map.Entry<Class<?>, byte[]> e : changed.entrySet()) {
            History h = history(e.getKey());
            if (h == null) {
                continue;
            }
            Analysis a = SwapPlanner.analyze(h, e.getValue());
            checkAnonymousIdentity(e.getKey(), h, e.getValue());
            analyses.put(e.getKey(), a);
            if (a.moved().isEmpty()) {
                nextMoved.remove(a.host());
            } else {
                nextMoved.put(a.host(), List.copyOf(a.moved().keySet()));
            }
        }
        MovedIndex index = MovedIndex.of(nextMoved);

        List<ClassDefinition> definitions = new ArrayList<>();
        List<HotSwapLinker.Pending> pending = new ArrayList<>();
        Map<Class<?>, History> nextHistories = new HashMap<>();
        List<String> notes = new ArrayList<>();
        // Published before anything else: building the companion loads classes it refers to (access
        // checks), and as soon as the JVM has redefined the classes, the app may run the new code and
        // load a class calling a moved method. The transformer must rewrite all of them. New methods
        // are linkable already (HotSwapLinker.prepare).
        Map<String, List<MovedMethod>> previousMoved = moved;
        linkedWhilePreparing = false;
        preparing = true;
        moved = Map.copyOf(nextMoved);
        try {
            for (Map.Entry<Class<?>, byte[]> e : changed.entrySet()) {
                Class<?> c = e.getKey();
                byte[] compiled = e.getValue();
                ClassFile cf = classFile(c.getClassLoader());
                Analysis a = analyses.get(c);
                byte[] bytes;
                if (a == null || a.sameShape()) {
                    byte[] rewritten = SwapPlanner.rewriteReferences(compiled, index, cf);
                    bytes = rewritten != null ? rewritten : compiled;
                    if (rewritten != null) {
                        checkLinkable(c);
                    }
                } else {
                    checkLinkable(c);
                    String companionName = a.host() + "$$TambouiDev" + COMPANIONS.incrementAndGet();
                    Built built = SwapPlanner.build(a, index, CompanionAccess.reflective(c), companionName, cf);
                    bytes = built.hostBytes();
                    if (built.companionBytes() != null) {
                        pending.addAll(defineCompanion(c, built));
                    }
                    notes.add(describe(a));
                }
                definitions.add(new ClassDefinition(c, bytes));
                if (a != null) {
                    nextHistories.put(c, new History(bytes, compiled, a.renames(), a.lambdaNamesUsed()));
                }
            }
        } catch (RuntimeException | LinkageError e) {
            moved = previousMoved;
            if (linkedWhilePreparing) {
                // A class loaded meanwhile calls methods that won't exist: only a restart fixes it.
                throw new Refusal(e.getMessage() + ", and classes were already linked to its new methods", false);
            }
            throw e;
        } finally {
            preparing = false;
        }
        Runnable rollback = () -> moved = previousMoved;
        Runnable commit = () -> {
            pending.forEach(HotSwapLinker.Pending::commit);
            synchronized (histories) {
                nextHistories.forEach((c, h) -> histories
                        .computeIfAbsent(c.getClassLoader(), l -> new HashMap<>())
                        .put(c.getName().replace('.', '/'), h));
            }
        };
        return new Batch(definitions, commit, rollback, notes);
    }

    /**
     * Prepares a batch that the JVM itself can redefine structurally (enhanced class redefinition):
     * the classes are redefined as compiled, and remembered in that shape.
     */
    synchronized Batch prepareAsCompiled(Map<Class<?>, byte[]> changed) {
        List<ClassDefinition> definitions = new ArrayList<>();
        changed.forEach((c, bytes) -> definitions.add(new ClassDefinition(c, bytes)));
        Runnable commit = () -> {
            synchronized (histories) {
                changed.forEach((c, bytes) -> {
                    Map<String, History> byName = histories.get(c.getClassLoader());
                    String name = c.getName().replace('.', '/');
                    if (byName != null && byName.containsKey(name)) {
                        byName.put(name, History.loaded(bytes));
                    }
                });
            }
        };
        return new Batch(
                definitions, commit, () -> {}, List.of("redefined as compiled, without keeping the class shape"));
    }

    /**
     * An anonymous class whose code changed may have swapped numbers with another anonymous class of
     * the same method (the two reordered), which nothing in the class file tells apart. Objects created
     * earlier would then run the other class's code, so that takes a restart.
     */
    private void checkAnonymousIdentity(Class<?> c, History h, byte[] next) {
        String name = c.getName();
        int dollar = name.lastIndexOf('$');
        if (dollar < 0 || !name.substring(dollar + 1).chars().allMatch(Character::isDigit)) {
            return;
        }
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(next);
        String declaredIn = SwapPlanner.enclosingMethod(model);
        if (declaredIn == null || SwapPlanner.sameCode(cf.parse(h.lastBytes()), model)) {
            return;
        }
        String outer = name.substring(name.lastIndexOf('.') + 1, dollar + 1);
        Path dir = classFileDir(c);
        if (dir == null) {
            throw new Refusal(name + " changed, and its siblings can't be found", false);
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String f = file.getFileName().toString();
                if (!f.startsWith(outer)
                        || !f.endsWith(".class")
                        || f.equals(name.substring(name.lastIndexOf('.') + 1) + ".class")
                        || !f.substring(outer.length(), f.length() - ".class".length())
                                .chars()
                                .allMatch(Character::isDigit)) {
                    continue;
                }
                if (declaredIn.equals(SwapPlanner.enclosingMethod(cf.parse(Files.readAllBytes(file))))) {
                    throw new Refusal("anonymous classes of " + declaredIn + " changed; can't tell them apart", false);
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Refusal("cannot compare " + name + " with the other anonymous classes: " + e, false);
        }
    }

    /** The directory holding the class file of {@code c}, or null. */
    private Path classFileDir(Class<?> c) {
        CodeSource source = c.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return null;
        }
        Optional<Path> root = classesDirAt(source.getLocation().toString());
        String pkg = c.getPackageName();
        return root.map(r -> pkg.isEmpty() ? r : r.resolve(pkg.replace('.', '/')))
                .orElse(null);
    }

    /** Rewritten code calls {@link HotSwapLinker}, so the class must be able to see and read it. */
    private static void checkLinkable(Class<?> c) {
        if (c.getModule().isNamed()) {
            throw new Refusal(c.getName() + " is in a named module");
        }
        try {
            if (Class.forName(HotSwapLinker.class.getName(), false, c.getClassLoader()) != HotSwapLinker.class) {
                throw new Refusal(c.getName() + " sees another copy of the agent");
            }
        } catch (ClassNotFoundException | LinkageError e) {
            throw new Refusal(c.getName() + " can't see the agent");
        }
    }

    private static List<HotSwapLinker.Pending> defineCompanion(Class<?> host, Built built) {
        MethodHandles.Lookup lookup;
        try {
            lookup = MethodHandles.privateLookupIn(host, MethodHandles.lookup())
                    .defineHiddenClass(built.companionBytes(), true, MethodHandles.Lookup.ClassOption.NESTMATE);
        } catch (IllegalAccessException | LinkageError e) {
            throw new Refusal("cannot define companion of " + host.getName() + ": " + e);
        }
        List<HotSwapLinker.Pending> pending = new ArrayList<>();
        built.implNames().forEach((m, names) -> {
            MethodType type = MethodType.fromMethodDescriptorString(
                    m.companionType().descriptorString(), lookup.lookupClass().getClassLoader());
            try {
                MethodHandle impl = lookup.findStatic(lookup.lookupClass(), names[0], type);
                MethodHandle bridge = lookup.findStatic(lookup.lookupClass(), names[1], type);
                pending.add(HotSwapLinker.prepare(host, m.key(), impl, bridge));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new Refusal("cannot link " + m.name() + " of " + host.getName() + ": " + e);
            }
        });
        return pending;
    }

    private static String describe(Analysis a) {
        String simple = a.host().substring(a.host().lastIndexOf('/') + 1);
        List<String> parts = new ArrayList<>();
        if (!a.moved().isEmpty()) {
            parts.add("added "
                    + a.moved().keySet().stream().map(MovedMethod::name).toList());
        }
        if (!a.keptMethods().isEmpty()) {
            parts.add("kept removed "
                    + a.keptMethods().stream()
                            .map(m -> m.methodName().stringValue())
                            .toList());
        }
        List<String> renamed = a.renames().entrySet().stream()
                .filter(e -> !e.getKey().equals(e.getValue()))
                .map(e -> e.getKey() + "->" + e.getValue())
                .toList();
        if (!renamed.isEmpty()) {
            parts.add("renumbered " + renamed);
        }
        if (!a.droppedFields().isEmpty()) {
            parts.add("inlined constants " + a.droppedFields());
        }
        return "hot swap kept the JVM's class shape: " + simple + ": " + String.join(", ", parts);
    }
}
