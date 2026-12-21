package io.github.mmallya775.tamboui.devtools.launcher;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Everything a dev session needs to know. Build tools (the Maven plugin, a Gradle task, the CLI)
 * fill this in from their own project model.
 */
public final class DevConfig {

    /**
     * A set of sources compiled into one classes directory: the app module, or another module
     * of the build whose classes directory is on the app's classpath.
     *
     * @param sourceDirs   Java source roots to watch and compile
     * @param resourceDirs resource roots to watch and copy
     * @param classesDir   where its classes go
     */
    record Module(List<Path> sourceDirs, List<Path> resourceDirs, Path classesDir) {}

    final String mainClass;
    final List<String> appArgs;
    final List<String> jvmArgs;
    final List<Path> runtimeClasspath;
    final List<Path> compileClasspath;
    final List<Path> sourceDirs;
    final List<Path> resourceDirs;
    final Path classesDir;
    final String release;
    final String encoding;
    final List<String> compilerArgs;
    final Path workingDir;
    final Path sessionDir;
    final Path javaExecutable;
    final Map<String, String> environment;
    final boolean hotswap;
    final boolean restartOnResourceChange;
    final boolean overlay;
    final boolean restoreState;
    final boolean fastStartup;
    final boolean standby;
    /** The app module first, then the other modules whose sources are compiled on save. */
    final List<Module> modules;

    private DevConfig(Builder b) {
        this.mainClass = Objects.requireNonNull(b.mainClass, "mainClass");
        this.classesDir = Objects.requireNonNull(b.classesDir, "classesDir")
                .toAbsolutePath()
                .normalize();
        this.appArgs = List.copyOf(b.appArgs);
        this.jvmArgs = List.copyOf(b.jvmArgs);
        this.runtimeClasspath = absolute(b.runtimeClasspath.isEmpty() ? List.of(classesDir) : b.runtimeClasspath);
        this.compileClasspath = absolute(b.compileClasspath.isEmpty() ? runtimeClasspath : b.compileClasspath);
        this.sourceDirs = absolute(b.sourceDirs);
        this.resourceDirs = absolute(b.resourceDirs);
        this.release = b.release == null || b.release.isBlank() ? null : b.release;
        this.encoding = b.encoding == null || b.encoding.isBlank() ? "UTF-8" : b.encoding;
        this.compilerArgs = List.copyOf(b.compilerArgs);
        this.workingDir = (b.workingDir != null ? b.workingDir : Path.of(""))
                .toAbsolutePath()
                .normalize();
        this.sessionDir = (b.sessionDir != null ? b.sessionDir : classesDir.resolveSibling("tamboui-dev"))
                .toAbsolutePath()
                .normalize();
        // A path is resolved here like every other path, not against the app's working directory
        // (where the child process would look for it); a bare name is left to the PATH lookup.
        this.javaExecutable = b.javaExecutable != null
                ? (b.javaExecutable.getParent() != null ? b.javaExecutable.toAbsolutePath() : b.javaExecutable)
                : Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
        this.environment = Map.copyOf(b.environment);
        this.hotswap = b.hotswap;
        this.restartOnResourceChange = b.restartOnResourceChange;
        this.overlay = b.overlay;
        this.restoreState = b.restoreState;
        this.fastStartup = b.fastStartup;
        // Untested there, and Process.destroy() skips shutdown hooks, so a standby could outlive the session.
        this.standby = b.standby && !isWindows();
        List<Module> all = new ArrayList<>();
        all.add(new Module(sourceDirs, resourceDirs, classesDir));
        for (Module m : b.modules) {
            Module module = new Module(
                    absolute(m.sourceDirs()),
                    absolute(m.resourceDirs()),
                    m.classesDir().toAbsolutePath().normalize());
            if (all.stream().noneMatch(other -> other.classesDir().equals(module.classesDir()))) {
                all.add(module);
            }
        }
        this.modules = List.copyOf(all);
    }

    /** Source roots of every module. */
    List<Path> allSourceDirs() {
        return modules.stream().flatMap(m -> m.sourceDirs().stream()).toList();
    }

    /** Classes directories of every module, the app module's first. */
    List<Path> allClassesDirs() {
        return modules.stream().map(Module::classesDir).toList();
    }

    /**
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @return the session directory (logs, state, markers)
     */
    public Path sessionDir() {
        return sessionDir;
    }

    private static List<Path> absolute(List<Path> paths) {
        return paths.stream()
                .map(p -> p.toAbsolutePath().normalize())
                .distinct()
                .toList();
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** Builder for {@link DevConfig}. */
    public static final class Builder {
        private String mainClass;
        private final List<String> appArgs = new ArrayList<>();
        private final List<String> jvmArgs = new ArrayList<>();
        private final List<Path> runtimeClasspath = new ArrayList<>();
        private final List<Path> compileClasspath = new ArrayList<>();
        private final List<Path> sourceDirs = new ArrayList<>();
        private final List<Path> resourceDirs = new ArrayList<>();
        private Path classesDir;
        private String release;
        private String encoding;
        private final List<String> compilerArgs = new ArrayList<>();
        private Path workingDir;
        private Path sessionDir;
        private Path javaExecutable;
        private final Map<String, String> environment = new LinkedHashMap<>();
        private boolean hotswap = true;
        private boolean restartOnResourceChange = true;
        private boolean overlay = true;
        private boolean restoreState = true;
        private boolean fastStartup = true;
        private boolean standby = true;
        private final List<Module> modules = new ArrayList<>();

        private Builder() {}

        /**
         * Adds another module of the build whose sources are compiled on save, like the app's.
         * Its classes directory should be on the runtime classpath, so that the agent swaps
         * its classes.
         *
         * @param sourceDirs   its Java source roots
         * @param resourceDirs its resource roots
         * @param classesDir   its classes directory
         * @return this
         */
        public Builder module(List<Path> sourceDirs, List<Path> resourceDirs, Path classesDir) {
            modules.add(
                    new Module(List.copyOf(sourceDirs), List.copyOf(resourceDirs), Objects.requireNonNull(classesDir)));
            return this;
        }

        /** @param v fully qualified main class @return this */
        public Builder mainClass(String v) {
            mainClass = v;
            return this;
        }

        /** @param v program arguments @return this */
        public Builder appArgs(List<String> v) {
            appArgs.addAll(v);
            return this;
        }

        /** @param v extra JVM options for the app @return this */
        public Builder jvmArgs(List<String> v) {
            jvmArgs.addAll(v);
            return this;
        }

        /** @param v classpath to run the app with (must contain the classes directory) @return this */
        public Builder runtimeClasspath(List<Path> v) {
            runtimeClasspath.addAll(v);
            return this;
        }

        /** @param v classpath to compile changed sources against; defaults to the runtime one @return this */
        public Builder compileClasspath(List<Path> v) {
            compileClasspath.addAll(v);
            return this;
        }

        /** @param v Java source roots to watch and compile @return this */
        public Builder sourceDirs(List<Path> v) {
            sourceDirs.addAll(v);
            return this;
        }

        /** @param v resource roots to watch and copy @return this */
        public Builder resourceDirs(List<Path> v) {
            resourceDirs.addAll(v);
            return this;
        }

        /** @param v the compiled-classes output directory @return this */
        public Builder classesDir(Path v) {
            classesDir = v;
            return this;
        }

        /** @param v javac --release value, or null @return this */
        public Builder release(String v) {
            release = v;
            return this;
        }

        /** @param v source encoding, UTF-8 by default @return this */
        public Builder encoding(String v) {
            encoding = v;
            return this;
        }

        /** @param v extra javac options @return this */
        public Builder compilerArgs(List<String> v) {
            compilerArgs.addAll(v);
            return this;
        }

        /** @param v working directory of the app @return this */
        public Builder workingDir(Path v) {
            workingDir = v;
            return this;
        }

        /** @param v session directory; defaults to a "tamboui-dev" sibling of the classes dir @return this */
        public Builder sessionDir(Path v) {
            sessionDir = v;
            return this;
        }

        /** @param v java launcher to run the app with @return this */
        public Builder javaExecutable(Path v) {
            javaExecutable = v;
            return this;
        }

        /** @param v extra environment variables for the app @return this */
        public Builder environment(Map<String, String> v) {
            environment.putAll(v);
            return this;
        }

        /** @param v try hot swapping before restarting (default true) @return this */
        public Builder hotswap(boolean v) {
            hotswap = v;
            return this;
        }

        /** @param v restart when a resource changes (default true) @return this */
        public Builder restartOnResourceChange(boolean v) {
            restartOnResourceChange = v;
            return this;
        }

        /** @param v draw the status badge into the app (default true) @return this */
        public Builder overlay(boolean v) {
            overlay = v;
            return this;
        }

        /**
         * @param v carry the app's objects across restarts automatically (default true)
         * @return this
         */
        public Builder restoreState(boolean v) {
            restoreState = v;
            return this;
        }

        /** @param v use JVM flags that favour startup time (default true) @return this */
        public Builder fastStartup(boolean v) {
            fastStartup = v;
            return this;
        }

        /**
         * @param v keep the next app JVM started and prepared ahead of a restart (default true;
         *          always off on Windows)
         * @return this
         */
        public Builder standby(boolean v) {
            standby = v;
            return this;
        }

        /** @return the config */
        public DevConfig build() {
            return new DevConfig(this);
        }
    }
}
