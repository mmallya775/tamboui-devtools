plugins {
    application
}

repositories {
    mavenLocal() // only for a -SNAPSHOT version of DevTools, installed with `mvn install`
    mavenCentral()
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

application {
    mainClass = "com.example.counter.CounterApp"
}

// Released versions come from Maven Central, e.g. 0.1.0.
val tambouiDevtoolsVersion = "0.2.0-SNAPSHOT"

dependencies {
    implementation("dev.tamboui:tamboui-tui:0.7.0")
    implementation("dev.tamboui:tamboui-widgets:0.7.0")
    implementation("dev.tamboui:tamboui-jline3-backend:0.7.0")
    implementation("io.github.mmallya775:tamboui-devtools:$tambouiDevtoolsVersion") // optional: only for DevState
}

// `gradle tambouiDev` prints the command that starts the dev session (see tamboui-dev.gradle.kts).
extra["tambouiDevVersion"] = tambouiDevtoolsVersion
apply(from = "tamboui-dev.gradle.kts")
