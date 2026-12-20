package cloud.mallya.tamboui.devtools.agent;

import cloud.mallya.tamboui.devtools.watch.FileChange;
import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a batch of changed class files into a {@link Instrumentation#redefineClasses} call.
 * Standard HotSpot accepts changed method bodies (including lambda bodies and render code); adding
 * or removing fields, methods or supertypes is refused, which the caller answers with a restart.
 * On a JVM with enhanced redefinition (JetBrains Runtime with -XX:+AllowEnhancedClassRedefinition)
 * structural changes are swapped too.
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

    private final Instrumentation inst;

    HotSwapper(Instrumentation inst) {
        this.inst = inst;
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

        List<ClassDefinition> definitions = new ArrayList<>();
        List<String> names = new ArrayList<>();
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
                definitions.add(new ClassDefinition(loaded, Files.readAllBytes(change.path())));
                names.add(loaded.getName());
            } catch (IOException e) {
                return new Result.NeedsRestart("could not read " + change.path() + ": " + e.getMessage());
            }
        }
        if (definitions.isEmpty()) {
            return new Result.NothingToDo();
        }
        try {
            inst.redefineClasses(definitions.toArray(ClassDefinition[]::new));
            return new Result.Swapped(names);
        } catch (UnsupportedOperationException e) {
            return new Result.NeedsRestart("structural change in " + names + " (" + e.getMessage() + ")");
        } catch (Exception | LinkageError e) {
            return new Result.NeedsRestart("redefinition of " + names + " failed: " + e);
        }
    }
}
