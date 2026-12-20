package io.github.mmallya775.tamboui.devtools.maven;

import io.github.mmallya775.tamboui.devtools.launcher.DevConfig;
import io.github.mmallya775.tamboui.devtools.launcher.DevSession;
import java.io.Console;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Execute;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Runs the application in dev mode: code changes are compiled as you save and hot-swapped into the
 * running app (keeping its state); changes the JVM cannot swap restart the app automatically.
 * <p>
 * Run it from a real terminal: {@code mvn tamboui-dev:run}. Press the app's own quit key to end
 * the session.
 */
@Mojo(name = "run", requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME, threadSafe = true)
@Execute(phase = LifecyclePhase.PROCESS_CLASSES)
public class RunMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    /**
     * Main class of the app. Defaults to the {@code exec.mainClass} property or the
     * {@code mainClass} configured for exec-maven-plugin.
     */
    @Parameter(property = "tamboui.mainClass")
    private String mainClass;

    /** Program arguments. */
    @Parameter
    private List<String> arguments = new ArrayList<>();

    /** Program arguments as one space-separated string, e.g. {@code -Dtamboui.args="--demo x"}. */
    @Parameter(property = "tamboui.args")
    private String commandlineArgs;

    /** Extra JVM options for the app. */
    @Parameter
    private List<String> jvmArguments = new ArrayList<>();

    /** Extra JVM options as one space-separated string. */
    @Parameter(property = "tamboui.jvmArgs")
    private String commandlineJvmArgs;

    /** Environment variables for the app. */
    @Parameter
    private Map<String, String> environmentVariables = Map.of();

    /** Working directory of the app. */
    @Parameter(property = "tamboui.workingDirectory", defaultValue = "${project.basedir}")
    private File workingDirectory;

    /** Where logs, saved state and control files of the session live. */
    @Parameter(property = "tamboui.sessionDirectory", defaultValue = "${project.build.directory}/tamboui-dev")
    private File sessionDirectory;

    /** Try to hot swap changed classes before falling back to a restart. */
    @Parameter(property = "tamboui.hotswap", defaultValue = "true")
    private boolean hotswap;

    /** Restart the app when a resource (e.g. a .tcss stylesheet) changes. */
    @Parameter(property = "tamboui.restartOnResourceChange", defaultValue = "true")
    private boolean restartOnResourceChange;

    /** Draw the reload / compile-error badge in the bottom-right corner of the app. */
    @Parameter(property = "tamboui.overlay", defaultValue = "true")
    private boolean overlay;

    /**
     * Carry the app's in-memory state (its objects, scroll positions, selections) across restarts,
     * without any code in the app.
     */
    @Parameter(property = "tamboui.restoreState", defaultValue = "true")
    private boolean restoreState;

    /** Add JVM options that make restarts faster (C1 only, CDS). */
    @Parameter(property = "tamboui.fastStartup", defaultValue = "true")
    private boolean fastStartup;

    /**
     * javac {@code --release} for recompiled sources. Defaults to what maven-compiler-plugin uses
     * (its configuration or the {@code maven.compiler.release} property).
     */
    @Parameter(property = "tamboui.release")
    private String release;

    /** Source encoding for recompiled sources. */
    @Parameter(defaultValue = "${project.build.sourceEncoding}")
    private String encoding;

    /**
     * Extra javac options for recompiled sources, on top of those taken from maven-compiler-plugin
     * ({@code parameters}, {@code enablePreview}, {@code compilerArgs}, source/target/release).
     */
    @Parameter
    private List<String> compilerArgs = new ArrayList<>();

    /** Java executable to run the app with. Defaults to the one running Maven. */
    @Parameter(property = "tamboui.java")
    private File javaExecutable;

    /** Skip the goal. */
    @Parameter(property = "tamboui.skip", defaultValue = "false")
    private boolean skip;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("tamboui-dev:run skipped");
            return;
        }
        boolean multiModule = session.getProjects().size() > 1;
        if ("pom".equals(project.getPackaging())) {
            getLog().info("Skipping " + project.getArtifactId() + ": pom packaging");
            return;
        }
        String main = resolveMainClass();
        if (main == null) {
            if (multiModule && !isLastProject()) {
                // e.g. a library module built by -am before the app module
                getLog().info("Skipping " + project.getArtifactId() + ": no main class configured");
                return;
            }
            throw new MojoExecutionException("""
                No main class configured. Either add
                    <configuration><mainClass>com.example.App</mainClass></configuration>
                to tamboui-devtools-maven-plugin, set the exec.mainClass property, \
                or pass -Dtamboui.mainClass=com.example.App\
                """);
        }
        warnIfNoTerminal();

        Path classes = Path.of(project.getBuild().getOutputDirectory());
        Path buildDir =
                Path.of(project.getBuild().getDirectory()).toAbsolutePath().normalize();

        List<Path> sources = project.getCompileSourceRoots().stream()
                .map(Path::of)
                .map(p -> p.toAbsolutePath().normalize())
                .filter(p -> !p.startsWith(buildDir)) // generated sources are not edited by hand
                .filter(Files::isDirectory)
                .toList();
        List<Path> resources = project.getResources().stream()
                .map(Resource::getDirectory)
                .map(Path::of)
                .filter(Files::isDirectory)
                .toList();
        boolean filtered = project.getResources().stream().anyMatch(Resource::isFiltering);
        if (filtered) {
            getLog().warn("Resource filtering is not applied to resources copied in dev mode.");
        }

        List<String> args = new ArrayList<>(arguments);
        args.addAll(split(commandlineArgs));
        List<String> jvm = new ArrayList<>(jvmArguments);
        jvm.addAll(split(commandlineJvmArgs));

        CompilerSettings compiler =
                CompilerSettings.from(project.getPlugin(CompilerSettings.COMPILER_PLUGIN), project.getProperties());
        List<String> javacArgs = new ArrayList<>(compiler.javacArgs());
        javacArgs.addAll(compilerArgs);
        if (compiler.enablePreview() && !jvm.contains("--enable-preview")) {
            jvm.add("--enable-preview"); // classes compiled with preview features need it to load
        }

        DevConfig.Builder config;
        try {
            config = DevConfig.builder()
                    .mainClass(main)
                    .appArgs(args)
                    .jvmArgs(jvm)
                    .runtimeClasspath(paths(project.getRuntimeClasspathElements()))
                    .compileClasspath(paths(project.getCompileClasspathElements()))
                    .classesDir(classes)
                    .sourceDirs(sources)
                    .resourceDirs(resources)
                    .release(release != null && !release.isBlank() ? release : compiler.release())
                    .encoding(encoding)
                    .compilerArgs(javacArgs)
                    .workingDir(workingDirectory.toPath())
                    .sessionDir(sessionDirectory.toPath())
                    .environment(environmentVariables)
                    .hotswap(hotswap)
                    .restartOnResourceChange(restartOnResourceChange)
                    .overlay(overlay)
                    .restoreState(restoreState)
                    .fastStartup(fastStartup);
        } catch (Exception e) {
            throw new MojoExecutionException("Cannot resolve the project classpath", e);
        }
        if (javaExecutable != null) {
            config.javaExecutable(javaExecutable.toPath());
        }
        addReactorModules(config);

        getLog().info("Starting " + main + " in dev mode. Edit and save sources; changes apply live.");
        getLog().info("Session log: " + sessionDirectory.toPath().resolve("dev.log"));
        try {
            int exit = new DevSession(config.build(), System.err).run();
            if (exit != 0) {
                throw new MojoExecutionException("App exited with code " + exit);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (MojoExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw new MojoExecutionException("Dev session failed: " + e.getMessage(), e);
        }
    }

    /**
     * Other modules of this build whose classes directory the app runs from (with {@code -am}):
     * their sources are compiled on save too.
     */
    private void addReactorModules(DevConfig.Builder config) throws MojoExecutionException {
        List<Path> runtime;
        try {
            runtime = paths(project.getRuntimeClasspathElements()).stream()
                    .map(p -> p.toAbsolutePath().normalize())
                    .toList();
        } catch (Exception e) {
            throw new MojoExecutionException("Cannot resolve the project classpath", e);
        }
        for (MavenProject other : session.getProjects()) {
            if (other.getId().equals(project.getId()) || "pom".equals(other.getPackaging())) {
                continue;
            }
            Path classes = Path.of(other.getBuild().getOutputDirectory())
                    .toAbsolutePath()
                    .normalize();
            if (!runtime.contains(classes)) {
                continue;
            }
            List<Path> sources = sourceRoots(other);
            if (!sources.isEmpty()) {
                config.module(sources, resourceRoots(other), classes);
                getLog().info("Also compiling sources of " + other.getArtifactId() + " on save");
            }
        }
    }

    private static List<Path> sourceRoots(MavenProject p) {
        Path buildDir = Path.of(p.getBuild().getDirectory()).toAbsolutePath().normalize();
        return p.getCompileSourceRoots().stream()
                .map(Path::of)
                .map(path -> path.toAbsolutePath().normalize())
                .filter(path -> !path.startsWith(buildDir)) // generated sources are not edited by hand
                .filter(Files::isDirectory)
                .toList();
    }

    private static List<Path> resourceRoots(MavenProject p) {
        return p.getResources().stream()
                .map(Resource::getDirectory)
                .map(Path::of)
                .filter(Files::isDirectory)
                .toList();
    }

    private boolean isLastProject() {
        List<MavenProject> projects = session.getProjects();
        return projects.get(projects.size() - 1).getId().equals(project.getId());
    }

    private String resolveMainClass() {
        if (mainClass != null && !mainClass.isBlank()) {
            return mainClass;
        }
        String fromProperty = project.getProperties().getProperty("exec.mainClass");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return fromProperty;
        }
        Plugin exec = project.getPlugin("org.codehaus.mojo:exec-maven-plugin");
        if (exec != null && exec.getConfiguration() instanceof Xpp3Dom dom && dom.getChild("mainClass") != null) {
            String value = dom.getChild("mainClass").getValue();
            if (value != null && !value.isBlank() && !value.contains("${")) {
                return value.strip();
            }
        }
        return null;
    }

    private void warnIfNoTerminal() {
        Console console = System.console();
        if (console == null || !console.isTerminal()) {
            getLog().warn("No interactive terminal detected. TamboUI needs a real TTY: run this goal "
                    + "from a terminal (e.g. IntelliJ's Terminal tool window), not a Run configuration.");
        }
    }

    private static List<Path> paths(List<String> elements) {
        return elements.stream().map(Path::of).toList();
    }

    private static List<String> split(String line) {
        if (line == null || line.isBlank()) {
            return List.of();
        }
        return Arrays.stream(line.trim().split("\\s+")).toList();
    }
}
