package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Command-line entry point of the dev supervisor, for build tools other than Maven
 * (Gradle {@code JavaExec}, scripts, IDE run configurations).
 *
 * <pre>
 * java -cp tamboui-devtools.jar io.github.mmallya775.tamboui.devtools.launcher.DevLauncher \
 *     --main com.acme.App \
 *     --classes build/classes/java/main \
 *     --classpath "$RUNTIME_CLASSPATH" \
 *     --sources src/main/java --resources src/main/resources \
 *     -- app arguments
 * </pre>
 */
public final class DevLauncher {

    private DevLauncher() {}

    /**
     * @param args see {@link #usage()}
     * @throws Exception on setup failure
     */
    public static void main(String[] args) throws Exception {
        DevConfig config;
        try {
            config = parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(usage());
            System.exit(2);
            return;
        }
        int exit;
        try {
            exit = new DevSession(config, System.err).run();
        } catch (IOException e) {
            // A session that can't start (another one running, no such java, a session directory
            // that can't be written): the message says it, a stack trace would only bury it.
            System.err.println("error: " + e.getMessage());
            exit = 1;
        }
        System.exit(exit);
    }

    static DevConfig parse(String[] args) {
        DevConfig.Builder b = DevConfig.builder();
        List<Path> resourceDirs = new ArrayList<>();
        List<Path> sourceDirs = new ArrayList<>();
        boolean sawMain = false;
        boolean sawClasses = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--" -> {
                    b.appArgs(Arrays.asList(args).subList(i + 1, args.length));
                    i = args.length;
                }
                case "--main" -> {
                    b.mainClass(value(args, ++i, a));
                    sawMain = true;
                }
                case "--classes" -> {
                    b.classesDir(Path.of(value(args, ++i, a)));
                    sawClasses = true;
                }
                case "--classpath", "-cp" -> b.runtimeClasspath(paths(value(args, ++i, a)));
                case "--compile-classpath" -> b.compileClasspath(paths(value(args, ++i, a)));
                case "--sources" -> sourceDirs.addAll(paths(value(args, ++i, a)));
                case "--resources" -> resourceDirs.addAll(paths(value(args, ++i, a)));
                case "--release" -> b.release(value(args, ++i, a));
                case "--encoding" -> b.encoding(value(args, ++i, a));
                case "--jvm-arg" -> b.jvmArgs(List.of(value(args, ++i, a)));
                case "--compiler-arg" -> b.compilerArgs(List.of(value(args, ++i, a)));
                case "--session" -> b.sessionDir(Path.of(value(args, ++i, a)));
                case "--workdir" -> b.workingDir(Path.of(value(args, ++i, a)));
                case "--java" -> b.javaExecutable(Path.of(value(args, ++i, a)));
                case "--module" -> module(b, value(args, ++i, a));
                case "--no-hotswap" -> b.hotswap(false);
                case "--no-overlay" -> b.overlay(false);
                case "--no-restore-state" -> b.restoreState(false);
                case "--no-resource-restart" -> b.restartOnResourceChange(false);
                case "--no-fast-startup" -> b.fastStartup(false);
                case "--no-standby" -> b.standby(false);
                default -> throw new IllegalArgumentException("unknown option " + a);
            }
        }
        if (!sawMain) {
            throw new IllegalArgumentException("--main is required");
        }
        if (!sawClasses) {
            throw new IllegalArgumentException("--classes is required");
        }
        if (sourceDirs.isEmpty()) {
            sourceDirs.add(Path.of("src/main/java"));
        }
        if (resourceDirs.isEmpty() && new File("src/main/resources").isDirectory()) {
            resourceDirs.add(Path.of("src/main/resources"));
        }
        return b.sourceDirs(sourceDirs).resourceDirs(resourceDirs).build();
    }

    /** {@code classes=DIR,sources=DIRS[,resources=DIRS]}, DIRS joined with the path separator. */
    private static void module(DevConfig.Builder b, String spec) {
        Path classes = null;
        List<Path> sources = List.of();
        List<Path> resources = List.of();
        for (String part : spec.split(",")) {
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? "" : part.substring(eq + 1);
            switch (key) {
                case "classes" -> classes = Path.of(value);
                case "sources" -> sources = paths(value);
                case "resources" -> resources = paths(value);
                default -> throw new IllegalArgumentException("--module: unknown key '" + key + "' in " + spec);
            }
        }
        if (classes == null || sources.isEmpty()) {
            throw new IllegalArgumentException("--module needs classes=<dir>,sources=<dirs>: " + spec);
        }
        b.module(sources, resources, classes);
    }

    private static String value(String[] args, int i, String option) {
        if (i >= args.length) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return args[i];
    }

    private static List<Path> paths(String joined) {
        return Arrays.stream(joined.split(File.pathSeparator))
                .filter(s -> !s.isBlank())
                .map(Path::of)
                .toList();
    }

    static String usage() {
        return """
            usage: DevLauncher --main <class> --classes <dir> [options] [-- app args]
              --classpath <cp>          runtime classpath of the app (defaults to --classes)
              --compile-classpath <cp>  classpath for compiling changes (defaults to --classpath)
              --sources <dirs>          source roots to watch (default src/main/java)
              --resources <dirs>        resource roots to watch (default src/main/resources)
              --module classes=<dir>,sources=<dirs>[,resources=<dirs>]
                                        another module whose sources are compiled on save
                                        (repeatable; its classes dir belongs on --classpath)
              --release <n>             javac --release
              --encoding <enc>          source encoding (default UTF-8)
              --jvm-arg <arg>           extra JVM option for the app (repeatable)
              --compiler-arg <arg>      extra javac option (repeatable)
              --session <dir>           session dir (default: tamboui-dev next to --classes)
              --workdir <dir>           working directory of the app
              --java <path>             java executable for the app
              --no-hotswap              always restart instead of hot swapping
              --no-overlay              do not draw the status badge into the app
              --no-restore-state        do not carry the app's state across restarts
              --no-resource-restart     do not restart when resources change
              --no-fast-startup         do not add startup-oriented JVM flags
              --no-standby              do not keep the next app JVM prepared for restarts
            """;
    }
}
