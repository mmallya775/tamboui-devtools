package io.github.mmallya775.tamboui.devtools.agent;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Live {@code TuiRunner} instances of the app. Called from instrumented TamboUI code, so it must be
 * public and must not mention TamboUI types in its signatures (the agent also works for apps that do
 * not use {@code TuiRunner}).
 */
public final class RunnerRegistry {

    private static final List<WeakReference<Object>> RUNNERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<Object>> LISTENERS = new CopyOnWriteArrayList<>();

    private RunnerRegistry() {}

    /**
     * Called at the end of every {@code TuiRunner} constructor.
     *
     * @param runner the runner
     */
    public static void register(Object runner) {
        RUNNERS.removeIf(ref -> ref.get() == null);
        for (WeakReference<Object> ref : RUNNERS) {
            if (ref.get() == runner) {
                return;
            }
        }
        RUNNERS.add(new WeakReference<>(runner));
        for (Consumer<Object> listener : LISTENERS) {
            try {
                listener.accept(runner);
            } catch (Throwable t) {
                // never break the app's startup
            }
        }
    }

    /**
     * Called by the instrumented {@code TuiRunner} constructor with the list it stores as its
     * post-render processors (an unmodifiable copy), so the agent can add its badge to it later
     * without writing the final field.
     *
     * @param processors the runner's list
     * @return a thread-safe modifiable copy (the render loop reads it while the agent adds to it)
     */
    public static List<Object> modifiableProcessors(List<Object> processors) {
        return processors == null ? null : new CopyOnWriteArrayList<>(processors);
    }

    static void onRegister(Consumer<Object> listener) {
        LISTENERS.add(listener);
    }

    static List<Object> runners() {
        List<Object> live = new ArrayList<>();
        for (WeakReference<Object> ref : RUNNERS) {
            Object r = ref.get();
            if (r != null) {
                live.add(r);
            }
        }
        return live;
    }
}
