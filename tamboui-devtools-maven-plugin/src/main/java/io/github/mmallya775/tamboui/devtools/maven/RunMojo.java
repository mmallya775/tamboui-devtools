package io.github.mmallya775.tamboui.devtools.maven;

import io.github.mmallya775.tamboui.devtools.launcher.DevConfig;
import io.github.mmallya775.tamboui.devtools.launcher.DevSession;
import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Execute;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;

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

    /** Project context key: the module as its forked build left it (see {@link #execute()}). */
    private static final String BUILT_PROJECT = RunMojo.class.getName() + ".builtProject";

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    /** The project as the forked process-classes build left it (with roots added by other plugins). */
    @Parameter(defaultValue = "${executedProject}", readonly = true)
    private MavenProject executedProject;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    private final RepositorySystem repositorySystem;

    /**
     * Main class of the app. If not set, the first of these is used: {@code -Dexec.mainClass} on the
     * command line, the {@code exec.mainClass} property of the pom, exec-maven-plugin's
     * {@code mainClass}, maven-jar-plugin's manifest {@code mainClass}. If none is set either and the
     * compiled classes contain exactly one class with a main method, that class is used.
     */
    @Parameter(property = "tamboui.mainClass")
    private String mainClass;

    /** Program arguments, one per element, e.g. {@code <argument>--demo</argument>}. */
    @Parameter
    private List<String> arguments = new ArrayList<>();

    /**
     * Program arguments as one string, added after {@code arguments}, e.g.
     * {@code -Dtamboui.args="--demo x"}. Split at spaces; quotes group words like in a shell:
     * {@code -Dtamboui.args="--title 'Hello world'"} passes two arguments.
     */
    @Parameter(property = "tamboui.args")
    private String commandlineArgs;

    /** Extra JVM options for the app, one per element, e.g. {@code <jvmArgument>-Xmx1g</jvmArgument>}. */
    @Parameter
    private List<String> jvmArguments = new ArrayList<>();

    /** Extra JVM options as one string, added after {@code jvmArguments} and split like {@code tamboui.args}. */
    @Parameter(property = "tamboui.jvmArgs")
    private String commandlineJvmArgs;

    /** Extra environment variables for the app, e.g. {@code <NO_COLOR>1</NO_COLOR>}. */
    @Parameter
    private Map<String, String> environmentVariables = Map.of();

    /** Working directory of the app. */
    @Parameter(property = "tamboui.workingDirectory", defaultValue = "${project.basedir}")
    private File workingDirectory;

    /** Where the session keeps its log ({@code dev.log}), saved state and control files. */
    @Parameter(property = "tamboui.sessionDirectory", defaultValue = "${project.build.directory}/tamboui-dev")
    private File sessionDirectory;

    /** Hot swap changed classes when the JVM allows it; {@code false} restarts the app on every change. */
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

    /** Add JVM options that make restarts faster: {@code -XX:TieredStopAtLevel=1 -Xshare:auto}. */
    @Parameter(property = "tamboui.fastStartup", defaultValue = "true")
    private boolean fastStartup;

    /**
     * Keep the next app JVM started and prepared while the app runs, so a restart only has to load
     * the app's own classes. Costs one idle JVM. Not available on Windows.
     */
    @Parameter(property = "tamboui.standby", defaultValue = "true")
    private boolean standby;

    /**
     * javac {@code --release} for recompiled sources. Defaults to what maven-compiler-plugin uses
     * (its configuration or the {@code maven.compiler.release} property).
     */
    @Parameter(property = "tamboui.release")
    private String release;

    /**
     * Source encoding for recompiled sources. Defaults to maven-compiler-plugin's {@code encoding}, or
     * {@code project.build.sourceEncoding}.
     */
    @Parameter
    private String encoding;

    /**
     * Extra javac options for recompiled sources, one per element (e.g. {@code <arg>-Xlint</arg>}), on
     * top of those taken from maven-compiler-plugin ({@code parameters}, {@code enablePreview},
     * {@code compilerArgs}, source/target/release, {@code proc}, {@code annotationProcessors} and
     * {@code annotationProcessorPaths}).
     */
    @Parameter
    private List<String> compilerArgs = new ArrayList<>();

    /**
     * Java executable to run the app with, e.g. a JetBrains Runtime's {@code bin/java} for full
     * structural hot swap. Defaults to the one running Maven.
     */
    @Parameter(property = "tamboui.java")
    private File javaExecutable;

    /** Skip the goal. */
    @Parameter(property = "tamboui.skip", defaultValue = "false")
    private boolean skip;

    /**
     * @param repositorySystem resolves annotationProcessorPaths
     */
    @Inject
    public RunMojo(RepositorySystem repositorySystem) {
        this.repositorySystem = repositorySystem;
    }

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("tamboui-dev:run skipped");
            return;
        }
        if ("pom".equals(project.getPackaging())) {
            getLog().info("Skipping " + project.getArtifactId() + ": pom packaging");
            return;
        }
        MavenProject built = executedProject != null ? executedProject : project;
        // The app module's run reads the source and resource roots of the library modules (-am)
        // from their MavenProject, which lacks what their forked build added (build-helper's
        // add-source): hand those over through the project.
        project.setContextValue(BUILT_PROJECT, built);
        Path classes = Path.of(built.getBuild().getOutputDirectory());
        String main = resolveMainClass(classes);
        if (main == null) {
            return;
        }
        warnIfNoTerminal();

        Path buildDir =
                Path.of(built.getBuild().getDirectory()).toAbsolutePath().normalize();

        List<Path> sources = built.getCompileSourceRoots().stream()
                .map(Path::of)
                .map(p -> p.toAbsolutePath().normalize())
                .filter(p -> !p.startsWith(buildDir)) // generated sources are not edited by hand
                .filter(Files::isDirectory)
                .distinct()
                .toList();
        List<Path> resources = ResourceRoots.watchable(built.getResources(), getLog()::warn);

        List<String> args = new ArrayList<>(arguments);
        List<String> jvm = new ArrayList<>(jvmArguments);
        try {
            args.addAll(Arguments.split(commandlineArgs));
            jvm.addAll(Arguments.split(commandlineJvmArgs));
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage());
        }

        CompilerSettings compiler =
                CompilerSettings.from(built.getPlugin(CompilerSettings.COMPILER_PLUGIN), built.getProperties());
        List<String> javacArgs = new ArrayList<>(compiler.javacArgs());
        javacArgs.addAll(annotationProcessingArgs(built, compiler));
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
                    .runtimeClasspath(paths(built.getRuntimeClasspathElements()))
                    .compileClasspath(paths(built.getCompileClasspathElements()))
                    .classesDir(classes)
                    .sourceDirs(sources)
                    .resourceDirs(resources)
                    .release(release != null && !release.isBlank() ? release : compiler.release())
                    .encoding(encoding != null && !encoding.isBlank() ? encoding : compiler.encoding())
                    .compilerArgs(javacArgs)
                    .workingDir(workingDirectory.toPath())
                    .sessionDir(sessionDirectory.toPath())
                    .environment(environmentVariables)
                    .hotswap(hotswap)
                    .restartOnResourceChange(restartOnResourceChange)
                    .overlay(overlay)
                    .restoreState(restoreState)
                    .fastStartup(fastStartup)
                    .standby(standby);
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
            MavenProject otherBuilt = other.getContextValue(BUILT_PROJECT) instanceof MavenProject b ? b : other;
            List<Path> sources = sourceRoots(otherBuilt);
            if (!sources.isEmpty()) {
                // Filtered resources are left out, as the app module's are.
                config.module(sources, ResourceRoots.watchable(otherBuilt.getResources(), getLog()::warn), classes);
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

    /**
     * The processor path and the generated-sources directory, as maven-compiler-plugin passes them.
     * Without them javac (JDK 23 and later) runs no processors at all, so a save in a Lombok or
     * MapStruct project failed to compile in the session.
     */
    private List<String> annotationProcessingArgs(MavenProject built, CompilerSettings compiler)
            throws MojoExecutionException {
        if (!compiler.annotationProcessing()) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        if (!compiler.processorPaths().isEmpty() && !compilerArgs.contains("-processorpath")) {
            List<String> files = new ArrayList<>();
            for (Path file : resolveProcessorPath(built, compiler.processorPaths())) {
                files.add(file.toString());
            }
            args.add("-processorpath");
            args.add(String.join(File.pathSeparator, files));
        }
        // Generated sources go where the build puts them; otherwise javac writes them next to the
        // classes and the session would move them into the classes directory.
        Path generated = compiler.generatedSourcesDirectory() != null
                ? Path.of(compiler.generatedSourcesDirectory())
                : Path.of(built.getBuild().getDirectory(), "generated-sources", "annotations");
        try {
            Files.createDirectories(generated);
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot create " + generated, e);
        }
        args.add("-s");
        args.add(generated.toAbsolutePath().toString());
        return args;
    }

    private List<Path> resolveProcessorPath(MavenProject built, List<CompilerSettings.ProcessorPath> paths)
            throws MojoExecutionException {
        CollectRequest collect = new CollectRequest();
        collect.setRepositories(built.getRemoteProjectRepositories());
        for (CompilerSettings.ProcessorPath path : paths) {
            String version = path.version() != null ? path.version() : managedVersion(built, path);
            if (version == null) {
                throw new MojoExecutionException("No version for annotation processor path " + path.groupId() + ":"
                        + path.artifactId() + " (neither in the path nor in dependencyManagement)");
            }
            List<Exclusion> exclusions = path.exclusions().stream()
                    .map(e -> e.split(":", 2))
                    .map(e -> new Exclusion(e[0], e.length > 1 ? e[1] : "*", "*", "*"))
                    .toList();
            collect.addDependency(new Dependency(
                    new DefaultArtifact(path.groupId(), path.artifactId(), path.classifier(), path.type(), version),
                    "runtime",
                    false,
                    exclusions));
        }
        try {
            return repositorySystem
                    .resolveDependencies(session.getRepositorySession(), new DependencyRequest(collect, null))
                    .getArtifactResults()
                    .stream()
                    .map(result -> result.getArtifact().getFile().toPath())
                    .toList();
        } catch (DependencyResolutionException e) {
            throw new MojoExecutionException("Cannot resolve annotationProcessorPaths: " + e.getMessage(), e);
        }
    }

    private static String managedVersion(MavenProject built, CompilerSettings.ProcessorPath path) {
        if (built.getDependencyManagement() == null) {
            return null;
        }
        return built.getDependencyManagement().getDependencies().stream()
                .filter(d -> d.getGroupId().equals(path.groupId())
                        && d.getArtifactId().equals(path.artifactId()))
                .map(org.apache.maven.model.Dependency::getVersion)
                .findFirst()
                .orElse(null);
    }

    private boolean isLastProject() {
        List<MavenProject> projects = session.getProjects();
        return projects.get(projects.size() - 1).getId().equals(project.getId());
    }

    /**
     * @return the main class, or null if this module should be skipped
     */
    private String resolveMainClass(Path classes) throws MojoExecutionException {
        // In a reactor build (e.g. -pl app -am) only the app module is run; libraries built before it
        // are skipped unless they hold the configured main class themselves.
        boolean mayRun = session.getProjects().size() <= 1 || isLastProject();
        String configured = MainClasses.configured(
                mainClass,
                session.getUserProperties(),
                project.getProperties(),
                project.getPlugin(MainClasses.EXEC_PLUGIN),
                project.getPlugin(MainClasses.JAR_PLUGIN));
        if (configured != null) {
            if (!mayRun && !Files.exists(classes.resolve(configured.replace('.', '/') + ".class"))) {
                getLog().info("Skipping " + project.getArtifactId() + ": " + configured + " is not in this module");
                return null;
            }
            return configured;
        }
        if (!mayRun) {
            getLog().info("Skipping " + project.getArtifactId() + ": no main class configured");
            return null;
        }
        List<String> found;
        try {
            found = MainClasses.find(classes);
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot look for a main class in " + classes, e);
        }
        if (found.size() == 1) {
            getLog().info("Main class: " + found.get(0) + " (the only one found; set <mainClass> to choose)");
            return found.get(0);
        }
        String how = """
            Add
                <configuration><mainClass>com.example.App</mainClass></configuration>
            to tamboui-devtools-maven-plugin, set the exec.mainClass property, \
            or pass -Dtamboui.mainClass=com.example.App\
            """;
        if (found.isEmpty()) {
            throw new MojoExecutionException("No main class configured, and none found in " + classes + ". " + how);
        }
        throw new MojoExecutionException(
                "No main class configured, and several found: " + String.join(", ", found) + ". " + how);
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
}
