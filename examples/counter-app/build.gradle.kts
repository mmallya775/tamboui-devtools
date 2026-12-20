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

val tambouiDevtools = "io.github.mmallya775:tamboui-devtools:0.1.0-SNAPSHOT"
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
val tambouiDevTask = tasks.register("tambouiDev") {
    group = "application"
    description = "Prepares a TamboUI dev session; start it with: java @build/tamboui-dev.args"
    dependsOn(tasks.named("classes"))

    val main = sourceSets.main.get()
    val mainClass = "com.example.counter.CounterApp"
    val launcherClasspath = tambouiDev
    val classesDir = main.java.destinationDirectory
    val runtimeClasspath = main.runtimeClasspath
    val compileClasspath = main.compileClasspath
    val sources = main.java.srcDirs
    val resources = main.resources.srcDirs
    val argsFile = layout.buildDirectory.file("tamboui-dev.args")
    outputs.file(argsFile)
    outputs.upToDateWhen { false }

    doLast {
        fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val args = listOf(
            "-cp", launcherClasspath.asPath,
            "io.github.mmallya775.tamboui.devtools.launcher.DevLauncher",
            "--main", mainClass,
            "--classes", classesDir.get().asFile.path,
            "--classpath", runtimeClasspath.asPath,
            "--compile-classpath", compileClasspath.asPath,
            "--sources", sources.joinToString(File.pathSeparator),
            "--resources", resources.joinToString(File.pathSeparator),
            "--release", "25",
        )
        argsFile.get().asFile.writeText(args.joinToString("\n", transform = ::quote) + "\n")
        println("Start the dev session with:  java @" + argsFile.get().asFile.relativeTo(projectDir))
    }
}
