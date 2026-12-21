package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a batch of changed class files into a {@link Instrumentation#redefineClasses} call.
 * Standard HotSpot accepts changed method bodies only; {@link StructuralSwap} first turns added or
 * removed lambdas, private helpers and constants into a change of that kind. Anything else (fields,
 * public methods, supertypes) is refused, which the caller answers with a restart. On a JVM with
 * enhanced redefinition (JetBrains Runtime with -XX:+AllowEnhancedClassRedefinition) those changes
 * are redefined as compiled.
 */
final class HotSwapper {

    /** Outcome of a swap attempt. */
    sealed interface Result {
        /** Nothing loaded was affected (e.g. only new classes, or classes not used yet). */
        record NothingToDo() implements Result {}

        /** Classes were redefined in place. */
        record Swapped(List<String> classNames) implements Result {}

        /** The JVM refused the change. */
        record NeedsRestart(String reason) implements Result {}
    }

    /** Only the JetBrains Runtime offers enhanced class redefinition. */
    private static final boolean ENHANCED_REDEFINITION_POSSIBLE =
            System.getProperty("java.vm.vendor", "").contains("JetBrains");

    private final Instrumentation inst;
    private final StructuralSwap structural;
    private final AgentLogger log;

    /**
     * @param inst       instrumentation
     * @param structural makes lambda and helper-method changes swappable; null for plain redefinition
     * @param log        agent log
     */
    HotSwapper(Instrumentation inst, StructuralSwap structural, AgentLogger log) {
        this.inst = inst;
        this.structural = structural;
        this.log = log;
    }

    Result swap(List<FileChange> classChanges) {
        Map<String, FileChange> byName = new HashMap<>();
        for (FileChange change : classChanges) {
            if (change.kind() == FileChange.Kind.REMOVED || !change.hasExtension(".class")) {
                continue;
            }
            String path = change.unixPath();
            String name = path.substring(0, path.length() - ".class".length()).replace('/', '.');
            if (name.equals("module-info") || name.endsWith(".package-info")) {
                continue;
            }
            byName.put(name, change);
        }
        if (byName.isEmpty()) {
            return new Result.NothingToDo();
        }

        Map<Class<?>, byte[]> changed = new LinkedHashMap<>();
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            FileChange change = byName.get(loaded.getName());
            if (change == null
                    || loaded.isArray()
                    || loaded.isHidden()
                    || loaded.getClassLoader() == null
                    || !inst.isModifiableClass(loaded)) {
                continue;
            }
            try {
                changed.put(loaded, Files.readAllBytes(change.path()));
            } catch (IOException e) {
                return new Result.NeedsRestart("could not read " + change.path() + ": " + e.getMessage());
            }
        }
        if (changed.isEmpty()) {
            return new Result.NothingToDo();
        }
        List<String> names = changed.keySet().stream().map(Class::getName).toList();
        StructuralSwap.Batch batch;
        if (structural == null) {
            batch = asCompiled(changed);
        } else {
            try {
                batch = structural.prepare(changed);
            } catch (SwapPlanner.Refusal e) {
                if (!ENHANCED_REDEFINITION_POSSIBLE || !e.enhancedRedefinitionHelps()) {
                    return new Result.NeedsRestart("structural change in " + names + " (" + e.getMessage() + ")");
                }
                // The JetBrains Runtime may accept it as compiled (-XX:+AllowEnhancedClassRedefinition).
                batch = structural.prepareAsCompiled(changed);
            } catch (RuntimeException | LinkageError e) {
                log.info("could not prepare enhanced hot swap, trying as compiled: " + e);
                batch = structural.prepareAsCompiled(changed);
            } catch (OutOfMemoryError e) {
                return new Result.NeedsRestart("no memory left to redefine " + names + ": " + e);
            }
        }
        try {
            inst.redefineClasses(batch.definitions().toArray(ClassDefinition[]::new));
        } catch (UnsupportedOperationException e) {
            batch.rollback().run();
            return new Result.NeedsRestart("structural change in " + names + " (" + e.getMessage() + ")");
        } catch (Exception | LinkageError | VirtualMachineError e) {
            // An InternalError when the class's constant pool is full, an OutOfMemoryError without
            // metaspace left. A restart cures both; without one, the edit would silently get lost.
            batch.rollback().run();
            return new Result.NeedsRestart("redefinition of " + names + " failed: " + e);
        }
        batch.commit().run();
        batch.notes().forEach(log::info);
        return new Result.Swapped(names);
    }

    private static StructuralSwap.Batch asCompiled(Map<Class<?>, byte[]> changed) {
        List<ClassDefinition> definitions = new ArrayList<>();
        changed.forEach((c, bytes) -> definitions.add(new ClassDefinition(c, bytes)));
        return new StructuralSwap.Batch(definitions, () -> {}, () -> {}, List.of());
    }
}
