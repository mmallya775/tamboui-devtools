package io.github.mmallya775.tamboui.devtools.agent;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaConversionException;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Links calls to methods that a hot swap added to a class. Standard HotSpot cannot add methods to a
 * loaded class, so {@link SwapPlanner} moves them into a hidden companion class and rewrites their
 * call sites into {@code invokedynamic} instructions that bootstrap here.
 * <p>
 * Every moved method has one {@link MutableCallSite} per host class and key. Later swaps point it at
 * the method's newest body, so code linked earlier (including lambda objects created before the
 * swap) runs the new code, as it would after a plain redefinition.
 * <p>
 * Public because instrumented application classes call the bootstrap methods; not an API.
 */
public final class HotSwapLinker {

    /** A moved method: its call site, and a static bridge in a companion for lambda factories. */
    private record Entry(MutableCallSite site, MethodHandle bridge) {}

    private static final Map<Class<?>, Map<String, Entry>> ENTRIES = new WeakHashMap<>();

    private HotSwapLinker() {}

    /**
     * Bootstrap for a call to a moved method.
     *
     * @param caller the class containing the call
     * @param name   the method name (informational)
     * @param type   the call's type: the method's own type, with the receiver first if it isn't static
     * @param host   the class the method was added to
     * @param key    the method's key, see {@code SwapPlanner.MovedMethod#key}
     * @return the method's shared call site
     */
    public static CallSite call(MethodHandles.Lookup caller, String name, MethodType type, Class<?> host, String key) {
        Entry entry = entry(host, key);
        if (!entry.site().type().equals(type)) {
            throw new IllegalStateException(
                    "hot-swapped method " + host.getName() + "." + key + " linked with type " + type);
        }
        return entry.site();
    }

    /**
     * Bootstrap for a lambda (or method reference) whose implementation method was moved. Same as
     * {@link LambdaMetafactory#metafactory}, with the implementation looked up by key.
     *
     * @param caller           the class creating the lambda
     * @param samName          the functional interface method name
     * @param factoryType      the factory type (captured values to functional interface)
     * @param samType          the erased functional interface method type
     * @param host             the class the implementation method was added to
     * @param key              the implementation's key
     * @param instantiatedType the functional interface method type after specialization
     * @return the lambda factory call site
     * @throws LambdaConversionException if the types don't match
     */
    public static CallSite lambda(
            MethodHandles.Lookup caller,
            String samName,
            MethodType factoryType,
            MethodType samType,
            Class<?> host,
            String key,
            MethodType instantiatedType)
            throws LambdaConversionException {
        return LambdaMetafactory.metafactory(
                caller, samName, factoryType, samType, entry(host, key).bridge(), instantiatedType);
    }

    private static Entry entry(Class<?> host, String key) {
        Entry entry;
        synchronized (ENTRIES) {
            Map<String, Entry> byKey = ENTRIES.get(host);
            entry = byKey == null ? null : byKey.get(key);
        }
        if (entry == null) {
            throw new IllegalStateException("no hot-swapped method " + host.getName() + "." + key);
        }
        return entry;
    }

    /**
     * Makes a moved method linkable. A new key is usable at once; for a known key the new body only
     * takes effect after {@link Pending#commit()}, so that a refused redefinition leaves running code
     * alone.
     */
    static Pending prepare(Class<?> host, String key, MethodHandle impl, MethodHandle bridge) {
        synchronized (ENTRIES) {
            Map<String, Entry> byKey = ENTRIES.computeIfAbsent(host, h -> new ConcurrentHashMap<>());
            Entry existing = byKey.get(key);
            if (existing == null) {
                byKey.put(key, new Entry(new MutableCallSite(impl), bridge));
                return () -> {};
            }
            return () -> {
                existing.site().setTarget(impl);
                synchronized (ENTRIES) {
                    byKey.put(key, new Entry(existing.site(), bridge));
                }
                MutableCallSite.syncAll(new MutableCallSite[] {existing.site()});
            };
        }
    }

    /** Second step of {@link #prepare}. */
    interface Pending {
        void commit();
    }
}
