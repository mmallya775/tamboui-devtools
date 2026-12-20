plugins {
    java
}

repositories {
    mavenLocal()
    mavenCentral()
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

val tambouiDevtools = "io.github.mmallya775:tamboui-devtools:0.2.0-SNAPSHOT"
val tambouiDev by configurations.creating

dependencies {
    implementation("dev.tamboui:tamboui-tui:0.7.0")
    implementation("dev.tamboui:tamboui-widgets:0.7.0")
    implementation("dev.tamboui:tamboui-jline3-backend:0.7.0")
    implementation(tambouiDevtools)   // optional: only for DevState
    tambouiDev(tambouiDevtools)
}

// ./gradlew tambouiDev  then, in a terminal:  java @build/tamboui-dev.args
// (Gradle runs tasks in its daemon, which has no TTY, so the dev session is started by `java`.)
// The task reads javac settings (release, encoding, compilerArgs, annotation processors) from
// compileJava, so classes recompiled in the session match the build's. It works with the
// configuration cache.
abstract class TambouiDevArgs : DefaultTask() {
    @get:Input abstract val mainClass: Property<String>
    @get:Internal abstract val launcherClasspath: ConfigurableFileCollection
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
    @get:Internal abstract val sessionDir: DirectoryProperty
    @get:OutputFile abstract val argsFile: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun write() {
        fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        fun existing(files: FileCollection) = files.files.filter { it.exists() }.joinToString(File.pathSeparator)
        val args = mutableListOf(
            // annotation processors such as Lombok make the JDK print a warning when the session
            // compiles in this JVM, which would land on the app's screen
            "--sun-misc-unsafe-memory-access=allow",
            "-cp", launcherClasspath.asPath,
            "io.github.mmallya775.tamboui.devtools.launcher.DevLauncher",
            "--main", mainClass.get(),
            "--classes", classesDir.get().asFile.path,
            "--classpath", runtimeClasspath.asPath,
            "--compile-classpath", compileClasspath.asPath,
            "--session", sessionDir.get().asFile.path,
        )
        existing(sourceDirs).takeIf { it.isNotEmpty() }?.let { args += listOf("--sources", it) }
        existing(resourceDirs).takeIf { it.isNotEmpty() }?.let { args += listOf("--resources", it) }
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
        logger.lifecycle("Start the dev session with:  java @" + file.path)
    }
}

tasks.register<TambouiDevArgs>("tambouiDev") {
    group = "application"
    description = "Prepares a TamboUI dev session; start it with: java @build/tamboui-dev.args"
    dependsOn(tasks.named("classes"))

    val main = sourceSets.main.get()
    val compileJava = tasks.named<JavaCompile>("compileJava")
    mainClass = "com.example.counter.CounterApp"
    launcherClasspath.from(tambouiDev)
    classesDir = main.java.destinationDirectory
    runtimeClasspath.from(main.runtimeClasspath)
    compileClasspath.from(main.compileClasspath)
    sourceDirs.from(main.java.srcDirs)
    resourceDirs.from(main.resources.srcDirs)
    release = compileJava.flatMap { it.options.release }.orElse(java.toolchain.languageVersion.map { it.asInt() })
    encoding = compileJava.map { it.options.encoding ?: "UTF-8" }
    compilerArgs = compileJava.map { it.options.compilerArgs.toList() }
    processorPath.from(compileJava.map { it.options.annotationProcessorPath ?: files() })
    generatedSourcesDir = compileJava.flatMap { it.options.generatedSourceOutputDirectory }
    jvmArgs = listOf<String>()
    appArgs = listOf<String>()
    sessionDir = layout.buildDirectory.dir("tamboui-dev")
    argsFile = layout.buildDirectory.file("tamboui-dev.args")
}
