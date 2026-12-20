# TamboUI DevTools

Hot reload for [TamboUI](https://github.com/tamboui/tamboui) terminal apps, in the spirit of
Spring Boot DevTools. Edit your layout, save, and the running app shows it, usually in under a
second, **without losing its state**.

```
mvn tamboui-dev:run
```

- **Hot swap.** Edits to method bodies (render code, layout, lambdas, event handlers) are swapped
  into the running JVM, and the UI repaints on its own. State in memory stays where it was.
- **Automatic restart.** Changes the JVM can't swap (new fields or methods, changed records or
  enums, resources such as `.tcss` files) restart the app for you. The terminal is restored
  properly between runs.
- **State across restarts.** Wrap your state in `DevState.retain(...)` and it survives restarts.
- **Built-in compiler.** Saved `.java` files are compiled straight away, so it doesn't matter which
  IDE you use or how it is set up.
- **In-app feedback.** A badge in the bottom-right corner shows `⟳ reloaded 1 class`, or the first
  compile error while your code doesn't compile. The app keeps running in the meantime.
- **Recovering from errors.** If render code throws and TamboUI shows its error screen, swapping in
  the fix takes the app straight back.

## Why

TamboUI needs a real terminal (TTY). IntelliJ's Run window doesn't provide one, so in practice you
run `mvn compile exec:java` in a terminal and restart it after every change, which loses your app's
state each time. This plugin replaces that loop.

## Quick start (Maven)

1. Build and install DevTools into your local repository (it isn't on Maven Central):

   ```bash
   git clone <this repo> && cd tamboui-devtools
   mvn install
   ```

2. Add the plugin to your app's `pom.xml`. This is the only required change:

   ```xml
   <plugin>
       <groupId>cloud.mallya</groupId>
       <artifactId>tamboui-devtools-maven-plugin</artifactId>
       <version>0.1.0-SNAPSHOT</version>
       <configuration>
           <mainClass>com.example.App</mainClass>
       </configuration>
   </plugin>
   ```

   If you already configure `exec-maven-plugin` with a `<mainClass>`, or set the `exec.mainClass`
   property, you can leave out `<configuration>`: the main class is picked up from there.

3. In a terminal (IntelliJ's **Terminal** tool window works fine), run:

   ```bash
   mvn tamboui-dev:run
   ```

   This compiles the project first; you don't need `mvn compile` beforehand. Now edit and save.
   Quit the app as usual (for example with `q`) to end the session.

Try it on the bundled example: `cd examples/counter-app && mvn tamboui-dev:run`, press `+` a few
times, then change a title in `View.java` and save.

## Hot swap vs. restart

| You change… | What happens | State |
|---|---|---|
| Body of a method or lambda, render or layout code, strings, colours, constraints | hot swap, then repaint | kept, untouched |
| A class not loaded yet, or a brand-new class | loaded fresh when first used | kept |
| Added or removed fields or methods, signatures, records, enums, supertypes | restart | kept via `DevState` |
| Resources (`src/main/resources`) | copied, then restart | kept via `DevState` |
| A `static final` constant, or a method signature used elsewhere | the files using it are recompiled too, then hot swap or restart | kept |
| A compile error | nothing; the badge shows the error (until *that* file compiles) and the app keeps running | kept |
| The app crashes or exits with an error | waits for your next good change, then starts it again | kept via `DevState` |

The JVM's standard hot swap can only replace method bodies. Two side effects of that: static
initializers and field initializers don't run again after a swap, and the new code runs the next
time the method is *called*. A loop already running inside an old method body keeps running the
old code.

## Keeping state across restarts: `DevState`

To use `DevState`, add the runtime artifact (optional, it has no dependencies of its own):

```xml
<dependency>
    <groupId>cloud.mallya</groupId>
    <artifactId>tamboui-devtools</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <optional>true</optional>
</dependency>
```

```java
class AppState implements Serializable {
    int selected;
    List<String> items = new ArrayList<>();
}

AppState state = DevState.retain("app", AppState::new);   // mutate it freely
```

- In dev mode, the object is saved when the app stops and handed back on the next start.
- Outside dev mode (`java -jar`, tests), `retain` simply returns `AppState::new`'s result and
  nothing is written, so it is safe to leave in production code.
- Values are matched to your *current* classes field by field, so you can keep editing the state
  class. Fields added since the save start at `0` / `false` / `null`, because constructors and field
  initializers don't run when a value is restored. Removed fields are ignored. If a value can't be
  read at all (for example a field changed type), `retain` returns the initial value.
- For immutable state (records) that you replace rather than mutate, call
  `DevState.put("app", newState)` after each change.

## Configuration

All settings are optional except the main class.

| Parameter | Property | Default | Description |
|---|---|---|---|
| `mainClass` | `tamboui.mainClass` | `exec.mainClass` / exec plugin | Main class of the app |
| `arguments` | `tamboui.args` (space-separated) | | Program arguments |
| `jvmArguments` | `tamboui.jvmArgs` (space-separated) | | JVM options for the app |
| `environmentVariables` | | | Extra environment variables |
| `workingDirectory` | `tamboui.workingDirectory` | `${project.basedir}` | Working directory of the app |
| `hotswap` | `tamboui.hotswap` | `true` | `false` = always restart |
| `restartOnResourceChange` | `tamboui.restartOnResourceChange` | `true` | Restart when resources change |
| `overlay` | `tamboui.overlay` | `true` | Draw the status badge |
| `fastStartup` | `tamboui.fastStartup` | `true` | Add `-XX:TieredStopAtLevel=1 -Xshare:auto` for faster restarts |
| `release` | `tamboui.release` | `${maven.compiler.release}` | `--release` used when recompiling |
| `compilerArgs` | | | Extra `javac` options, e.g. `-parameters`, `-proc:full` |
| `javaExecutable` | `tamboui.java` | Maven's JDK | `java` used to run the app |
| `sessionDirectory` | `tamboui.sessionDirectory` | `target/tamboui-dev` | Log, saved state, control files |

Example: `mvn tamboui-dev:run -Dtamboui.args="--theme dark" -Dtamboui.hotswap=false`.

## Gradle

Gradle runs tasks inside its daemon, which has no TTY, so a TUI can't run inside a Gradle task.
Instead, a small task writes a Java argument file, and you start the session with `java` yourself.
See [`examples/counter-app/build.gradle.kts`](examples/counter-app/build.gradle.kts). In short:

```kotlin
repositories { mavenLocal(); mavenCentral() }

val tambouiDev by configurations.creating
dependencies {
    tambouiDev("cloud.mallya:tamboui-devtools:0.1.0-SNAPSHOT")
}
// plus the `tambouiDev` task from the example, with your main class
```

```bash
./gradlew tambouiDev          # compiles and writes build/tamboui-dev.args
java @build/tamboui-dev.args  # run this in a terminal
```

## Other build tools: the CLI

The supervisor is a plain Java program in the `tamboui-devtools` jar:

```bash
java -cp tamboui-devtools-0.1.0-SNAPSHOT.jar cloud.mallya.tamboui.devtools.launcher.DevLauncher \
    --main com.example.App \
    --classes target/classes \
    --classpath "target/classes:$(cat cp.txt)" \
    --sources src/main/java --resources src/main/resources \
    -- app arguments
```

Run it with no arguments to see every option.

## How it works

```
 terminal ─┬─ supervisor (Maven JVM or DevLauncher)
           │    • watches src/main/java + src/main/resources
           │    • compiles changed .java files in-process (javax.tools), plus the files that
           │      depend on them when their API or constants changed, then publishes the
           │      result to target/classes only if the whole batch compiled
           │    • copies changed resources into target/classes
           │    • writes target/tamboui-dev/compile.status and dev.log
           │    • starts the app, and starts it again when asked to
           │
           └─ app JVM (inherits the TTY)  java -javaagent:tamboui-devtools.jar …
                • agent watches target/classes
                • changed classes → Instrumentation.redefineClasses → repaint
                • refused (structural change) or resource changed →
                    write restart marker, TuiRunner.quit(), exit → supervisor relaunches
                • instruments TuiRunner's constructor (JDK ClassFile API) to know the runners,
                  so it can repaint them, quit them, and draw the badge
```

- The app gets the real terminal, because the child process inherits the supervisor's
  stdin/stdout/stderr. That's also why you need to start the session from a terminal.
- While the app runs, the supervisor prints nothing to the terminal; everything goes to
  `target/tamboui-dev/dev.log`. Keep `tail -f target/tamboui-dev/dev.log` open in a second
  terminal if you want to watch it.
- Since IntelliJ also compiles into `target/classes`, *Build › Build Project* (Ctrl+F9) works too:
  the agent doesn't care who wrote the class files.
- The app's JVM gets `--add-opens java.base/java.io=ALL-UNNAMED` so that `DevState` can read
  values of classes you have edited.

## Troubleshooting

- **Nothing happens when I save.** Check `target/tamboui-dev/dev.log`. IntelliJ saves files
  automatically when it loses focus; press Ctrl+S to save right away.
- **"No interactive terminal detected"** means you started it from an IDE Run configuration. Use a
  terminal.
- **Annotation processors** aren't run on recompiled files by default (javac 23+ no longer runs them
  implicitly). Add `<compilerArgs><arg>-proc:full</arg></compilerArgs>` if you need them.
- **Resource filtering** (`<filtering>true</filtering>`) isn't applied to resources copied in dev
  mode.
- **Changed `pom.xml` or dependencies?** Stop the session and start it again.
- **Swapping structural changes too:** a JVM with enhanced class redefinition (such as the JetBrains
  Runtime with `-XX:+AllowEnhancedClassRedefinition`) can also swap added fields and methods. Point
  `tamboui.java` at it and add the flag to `jvmArguments`. This hasn't been tested.

## Project layout

| Module | Contents |
|---|---|
| `tamboui-devtools` | `DevState` API, hot-swap agent, supervisor and `DevLauncher` CLI (no runtime dependencies) |
| `tamboui-devtools-maven-plugin` | the `tamboui-dev:run` goal |
| `examples/counter-app` | example app (standalone Maven and Gradle builds) |

Build and test everything with `mvn install`. The tests include end-to-end runs that attach the
agent to real JVMs and edit their sources while they run.

Requirements: JDK 25 (the agent uses the `java.lang.classfile` API), TamboUI 0.7.0+.
