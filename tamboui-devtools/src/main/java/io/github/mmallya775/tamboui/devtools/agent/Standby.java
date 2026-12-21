package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;

/**
 * The agent side of a standby JVM: a JVM the supervisor starts ahead of the next restart, which
 * waits in {@code premain} (before the app's main class is even loaded) until the supervisor
 * releases it. Meanwhile it initializes the library and JDK classes the previous run initialized,
 * in the same order, read from that run's {@code -Xlog:class+init} file. Released, it only has to
 * load the app's own classes, which is what makes a restart fast.
 * <p>
 * What keeps that safe:
 * <ul>
 *     <li>no class of the app (anything from a directory on the classpath, which is where the
 *     supervisor compiles to) is loaded before the release: if one is, the standby refuses and the
 *     supervisor starts the app the normal way;</li>
 *     <li>nothing else of the agent runs before the release: no watcher, no poke server, no shutdown
 *     hook, so a discarded standby leaves no trace;</li>
 *     <li>when the previous run changed JVM-wide settings (system properties, default locale or
 *     time zone) at run time, static initializers could depend on them, so classes are then only
 *     loaded, not initialized;</li>
 *     <li>a class whose initialization fails here, although it succeeded in the previous run, makes
 *     the standby refuse;</li>
 *     <li>the supervisor's connection is the standby's lifeline: when it closes, the JVM halts at once.</li>
 * </ul>
 */
final class Standby {

    /** Quiet time after which the running app's class-init log is taken as "startup done". */
    private static final long STABLE_MILLIS = 200;

    /** Longest wait for that quiet time. */
    private static final long FOLLOW_MAX_MILLIS = 3_000;

    private static final String OWN_PACKAGE = "io.github.mmallya775.tamboui.devtools.";

    /** When the agent checks the settings, for apps that never start a {@code TuiRunner}. */
    private static final long CHECK_AFTER_MILLIS = 500;

    /** JVM-wide settings seen at the end of premain, compared later by {@link #checkSettings}. */
    private static Map<String, String> baseline;

    private static boolean settingsChanged;

    private Standby() {}

    /**
     * Waits for the release. Returns when released; halts the JVM when the supervisor discards this
     * standby or goes away.
     *
     * @param spec    {@code port:token:sourcePid:mode} from the supervisor
     * @param config  the session configuration
     * @param inst    instrumentation, to watch class loading
     * @param log     agent log
     */
    static void await(String spec, AgentConfig config, Instrumentation inst, AgentLogger log) {
        System.clearProperty(SessionLayout.STANDBY_PROPERTY);
        String[] parts = spec.split(":", 4);
        Link link;
        try {
            link = Link.connect(Integer.parseInt(parts[0]), parts[1]);
        } catch (IOException | RuntimeException e) {
            log.info("standby could not reach the supervisor: " + e);
            end(1);
            return;
        }
        long sourcePid = parts.length > 2 ? Long.parseLong(parts[2]) : -1;
        boolean probe = parts.length > 3 && parts[3].equals("probe");
        AppClassGuard guard = new AppClassGuard();
        inst.addTransformer(guard);
        try {
            Plan plan = plan(config.session(), sourcePid, probe, link);
            String failure = preload(plan.classes, plan.initialize, config.classesDirs(), link);
            if (failure == null && guard.loaded != null) {
                failure = "app class " + guard.loaded + " was loaded";
            }
            if (failure != null) {
                log.info("standby refused: " + failure);
                link.send("refused " + failure);
                end(1);
            }
            if (!link.released()) {
                // The probe (whose output is checked, never released) prepares from whatever finished
                // run there is, often none: say so, it is not the standby restarts will use.
                log.info((probe ? "standby probe ready (pid " : "standby ready (pid ")
                        + ProcessHandle.current().pid() + ", " + plan.classes.size() + " classes"
                        + (plan.initialize ? "" : ", not initialized: " + plan.why) + ")");
                // The supervisor discards a standby that initialized classes, should the run it
                // followed change settings later on.
                link.send(plan.initialize ? "ready initialized" : "ready");
            }
        } finally {
            inst.removeTransformer(guard);
        }
        link.awaitRelease();
        log.info("standby released");
    }

    /**
     * What to prepare.
     *
     * @param classes    class names in initialization order
     * @param initialize whether to initialize them, or only load them
     * @param why        why not initialize
     */
    private record Plan(List<String> classes, boolean initialize, String why) {}

    /**
     * Follows the running app's class-init log until it has been quiet for a moment (its startup is
     * done) and its agent has told whether the app changed JVM-wide settings; or, if that doesn't
     * happen, takes the last finished run's log.
     */
    private static Plan plan(Path session, long sourcePid, boolean probe, Link link) {
        if (!probe && sourcePid > 0) {
            Path running = session.resolve(SessionLayout.classInitLog(sourcePid));
            Path settings = session.resolve(SessionLayout.classInitSettings(sourcePid));
            long lastSize = -1;
            long stableSince = System.nanoTime();
            long giveUp = System.nanoTime() + FOLLOW_MAX_MILLIS * 1_000_000;
            boolean stable = false;
            while (!link.released()) {
                if (!stable && System.nanoTime() > giveUp && lastSize > 0) {
                    stable = true; // never quiet (hot swaps keep initializing classes): take it as is
                } else if (!stable) {
                    long size;
                    try {
                        size = Files.size(running);
                    } catch (IOException e) {
                        break; // not written (no -Xlog?), or the run is over
                    }
                    if (size != lastSize) {
                        lastSize = size;
                        stableSince = System.nanoTime();
                    } else {
                        stable = size > 0 && System.nanoTime() - stableSince > STABLE_MILLIS * 1_000_000;
                    }
                } else if (Files.exists(settings)) {
                    return plan(running, settings);
                }
                sleep(20);
            }
            if (link.released()) {
                return new Plan(List.of(), false, "released early");
            }
        }
        return plan(session.resolve(SessionLayout.CLASS_INIT_LOG), session.resolve(SessionLayout.CLASS_INIT_SETTINGS));
    }

    private static Plan plan(Path log, Path settings) {
        String verdict;
        try {
            verdict = Files.readString(settings).strip();
        } catch (IOException e) {
            verdict = "unknown";
        }
        boolean initialize = verdict.equals(SessionLayout.SETTINGS_UNCHANGED);
        String why = verdict.equals("unknown")
                ? "no run has said whether it changed settings"
                : "the app changed " + verdict.replace('\n', ' ');
        return new Plan(read(log), initialize, initialize ? "" : why);
    }

    /** Class names from an {@code -Xlog:class+init} file, in initialization order. */
    static List<String> read(Path file) {
        List<String> names = new ArrayList<>();
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = in.readLine()) != null) {
                // 123 Initializing 'java/lang/String' (0x...) by thread "main"
                int at = line.indexOf(" Initializing '");
                if (at < 0) {
                    continue;
                }
                int start = at + " Initializing '".length();
                int end = line.indexOf('\'', start);
                if (end < 0) {
                    continue;
                }
                String name = line.substring(start, end).replace('/', '.');
                // Hidden classes (lambdas, method handle forms) can't be looked up by name.
                if (!name.contains("+0x") && !name.contains("$$Lambda") && !name.startsWith("[")) {
                    names.add(name);
                }
            }
        } catch (IOException e) {
            // no list: nothing to prepare
        }
        return names;
    }

    /**
     * Loads, and initializes if allowed, the classes in order; stops early when released.
     *
     * @return why the standby can't be used, or null
     */
    private static String preload(List<String> classes, boolean initialize, List<Path> classesDirs, Link link) {
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        for (String name : classes) {
            if (link.released()) {
                return null;
            }
            if (isInClassesDir(name, classesDirs)) {
                continue; // the app's own: loaded fresh after the release
            }
            try {
                // The agent's own classes are set up after the release, by the code that uses them.
                Class.forName(name, initialize && !name.startsWith(OWN_PACKAGE), loader);
            } catch (ClassNotFoundException e) {
                // defined at run time by some class loader, or gone from the classpath: skip
            } catch (ExceptionInInitializerError e) {
                // The class is unusable in this JVM now, although the previous run initialized it.
                return "initializing " + name + " failed: " + e.getCause();
            } catch (LinkageError e) {
                // Not loadable by name from here (another loader's class, say): the app loads it itself.
            }
        }
        return null;
    }

    private static boolean isInClassesDir(String name, List<Path> classesDirs) {
        int dollar = name.indexOf('$');
        String outer = dollar > 0 ? name.substring(0, dollar) : name;
        for (Path dir : classesDirs) {
            if (Files.exists(dir.resolve(name.replace('.', '/') + ".class"))
                    || Files.exists(dir.resolve(outer.replace('.', '/') + ".class"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remembers the JVM-wide settings static initializers might read, at the end of premain; checks
     * them once more after a while, for apps that never start a {@code TuiRunner}.
     */
    static void recordSettings(Path session, AgentLogger log) {
        baseline = settings();
        Thread check = new Thread(
                () -> {
                    sleep(CHECK_AFTER_MILLIS);
                    checkSettings(session, log);
                },
                "tamboui-dev-settings");
        check.setDaemon(true);
        check.start();
    }

    /**
     * Tells standby JVMs (through {@link SessionLayout#classInitSettings}) whether the app changed
     * JVM-wide settings since premain. If it did, a static initializer run ahead of time, before
     * the app's main, might not see the change, so standby JVMs then only load classes.
     */
    static synchronized void checkSettings(Path session, AgentLogger log) {
        Map<String, String> base = baseline;
        if (base == null || settingsChanged) {
            return;
        }
        Map<String, String> now = settings();
        List<String> changed = new ArrayList<>();
        for (String key : now.keySet()) {
            if (!Objects.equals(now.get(key), base.get(key))) {
                changed.add(key);
            }
        }
        for (String key : base.keySet()) {
            if (!now.containsKey(key)) {
                changed.add(key);
            }
        }
        settingsChanged = !changed.isEmpty();
        try {
            Files.writeString(
                    session.resolve(SessionLayout.classInitSettings(
                            ProcessHandle.current().pid())),
                    settingsChanged ? String.join("\n", changed) : SessionLayout.SETTINGS_UNCHANGED);
        } catch (IOException e) {
            log.info("could not record the settings check: " + e);
        }
        if (settingsChanged) {
            log.info("the app changed " + changed + " at run time: restarts prepare classes without"
                    + " initializing them");
        }
    }

    static Map<String, String> settings() {
        Map<String, String> map = new HashMap<>();
        Properties props = System.getProperties();
        for (String key : props.stringPropertyNames()) {
            map.put("property " + key, props.getProperty(key));
        }
        // Set lazily by the JDK itself, the first time the default time zone is needed.
        map.remove("property user.timezone");
        // Set by the macOS launcher from the main class name once premain has run: the same in
        // every run, not a setting the app changed.
        map.remove("property apple.awt.application.name");
        map.put("default locale", Locale.getDefault().toLanguageTag());
        map.put("default time zone", TimeZone.getDefault().getID());
        return map;
    }

    /**
     * Ends this JVM without running shutdown hooks: nothing of the app ran, and a library's hook might
     * print. Only temporary files are deleted as in a normal exit. Libraries unpack native code into
     * them in static initializers (JLine does), so every unused standby would leave some behind.
     */
    private static void end(int status) {
        try {
            // Accessible through the --add-opens the supervisor passes.
            Method delete = Class.forName("java.io.DeleteOnExitHook").getDeclaredMethod("runHooks");
            delete.setAccessible(true);
            delete.invoke(null);
        } catch (Throwable t) {
            // another JDK: the files stay
        } finally {
            Runtime.getRuntime().halt(status);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Notes the first class loaded from a directory (the app's classes) while preparing. */
    private static final class AppClassGuard implements ClassFileTransformer {
        volatile String loaded;

        @Override
        public byte[] transform(
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            if (loaded == null
                    && classBeingRedefined == null
                    && className != null
                    // The agent itself: a directory only when DevTools runs from its own build.
                    && !className.startsWith(OWN_PACKAGE.replace('.', '/'))
                    && fromDirectory(protectionDomain)) {
                loaded = className;
            }
            return null;
        }

        private static boolean fromDirectory(ProtectionDomain pd) {
            CodeSource source = pd == null ? null : pd.getCodeSource();
            java.net.URL location = source == null ? null : source.getLocation();
            // Only file locations: resolving another scheme (jrt:, the JDK's modules) looks up file
            // system providers, which would load classes from inside class loading.
            if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
                return false;
            }
            try {
                return Files.isDirectory(Path.of(location.toURI()));
            } catch (java.net.URISyntaxException | RuntimeException e) {
                return true; // can't tell: be safe
            }
        }
    }

    /**
     * The connection to the supervisor. It sends one byte to release the standby; when the
     * connection closes without it, the standby halts.
     */
    private static final class Link {
        private final Socket socket;
        private final CountDownLatch release = new CountDownLatch(1);

        private Link(Socket socket) {
            this.socket = socket;
        }

        static Link connect(int port, String token) throws IOException {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5_000);
            Link link = new Link(socket);
            link.send(token);
            Thread reader = new Thread(link::read, "tamboui-dev-standby");
            reader.setDaemon(true);
            reader.start();
            return link;
        }

        private void read() {
            try {
                InputStream in = socket.getInputStream();
                if (in.read() == 'G') {
                    release.countDown();
                    return;
                }
            } catch (IOException e) {
                // discarded
            }
            if (release.getCount() > 0) {
                // Discarded, or the supervisor is gone: nothing of the app ran, nothing to clean up.
                end(0);
            }
        }

        boolean released() {
            return release.getCount() == 0;
        }

        synchronized void send(String line) {
            try {
                OutputStream out = socket.getOutputStream();
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                end(0);
            }
        }

        void awaitRelease() {
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            // Tells the supervisor that this JVM runs the app now: it was not refused at the last moment.
            send("go");
            try {
                socket.close(); // no native read left blocking at exit
            } catch (IOException ignored) {
                // released anyway
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
