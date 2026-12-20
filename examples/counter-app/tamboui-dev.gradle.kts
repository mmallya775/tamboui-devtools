// TamboUI DevTools for Gradle: copy this file next to your build.gradle.kts and add
//
//     extra["tambouiDevVersion"] = "0.1.0"              // optional: the DevTools version (default)
//     extra["tambouiDevMainClass"] = "com.example.App"  // not needed with the application plugin
//     extra["tambouiDevJvmArgs"] = listOf("-Xmx512m")   // optional: options of the app's JVM
//     extra["tambouiDevAppArgs"] = listOf("--verbose")  // optional: the app's arguments
//     apply(from = "tamboui-dev.gradle.kts")
//
// Then  gradle tambouiDev  prints the command that starts the dev session in your terminal:
// Gradle runs tasks in its daemon, which has no terminal, so the session is started by `java`
// with the argument file this task writes (build/tamboui-dev.args).
//
// The task takes the classpath, sources and javac settings (release, encoding, compilerArgs,
// annotation processors) from the main source set and compileJava, and runs the session on the
// build's Java toolchain. Library projects of the same build that the app depends on run from
// their classes directories instead of their jars, and (from DevTools 0.2.0) their sources are
// recompiled on save too. Works with the configuration cache.

val tambouiDevVersion = providers.provider { findProperty("tambouiDevVersion")?.toString() ?: "0.1.0" }

val tambouiDevLauncher = configurations.create("tambouiDev") {
    isCanBeConsumed = false
    defaultDependencies {
        add(project.dependencies.create("io.github.mmallya775:tamboui-devtools:" + tambouiDevVersion.get()))
    }
}

abstract class TambouiDevArgs : DefaultTask() {
    @get:Input abstract val mainClass: Property<String>
    @get:Internal abstract val launcherClasspath: ConfigurableFileCollection
    @get:Internal abstract val javaExecutable: RegularFileProperty
    @get:Internal abstract val classesDir: DirectoryProperty
    @get:Internal abstract val runtimeClasspath: ConfigurableFileCollection
    @get:Internal abstract val compileClasspath: ConfigurableFileCollection
    @get:Internal abstract val sourceDirs: ConfigurableFileCollection
    @get:Internal abstract val resourceDirs: ConfigurableFileCollection
    @get:Input @get:Optional abstract val release: Property<Int>
    @get:Input @get:Optional abstract val encoding: Property<String>
    @get:Input abstract val compilerArgs: ListProperty<String>
    @get:Internal abstract val processorPath: ConfigurableFileCollection
    @get:Internal abstract val generatedSourcesDir: DirectoryProperty
    @get:Input abstract val jvmArgs: ListProperty<String>
    @get:Input abstract val appArgs: ListProperty<String>
    /** Library projects: (jar, classes and resources dirs, sources, resource sources). */
    @get:Internal abstract val libraries: ListProperty<List<String>>
    @get:Input abstract val watchLibraries: Property<Boolean>
    @get:Internal abstract val sessionDir: DirectoryProperty
    @get:OutputFile abstract val argsFile: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun write() {
        fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        fun existing(files: Iterable<File>) = files.filter { it.exists() }.joinToString(File.pathSeparator)
        fun split(path: String) = path.split(File.pathSeparator).filter { it.isNotEmpty() }.map(::File)
        // A library project's jar is replaced by its output directories, which the session
        // recompiles into; Gradle would otherwise put the jar on the runtime classpath.
        val libraryOutputs = libraries.get().associate { it[0] to it[1] }
        val classpath = runtimeClasspath.files.flatMap { file -> libraryOutputs[file.path]?.let(::split) ?: listOf(file) }
        val args = mutableListOf(
            // annotation processors such as Lombok make the JDK print a warning when the session
            // compiles in this JVM, which would land on the app's screen
            "--sun-misc-unsafe-memory-access=allow",
            "-cp", launcherClasspath.asPath,
            "io.github.mmallya775.tamboui.devtools.launcher.DevLauncher",
            "--main", mainClass.get(),
            "--java", javaExecutable.get().asFile.path,
            "--classes", classesDir.get().asFile.path,
            "--classpath", classpath.joinToString(File.pathSeparator),
            "--compile-classpath", compileClasspath.asPath,
            "--session", sessionDir.get().asFile.path,
        )
        existing(sourceDirs).takeIf { it.isNotEmpty() }?.let { args += listOf("--sources", it) }
        existing(resourceDirs).takeIf { it.isNotEmpty() }?.let { args += listOf("--resources", it) }
        if (watchLibraries.get()) {
            for ((_, outputs, sources, resources) in libraries.get()) {
                val classes = split(outputs).first().path
                val src = existing(split(sources)).takeIf { it.isNotEmpty() } ?: continue
                val res = existing(split(resources))
                args += listOf("--module", "classes=$classes,sources=$src" + (if (res.isEmpty()) "" else ",resources=$res"))
            }
        }
        release.orNull?.let { args += listOf("--release", it.toString()) }
        encoding.orNull?.let { args += listOf("--encoding", it) }
        val javac = compilerArgs.get().toMutableList()
        if (!processorPath.isEmpty) {
            javac += listOf("-processorpath", processorPath.asPath)
        }
        if (generatedSourcesDir.isPresent) {
            generatedSourcesDir.get().asFile.mkdirs()
            javac += listOf("-s", generatedSourcesDir.get().asFile.path)
        }
        javac.forEach { args += listOf("--compiler-arg", it) }
        jvmArgs.get().forEach { args += listOf("--jvm-arg", it) }
        if (appArgs.get().isNotEmpty()) {
            args += "--"
            args += appArgs.get()
        }
        val file = argsFile.get().asFile
        file.writeText(args.joinToString("\n", transform = ::quote) + "\n")
        val java = javaExecutable.get().asFile.path
        val windows = File.separatorChar == '\\'
        fun shell(s: String) = when {
            s.all { it.isLetterOrDigit() || it in "/._-+:@=,\\" && (windows || it != '\\') } -> s
            windows -> "\"" + s + "\""
            else -> "'" + s.replace("'", "'\\''") + "'"
        }
        logger.lifecycle("Start the dev session with:  " + shell(java) + " " + shell("@" + file.path))
    }
}

/** The library projects of this build that `configuration` reaches, depth first. */
fun libraryProjects(configuration: Configuration): List<Project> {
    val found = LinkedHashSet<Project>()
    fun visit(c: Configuration) {
        for (dependency in c.allDependencies.withType(ProjectDependency::class.java)) {
            val p = project.project(dependency.path)
            if (p != project && p.plugins.hasPlugin("java") && found.add(p)) {
                p.configurations.findByName("runtimeClasspath")?.let(::visit)
            }
        }
    }
    visit(configuration)
    return found.toList()
}

// Read here, outside the task's configuration block, where `the<...>()` and `findProperty` would
// mean the task's extensions and properties instead of the project's.
val javaExtension = the<JavaPluginExtension>()
val mainSourceSet = the<SourceSetContainer>()["main"]
val toolchainJava = extensions.getByType<JavaToolchainService>().launcherFor(javaExtension.toolchain)
val tambouiDevMainClass = providers.provider {
    findProperty("tambouiDevMainClass")?.toString()
        ?: extensions.findByType<JavaApplication>()?.mainClass?.orNull
        ?: throw GradleException("tambouiDev: set extra[\"tambouiDevMainClass\"], or mainClass of the application plugin")
}
fun listProperty(name: String) = providers.provider { (findProperty(name) as? Iterable<*>)?.map { it.toString() } ?: listOf() }

tasks.register<TambouiDevArgs>("tambouiDev") {
    group = "application"
    description = "Prepares a TamboUI dev session and prints the command that starts it"

    val compileJava = tasks.named<JavaCompile>("compileJava")
    val libs = configurations.named("runtimeClasspath").map(::libraryProjects)
    dependsOn(tasks.named("classes"))
    dependsOn(libs.map { list -> list.map { it.tasks.named("classes") } })

    mainClass = tambouiDevMainClass
    launcherClasspath.from(tambouiDevLauncher)
    javaExecutable = toolchainJava.map { it.executablePath }
    classesDir = mainSourceSet.java.destinationDirectory
    runtimeClasspath.from(mainSourceSet.runtimeClasspath)
    compileClasspath.from(mainSourceSet.compileClasspath)
    sourceDirs.from(mainSourceSet.java.srcDirs)
    resourceDirs.from(mainSourceSet.resources.srcDirs)
    libraries = libs.map { list ->
        list.map { p ->
            val lib = p.the<SourceSetContainer>()["main"]
            val jar = p.tasks.named<Jar>("jar").get().archiveFile.get().asFile.path
            val outputs = listOf(lib.java.destinationDirectory.get().asFile) + listOfNotNull(lib.output.resourcesDir)
            listOf(
                jar,
                outputs.joinToString(File.pathSeparator) { it.path },
                lib.java.srcDirs.joinToString(File.pathSeparator) { it.path },
                lib.resources.srcDirs.joinToString(File.pathSeparator) { it.path },
            )
        }
    }
    // DevTools 0.1.0 has no --module option: library sources are only recompiled from 0.2.0 on
    watchLibraries = tambouiDevVersion.map { it != "0.1.0" }
    release = compileJava.flatMap { it.options.release }.orElse(javaExtension.toolchain.languageVersion.map { it.asInt() })
    encoding = compileJava.map { it.options.encoding ?: "UTF-8" }
    compilerArgs = compileJava.map { it.options.compilerArgs.toList() }
    processorPath.from(compileJava.map { it.options.annotationProcessorPath ?: files() })
    generatedSourcesDir = compileJava.flatMap { it.options.generatedSourceOutputDirectory }
    jvmArgs = listProperty("tambouiDevJvmArgs")
    appArgs = listProperty("tambouiDevAppArgs")
    sessionDir = layout.buildDirectory.dir("tamboui-dev")
    argsFile = layout.buildDirectory.file("tamboui-dev.args")
}
