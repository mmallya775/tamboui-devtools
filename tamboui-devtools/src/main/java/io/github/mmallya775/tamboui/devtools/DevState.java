package io.github.mmallya775.tamboui.devtools;

import io.github.mmallya775.tamboui.devtools.internal.DevLog;
import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Keeps application state alive across dev-mode restarts.
 * <p>
 * Most edits (method bodies, render code, layout) are hot-swapped into the running JVM and state is
 * never lost. Structural changes (new fields, non-private methods, changed records, resources) need
 * a restart of the application. The dev session restores the app's objects after a restart by
 * itself; values registered here are kept whatever the code does at start, and also after a crash:
 *
 * <pre>{@code
 * class AppState implements Serializable { int counter; String filter = ""; }
 *
 * AppState state = DevState.retain("app", AppState::new);
 * }</pre>
 *
 * Outside of dev mode (a normal {@code java -jar} run) {@link #retain} simply returns
 * {@code initial.get()} and nothing is written anywhere, so it is safe to leave in production code.
 * <p>
 * Values are stored with Java serialization, matched to the current classes by field name: fields
 * added since the value was saved start at their default value (0 / false / null, as field
 * initializers and constructors do not run), removed fields are ignored. If a value can no longer be
 * read at all (for example a field changed type) the initial value is used instead. A value that
 * can't be saved (not serializable) is reported in the session's {@code dev.log}, never on the
 * terminal, and the next run starts from its initial value.
 */
public final class DevState {

    private static final Object LOCK = new Object();
    private static Map<String, byte[]> restored;
    private static final Map<String, Object> live = new LinkedHashMap<>();
    private static boolean hookInstalled;

    private DevState() {}

    /**
     * @return true when running under the TamboUI dev supervisor
     */
    public static boolean isDevMode() {
        return SessionLayout.currentSession() != null;
    }

    /**
     * Returns the value saved under {@code key} by the previous run of the app in this dev session,
     * or {@code initial.get()} if there is none. The returned object is remembered, and saved again
     * when the app stops, so later mutations to it are kept too.
     *
     * @param key     a name unique within the application
     * @param initial supplies the value when nothing was saved
     * @param <T>     the value type
     * @return the restored or initial value
     */
    public static <T extends Serializable> T retain(String key, Supplier<? extends T> initial) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(initial, "initial");
        Path session = SessionLayout.currentSession();
        if (session == null) {
            return initial.get();
        }
        synchronized (LOCK) {
            ensureLoaded(session);
            T value = null;
            byte[] bytes = restored.remove(key);
            if (bytes != null) {
                value = deserialize(bytes);
            }
            if (value == null) {
                value = initial.get();
            }
            live.put(key, value);
            return value;
        }
    }

    /**
     * Replaces the value saved under {@code key}. Use it for immutable state (records) that the app
     * replaces rather than mutates.
     *
     * @param key   the key
     * @param value the new value, or null to forget the key
     */
    public static void put(String key, Serializable value) {
        Objects.requireNonNull(key, "key");
        Path session = SessionLayout.currentSession();
        if (session == null) {
            return;
        }
        synchronized (LOCK) {
            ensureLoaded(session);
            restored.remove(key);
            if (value == null) {
                live.remove(key);
            } else {
                live.put(key, value);
            }
        }
    }

    /**
     * Saves all retained values now. Called automatically when the app JVM exits; exposed for the
     * agent and for tests.
     */
    public static void save() {
        Path session = SessionLayout.currentSession();
        if (session == null) {
            return;
        }
        synchronized (LOCK) {
            if (restored == null && live.isEmpty()) {
                return;
            }
            // Keep values of keys not retained (yet) in this run, so they are not lost either.
            Map<String, byte[]> out = new HashMap<>(restored == null ? Map.of() : restored);
            for (Map.Entry<String, Object> e : live.entrySet()) {
                byte[] bytes = serialize(session, e.getKey(), e.getValue());
                if (bytes != null) {
                    out.put(e.getKey(), bytes);
                } else {
                    out.remove(e.getKey());
                }
            }
            write(session, out);
        }
    }

    /** Forgets everything in memory (tests). */
    static void reset() {
        synchronized (LOCK) {
            restored = null;
            live.clear();
        }
    }

    private static void ensureLoaded(Path session) {
        if (restored != null) {
            return;
        }
        restored = read(session.resolve(SessionLayout.STATE_FILE));
        if (!hookInstalled) {
            hookInstalled = true;
            Runtime.getRuntime().addShutdownHook(new Thread(DevState::save, "tamboui-devstate-save"));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, byte[]> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return new HashMap<>();
        }
        try (ObjectInputStream in = new ObjectInputStream(Files.newInputStream(file))) {
            long size = Files.size(file);
            // The file is a map of key to bytes: nothing else may be created while reading it, and
            // no array larger than the file (a damaged length would allocate gigabytes).
            in.setObjectInputFilter(info -> {
                if (info.arrayLength() > Math.max(size, MIN_ARRAY_LIMIT) || info.depth() > 5) {
                    return ObjectInputFilter.Status.REJECTED;
                }
                Class<?> type = info.serialClass();
                if (type == null) {
                    return ObjectInputFilter.Status.UNDECIDED;
                }
                // (HashMap checks its table size as a Map.Entry[])
                return type == HashMap.class
                                || type == String.class
                                || type == byte[].class
                                || type == Map.Entry[].class
                        ? ObjectInputFilter.Status.ALLOWED
                        : ObjectInputFilter.Status.REJECTED;
            });
            Map<String, byte[]> map = new HashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) in.readObject()).entrySet()) {
                if (e.getKey() instanceof String key && e.getValue() instanceof byte[] bytes) {
                    map.put(key, bytes);
                }
            }
            return map;
        } catch (IOException | ClassNotFoundException | RuntimeException | OutOfMemoryError | StackOverflowError e) {
            return new HashMap<>(); // a damaged file: start from the initial values
        }
    }

    /** Arrays up to this length are allowed whatever the size of the bytes read. */
    private static final long MIN_ARRAY_LIMIT = 1 << 16;

    private static void write(Path session, Map<String, byte[]> values) {
        Path file = session.resolve(SessionLayout.STATE_FILE);
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(tmp))) {
                    out.writeObject(new HashMap<>(values));
                }
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp); // only there when it failed, e.g. on a full disk
            }
        } catch (IOException | RuntimeException e) {
            log(session, "could not save DevState: " + e);
        }
    }

    /** The value's serialized form, or null (logged) if it can't be serialized. */
    private static byte[] serialize(Path session, String key, Object value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        } catch (Exception | StackOverflowError e) {
            // Any failure, also of the app's own writeObject: the other values are still saved.
            log(
                    session,
                    "DevState value '" + key + "' not saved, the next run starts from its initial value: "
                            + (e instanceof java.io.NotSerializableException
                                    ? "not serializable: " + e.getMessage()
                                    : e));
            return null;
        }
        return bytes.toByteArray();
    }

    /**
     * Writes to the session log. Never to the console: the app may still own the terminal (save()
     * runs in a shutdown hook, and apps may call it while running).
     */
    private static void log(Path session, String message) {
        DevLog.fileOnly(session.resolve(SessionLayout.LOG_FILE), "state").info(message);
    }

    @SuppressWarnings("unchecked")
    private static <T> T deserialize(byte[] bytes) {
        try (ObjectInputStream in = new ContextObjectInputStream(new ByteArrayInputStream(bytes))) {
            // Any class of the app may be in a value, but no array larger than its bytes could hold.
            in.setObjectInputFilter(info -> info.arrayLength() > Math.max(bytes.length, MIN_ARRAY_LIMIT)
                    ? ObjectInputFilter.Status.REJECTED
                    : ObjectInputFilter.Status.UNDECIDED);
            return (T) in.readObject();
        } catch (Exception | LinkageError | OutOfMemoryError | StackOverflowError e) {
            // Incompatible class change: start from the initial value.
            return null;
        }
    }

    /**
     * Resolves classes through the context class loader (the app's), and tolerates edited classes.
     * <p>
     * Java serialization already maps fields by name (new fields get default values, removed ones
     * are skipped), but it refuses the object as soon as the computed {@code serialVersionUID}
     * differs, which is the case after almost any edit to a class without an explicit one. In dev
     * mode the supervisor opens {@code java.io} to the app, so the saved descriptor's UID can be
     * aligned with the current class; without that access, values of edited classes are dropped.
     */
    private static final class ContextObjectInputStream extends ObjectInputStream {

        private static final java.lang.reflect.Field SUID = suidField();

        ContextObjectInputStream(InputStream in) throws IOException {
            super(in);
        }

        private static java.lang.reflect.Field suidField() {
            try {
                java.lang.reflect.Field f = ObjectStreamClass.class.getDeclaredField("suid");
                f.setAccessible(true);
                return f;
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null; // java.io not opened: strict serialization rules apply
            }
        }

        @Override
        protected ObjectStreamClass readClassDescriptor() throws IOException, ClassNotFoundException {
            ObjectStreamClass saved = super.readClassDescriptor();
            if (SUID != null) {
                try {
                    ObjectStreamClass current = ObjectStreamClass.lookup(resolveClass(saved));
                    if (current != null && current.getSerialVersionUID() != saved.getSerialVersionUID()) {
                        SUID.set(saved, current.getSerialVersionUID());
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // let the normal checks report the problem
                }
            }
            return saved;
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader != null) {
                try {
                    return Class.forName(desc.getName(), false, loader);
                } catch (ClassNotFoundException ignored) {
                    // fall back to the default resolution below
                }
            }
            return super.resolveClass(desc);
        }
    }
}
