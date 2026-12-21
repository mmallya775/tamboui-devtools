package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link HotSwapper} against a JVM that fails in ways that are hard to bring about in a real one. */
class HotSwapperTest {

    @TempDir
    Path tmp;

    @Test
    void jvmErrorsWhileRedefiningAskForARestart() throws Exception {
        // InternalError: the class's constant pool, which only grows, is full after very many swaps.
        // OutOfMemoryError: no metaspace left. Either way the edit must not get lost.
        for (Error error : List.of(new InternalError(), new OutOfMemoryError())) {
            HotSwapper.Result result = swapWith(error);
            HotSwapper.Result.NeedsRestart restart =
                    assertInstanceOf(HotSwapper.Result.NeedsRestart.class, result, error.toString());
            assertTrue(restart.reason().contains(error.toString()), restart.reason());
        }
    }

    private HotSwapper.Result swapWith(Error error) throws Exception {
        Class<?> loaded = HotSwapperTest.class;
        Path relative = Path.of(loaded.getName().replace('.', '/') + ".class");
        Path file = tmp.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[0]);
        Instrumentation inst = (Instrumentation) Proxy.newProxyInstance(
                loaded.getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAllLoadedClasses" -> new Class<?>[] {loaded};
                    case "isModifiableClass" -> true;
                    case "redefineClasses" -> throw error;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new HotSwapper(inst, null, message -> {})
                .swap(List.of(new FileChange(tmp, relative, FileChange.Kind.MODIFIED)));
    }
}
