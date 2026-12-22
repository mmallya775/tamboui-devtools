# TamboUI DevTools user guide

The [README](../README.md) covers the basics. This guide has the details.

It describes the `develop` branch. Features marked *(unreleased)* aren't in the released 0.1.0
yet; the [changelog](../CHANGELOG.md) lists them.

- [Installation](#installation)
- [Daily workflow](#daily-workflow)
- [One-click start from IntelliJ](#one-click-start-from-intellij)
- [Why a Maven goal and not just a dependency?](#why-a-maven-goal-and-not-just-a-dependency)
- [What is hot-swapped and what restarts](#what-is-hot-swapped-and-what-restarts)
- [What state survives a hot swap](#what-state-survives-a-hot-swap)
- [State across restarts](#state-across-restarts)
- [Keeping state explicitly: `DevState`](#keeping-state-explicitly-devstate)
- [Configuration](#configuration)
- [Main class](#main-class)
- [Compiler settings](#compiler-settings)
- [Multi-module projects](#multi-module-projects)
- [Gradle](#gradle)
- [Other build tools: the CLI](#other-build-tools-the-cli)
- [Troubleshooting](#troubleshooting)
- [How it works](#how-it-works)

## Installation

DevTools is on [Maven Central](https://central.sonatype.com/namespace/io.github.mmallya775):
adding the plugin to your pom (see the README) is all it takes.

To try unreleased changes, build the `develop` branch and use version `0.2.0-SNAPSHOT`:

```bash
git clone https://github.com/mmallya775/tamboui-devtools.git
cd tamboui-devtools
git switch develop
mvn install            # add -DskipTests for a faster build
```

### Supported versions

| | Supported | Tested |
|---|---|---|
| JDK | 25 or newer (the agent uses `java.lang.classfile`) | 25, 27, JetBrains Runtime 25 |
| TamboUI | 0.2.0 or newer | 0.2.0 to 0.7.0, and 0.8.0-SNAPSHOT |

DevTools is built against TamboUI 0.7.0 and runs with your project's own TamboUI version. If a
TamboUI release changes something DevTools relies on, only that feature stops (the badge, the
repaint after a hot swap, leaving the error screen) and `dev.log` says so; the app keeps running.

On JDK 26 and newer, the supervisor starts the app with
`--enable-final-field-mutation=ALL-UNNAMED`, because the automatic state restore writes `final`
fields and the JVM would otherwise print a warning onto your app's screen. If you set
`--illegal-final-field-mutation` or `--enable-final-field-mutation` yourself (`jvmArgs`), your
setting is used; where final fields may not be written, their values are not restored and
`dev.log` says so once.

`DevState` additionally needs the runtime artifact. It has no dependencies of its own, and
`optional` keeps it out of projects that depend on yours:

```xml
<dependency>
    <groupId>io.github.mmallya775</groupId>
    <artifactId>tamboui-devtools</artifactId>
    <version>0.1.0</version>
    <optional>true</optional>
</dependency>
```

Use the same version for the plugin and the runtime artifact.

## Daily workflow

1. Open a terminal. In IntelliJ, use the *Terminal* tool window. An IntelliJ *Run* configuration
   doesn't give the app a TTY, and the plugin warns about that.
2. Run `mvn tamboui-dev:run`. It compiles the project first; `mvn compile` beforehand isn't needed.
3. Edit and save. DevTools compiles saved files itself, so any editor works. IntelliJ saves
   automatically when it loses focus; press Ctrl+S to save right away. IntelliJ's own
   *Build Project* (Ctrl+F9) works too, since it writes to the same `target/classes`.
4. Quit the app the normal way (for example `q`) to end the session. If the app crashes, the
   session waits for your next change and then starts it again; press Ctrl+C to stop it instead.

Stopping Maven (or the CLI supervisor) with `kill` stops the app too and restores the terminal. If
it dies without cleaning up (`kill -9`, an IDE's forced stop), the app notices that its parent
process is gone and exits as well *(unreleased; with 0.1.0 the app keeps running in the background
with the terminal in raw mode)*.

While the app runs, all DevTools messages go to `target/tamboui-dev/dev.log`, because the
terminal belongs to your app. To watch them, run `tail -f target/tamboui-dev/dev.log` in a
second terminal.

## One-click start from IntelliJ

IntelliJ's Java *Application* and *Maven* run configurations show output in a console that isn't a
terminal, so TamboUI can't draw there. A *Shell Script* run configuration can run in IntelliJ's
terminal instead:

1. *Run › Edit Configurations… › + › Shell Script*
2. *Execute*: **Script text**, with the text `mvn tamboui-dev:run`
3. *Working directory*: your project
4. Tick **Execute in the terminal**

The Run button (or Shift+F10) now opens the dev session in a terminal tab.

## Why a Maven goal and not just a dependency?

Spring Boot DevTools only needs a dependency because Spring owns your `main` method
(`SpringApplication.run`), and it can restart the app inside the same JVM. A TamboUI app has
neither of those:

- **It needs a real terminal.** IDE run consoles aren't terminals, so the app has to be started
  from a terminal either way. `mvn tamboui-dev:run` replaces the `mvn compile exec:java` you would
  type there anyway.
- **Restarts need a process that outlives the app.** Structural changes can only be applied by
  starting a new JVM. Something outside the app has to do that and hand it the terminal again:
  that is the supervisor the goal runs.
- **Hot swap needs an agent from the start.** Attaching one to a running JVM later prints warnings
  on current JDKs and will be disabled by default in future ones.

A dependency-only mode could only hot-swap method bodies, with no restarts or compile-error
badge, so the goal is the supported way.

## What is hot-swapped and what restarts

| You change | What happens | State |
|---|---|---|
| Body of a method or lambda: render code, layout, strings, colours, constraints, event handling | hot swap, then repaint | kept, untouched |
| Added or removed lambdas and method references, added or removed `private` methods, added compile-time constants (`static final` with a literal value) | hot swap, then repaint | kept, untouched |
| A class that isn't loaded yet, or a brand-new class | loaded fresh when first used | kept |
| A `static final` constant, or a method signature other files use | those files are recompiled too, then hot swap or restart | kept, or restored |
| A constructor, a field initializer (`int step = 1;`), an initializer block, or a method or lambda they call | restart *(unreleased; 0.1.0 swapped it)*, on the JetBrains Runtime too | [restored](#state-across-restarts), with the edited value |
| Added or removed fields, non-private methods, constructors, nested or anonymous classes, records, enums, supertypes | restart (hot swap on the JetBrains Runtime, see below) | [restored](#state-across-restarts) |
| Resources (`src/main/resources`, e.g. `.tcss`) | copied, then restart | restored |
| A compile error | nothing; the badge shows it until that file compiles; the app keeps running | kept |
| The app crashes or exits with an error | waits for your next good change, then starts the app again | lost, except `DevState` |
| `pom.xml` or dependencies | not picked up: stop the session and start it again | |

Hot swap uses the JVM's standard class redefinition, which only replaces method bodies. To make
added lambdas and helpers swappable anyway, the agent keeps the class's original set of methods
and moves new private methods into a companion class it links to (details in
[CLAUDE.md](../CLAUDE.md#enhanced-hot-swap)). What that means for you:

- Spring Boot DevTools restarts on every change. DevTools hot-swaps only what can change for
  objects that already exist, method bodies, and restarts, keeping the state, for everything
  that changes how objects are built:
  - A constructor or field initializer (or an initializer block, or a method or lambda they
    call) restarts the app *(unreleased; 0.1.0 swapped it, and objects created earlier, such as a
    view built once at startup, kept the old values, so the edit never showed)*. After the
    restart the edited value wins and the rest of the state comes back: edit `int step = 1;` to
    `int step = 5;` and the counter keeps its count, then counts in fives. A lambda only stored
    in a field (`Runnable onSave = () -> ...;`) is swapped, since it runs later; one the
    constructor hands to another object (`button.onClick(() -> ...)`) or runs restarts. Moving
    code to other lines doesn't count as a change.
  - A change to what a class computes when it is first used (`static final` fields that aren't
    plain constants, such as a `Style`, a list or an enum's constants) restarts the app
    *(unreleased; 0.1.0 swapped it and kept the old values)*.

  Both restart on the JetBrains Runtime too.
- Reordering anonymous classes, or moving one to another method, restarts the app *(unreleased;
  0.1.0 could make an existing object run the other class's code)*.
- New code runs the next time a method is *called*. A loop already running inside an old method
  keeps running the old code.
- If render code throws, TamboUI shows its error screen. Saving the fix swaps it in and takes the
  app straight back to normal.
- A new private method still restarts the app if it calls `super.something()`, or uses a
  `protected` member inherited from a class in another package, or is in an interface.
- A lambda object created before a swap (say, a handler passed to `tui.run` once) runs its edited
  body after the swap, even when javac renumbers the lambdas. If you change a method's lambdas so
  much that the agent can't tell which new lambda is the old one, such an object keeps its old
  body until the next restart; lambdas created after the swap are always new.
- Debugger breakpoints in a method added by a hot swap don't trigger. In stack traces its frames
  show the class and line it was written in *(unreleased; 0.1.0 leaves those frames out, so a
  trace points at the caller)*.
- A private method changed between `static` and instance is swapped too *(unreleased)*; other
  modifier changes restart.

### Full structural hot swap with the JetBrains Runtime

The JetBrains Runtime (JBR), which IntelliJ IDEA bundles, can also redefine classes with added or
removed fields, methods and supertypes. Point `tamboui.java` at its `java` and DevTools adds
`-XX:+AllowEnhancedClassRedefinition` for you:

```bash
mvn tamboui-dev:run -Dtamboui.java=/path/to/jbr/bin/java
```

It is the `jbr` folder of the IntelliJ installation, for example
`/snap/intellij-idea-ultimate/current/jbr` or, on macOS,
`/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home`. It must be a JDK 25 based JBR. Added
fields start as `0`/`null`/`false` in existing objects, because their initializers don't run.

Temporary files that editors create (Vim swap files, Emacs lock files, IntelliJ safe-write files,
backups, `.DS_Store`) are ignored.

## What state survives a hot swap

A hot swap replaces code, not objects: every object your app holds stays as it is. Checked in a
real terminal by `tools/tty_state_test.py` on [`examples/stateful-app`](../examples/stateful-app)
and [`examples/toolkit-app`](../examples/toolkit-app), after editing labels, colours, border types,
layout constraints and (Toolkit) wrapping elements in a panel:

| State | Survives a hot swap? |
|---|---|
| `ListState`, `TableState`, `TabsState`: selection and scroll offset | yes, the same rows stay on screen |
| Your own fields: a scroll offset, a counter, a model | yes |
| Toolkit `TextInputState`: typed text and cursor | yes |
| Toolkit focus | yes, if the focusable elements have an explicit `id(...)` |
| Toolkit `ListElement` selection and scroll | yes, if your app keeps the same `ListElement` instance |
| The error screen after render code threw | left at once when the fix is swapped in |
| Anything, after a restart | restored automatically, see [State across restarts](#state-across-restarts) |

The repaint after a swap reaches the render code only: your event handler never sees it, so it
can't reset anything. A scroll offset can still move legitimately when an edit changes the
viewport, for example a list made shorter so that the selected row would fall outside it.

What to watch for:

- **Configure in render code, not in constructors.** An edit to a field initializer or a
  constructor restarts the app, because objects that already exist were built by the old code.
  Build widgets and set titles, colours and layout in the method that renders a frame, and such
  edits stay hot swaps.
- **Toolkit keeps almost nothing for you.** `ToolkitRunner` rebuilds the element tree on every
  frame and only remembers the id of the focused element. Text inputs keep their text in a
  `TextInputState` you pass in. A `ListElement` (TamboUI 0.7) keeps its selection and scroll offset
  inside itself, so a list created anew in `render()` starts at the top on every frame. Keep the
  list in a field, give it an id there, and call its setters (`items`, `title`, colours) in
  `render()`: they can be called again on every frame. Without an explicit id, a focusable element
  gets a new generated id each time it is created, and the focus jumps back to the first element.
  See [`ToolkitDemo`](../examples/toolkit-app/src/main/java/com/example/toolkit/ToolkitDemo.java).
- **Structural edits restart.** Adding a field starts the app again. Selections, offsets, typed
  text and focus then come back through the [automatic restore](#state-across-restarts), for the
  objects it can reach (with it turned off, they start over).

## State across restarts

When the agent restarts the app, it saves the app's objects on the way out and copies them into
the new run's objects before the first frame. No code is needed, and the app's classes don't have
to be `Serializable`.

**What is restored.** Everything reachable from the event handler and renderer passed to
`TuiRunner.run`: the objects their lambdas or method references use (your state, controller or
`ToolkitApp`), with their fields, collections, arrays and records. For Toolkit apps this includes
the elements the app keeps in fields (a `ListElement`'s selection and scroll offset, a
`TextInputState`'s text and cursor) and which element has focus.

**Your edits win.** Each value is compared three ways: how the previous run started, how it ended,
and how the edited code starts now. A value is restored only where the edited code still produces
what the old code did. So a count you raised from 0 to 5 comes back, while a title or an initial
list you just changed in the code shows your change. Values the code computes at start (from a file,
the clock) differ each run and are not overwritten.

- Fields added since keep their initial value; removed fields are ignored; a field whose type
  changed keeps its new value.
- Objects are updated in place, so references between them stay valid.
- Objects the new run doesn't create yet are created without running constructors, like
  deserialization does.
- Hashed and sorted collections (`HashMap`, `HashSet`, `TreeMap`, `PriorityQueue`, ...) are
  re-indexed when the fields their elements are hashed or sorted by were restored *(unreleased)*.

**What is not restored.**

- Static fields, and objects only reachable from them.
- `transient` fields: mark a field `transient` to opt it out (caches, timestamps from
  `System.nanoTime()`, anything tied to the old JVM).
- Threads, executors, streams, files and sockets, locks, the terminal and the runner, lambdas
  stored as data (they keep the value the new code gives them), TamboUI's CSS engine and
  per-frame registries, running effects.
- Apps not using `TuiRunner.run` (such as `InlineTuiRunner`).
- State after a crash: it is only saved when the agent restarts the app.
- Objects that can't be recreated faithfully are left as the new code creates them *(unreleased)*:
  views of collections (`keySet()`, `values()`, `subList()`, `Collections.unmodifiable…` wrappers
  of another collection) show their restored collection instead of being refilled (a `subList()`
  stops working when its list comes back with another size, as Java's rules for it say); a `TreeMap`,
  `TreeSet` or `PriorityQueue` with its own comparator, and instances of anonymous or local
  classes (javac numbers them, so after an edit the name may stand for another class), are only
  updated if the new run already has them.
- A state that takes longer than 250 ms to capture *(unreleased)*, has more than 250,000 objects, or
  holds more than 4 million values in primitive arrays *(unreleased)*. Capturing happens before the
  first frame and again on the way out, so a huge state (millions of list elements, a big array)
  would slow every restart. It is then not kept at all, and `dev.log` says "app state not kept
  across restarts: …" with the reason. Mark fields holding large data `transient` to leave them out.
- The state of `TuiRunner.run` calls after the 16th *(unreleased)*, in an app that calls it again
  and again (a menu loop, dialogs with their own runner).

If the app adds something to a kept collection on every run after the loop has started (a "started"
line in a history, a listener object registered on the first frame), each restart adds one more, as
the restored collection already holds the earlier ones. Add it before calling `run`, or make the
field `transient`.

Values kept with `DevState` are restored by `DevState` first; the automatic restore then treats
them as what the code produced. A restore that fails is skipped and logged to `dev.log` (look for
"state"). To turn it off: `-Dtamboui.restoreState=false`.

The state is saved in `target/tamboui-dev/app-state.bin`, read once by the next run and then
deleted. Its first bytes are a format version (`TDS3` *(unreleased)*; 0.1.0 writes
`TDS1`), and a file of another version is ignored, so after updating DevTools the first
restart simply starts fresh. Values such as `LocalDate` or `BigDecimal` are stored with Java
serialization, and reading them back can only create JDK value classes *(unreleased)*: a
modified file can't make the app create its own or library classes.

## Keeping state explicitly: `DevState`

`DevState` predates the automatic restore and is still useful when you want a value kept
whatever the code does at start, or kept after a crash.

```java
class AppState implements Serializable {
    int selected;
    List<String> items = new ArrayList<>();
}

AppState state = DevState.retain("app", AppState::new);   // mutate it freely
```

- In dev mode, every retained object is saved when the app stops and handed back by `retain` on
  the next start.
- Outside dev mode (`java -jar`, tests), `retain` returns `AppState::new`'s result and nothing is
  written.
- You can keep editing the state class. Values are matched to the current class field by field:
  fields added since the save start at `0` / `false` / `null`, because constructors and field
  initializers don't run when a value is restored. Removed fields are ignored. If a value can't be
  read at all (for example a field changed type), `retain` returns the initial value.
- For immutable state (records) that you replace rather than mutate, call
  `DevState.put("app", newState)` after each change.
- Saved state is deleted when the dev session ends.
- A value that can't be saved (not serializable, or its `writeObject` throws) is logged to
  `dev.log` with its key; the other values are still saved *(unreleased; 0.1.0 prints such errors
  over the app, and an exception from a `writeObject` loses the other values too)*. The next run
  starts that value from its initial value.
- Reading the saved file can't create other classes than the map of saved bytes
  *(unreleased)*; the values themselves are read with your app's classes.

## Configuration

Everything is optional (the main class too, see [below](#main-class)). Each setting can go in
the plugin's `<configuration>`; those with a property can also be passed with `-D` on the command
line. `mvn tamboui-dev:help -Ddetail` lists them all *(unreleased: 0.1.0 has no help goal)*.

| Parameter | Property | Default | Description |
|---|---|---|---|
| `mainClass` | `tamboui.mainClass` | see [Main class](#main-class) | Main class of the app |
| `arguments` | `tamboui.args` (one string) | | Program arguments |
| `jvmArguments` | `tamboui.jvmArgs` (one string) | | JVM options for the app |
| `environmentVariables` | | | Extra environment variables |
| `workingDirectory` | `tamboui.workingDirectory` | `${project.basedir}` | Working directory of the app |
| `hotswap` | `tamboui.hotswap` | `true` | `false` = always restart |
| `restartOnResourceChange` | `tamboui.restartOnResourceChange` | `true` | Restart when resources change |
| `overlay` | `tamboui.overlay` | `true` | Draw the status badge |
| `restoreState` | `tamboui.restoreState` | `true` | [Restore the app's state](#state-across-restarts) after a restart |
| `fastStartup` | `tamboui.fastStartup` | `true` | Add `-XX:TieredStopAtLevel=1 -Xshare:auto` for faster restarts |
| `standby` | `tamboui.standby` | `true` | Keep the next app JVM started, with its library classes ready, so a restart takes about half as long. Costs one idle JVM (about 90 MB for a small app); never on Windows, on non-HotSpot JVMs, or with JVM options two JVMs can't share (debug ports, other agents, log files) |
| `release` | `tamboui.release` | from maven-compiler-plugin | `--release` used when recompiling |
| `compilerArgs` | | | Extra `javac` options, added to those of maven-compiler-plugin |
| `encoding` | | from maven-compiler-plugin, else `project.build.sourceEncoding`, else UTF-8 | Source encoding used when recompiling |
| `javaExecutable` | `tamboui.java` | Maven's JDK | `java` used to run the app |
| `sessionDirectory` | `tamboui.sessionDirectory` | `target/tamboui-dev` | Log, saved state, control files |
| `skip` | `tamboui.skip` | `false` | Skip the goal |

Example: `mvn tamboui-dev:run -Dtamboui.args="--theme dark" -Dtamboui.hotswap=false`

`tamboui.args` and `tamboui.jvmArgs` are added after `arguments` and `jvmArguments`. They are split
at spaces, and quotes group words like in a shell *(unreleased; 0.1.0 splits at every space)*:
`-Dtamboui.args="--title 'Hello world'"` passes two arguments. Inside double quotes `\"` is a
literal quote; other backslashes stay as they are, so Windows paths work unquoted. An unclosed
quote stops the goal with a message.

Only one dev session can run per project at a time; a second one stops with a message.

## Main class

The first of these that is set wins:

1. the plugin's `mainClass` (or `-Dtamboui.mainClass=…`);
2. `-Dexec.mainClass=…` on the command line *(unreleased)*;
3. the `exec.mainClass` property in the pom;
4. exec-maven-plugin's `mainClass`;
5. the `mainClass` of maven-jar-plugin's manifest configuration *(unreleased)*.

With none of them set *(unreleased; 0.1.0 stops with an error)*, the goal looks at the compiled
classes: if exactly one can be started by `java` (a non-private `static void main(String[])` or
`main()`, or an instance `main` in a class with a no-argument constructor), it is used and logged.
If there are none or several, the goal stops and lists them.

In a reactor build, only the last module (the app, with `-pl app -am`) runs. An earlier module is
skipped unless it contains the configured class itself *(unreleased)*.

## Compiler settings

Saved files are recompiled with the same settings as your normal build. These are taken from
`maven-compiler-plugin`: `release`, `source`/`target`, `parameters`, `enablePreview`,
`compilerArgs`, `compilerArgument` and `encoding`, read from its `default-compile` execution, its
plugin configuration or the `maven.compiler.*` properties. With `enablePreview`, the app's JVM
also gets `--enable-preview` automatically.

### Annotation processors

*(Unreleased. With 0.1.0, put the processors on the classpath and add
`<compilerArgs><arg>-proc:full</arg></compilerArgs>` to the DevTools plugin; generated sources then
end up in `target/classes`, which turns saves into restarts.)*

Processors such as Lombok or MapStruct run in dev mode like in your build. The goal reads
maven-compiler-plugin's `annotationProcessorPaths` (resolved with their dependencies, exclusions,
and versions from `dependencyManagement`), `annotationProcessors`, `proc` and
`generatedSourcesDirectory`. Generated sources go to `target/generated-sources/annotations`
unless that is configured otherwise, never into `target/classes`.

- javac 23+ only runs processors it is told about. If yours are plain dependencies, not in
  `annotationProcessorPaths`, set `<proc>full</proc>` in maven-compiler-plugin (your normal build
  needs it as well). When a compile fails and the classpath has processors that weren't run,
  `dev.log` says so once.
- Processors run in the supervisor's JVM. So that the warnings some of them make the JDK print
  (Lombok's `sun.misc.Unsafe` notice) appear before the app takes the terminal, the session loads
  them with a warm-up compile before it starts the app; this waits for at most 5 s, and only when
  processors are configured.

### Resources

Changed resources are copied into `target/classes` as they are, and the app restarts. Resource
directories with `<filtering>true</filtering>`, or with a `targetPath`, aren't watched: the goal
logs a warning naming them, and changes there need a new session *(unreleased; 0.1.0 copies them
unfiltered, which replaces the filtered file)*.

## Multi-module projects

Run the goal for your app module:

```bash
mvn tamboui-dev:run -pl app -am
```

Modules with `pom` packaging and your library modules are skipped: only the app module runs (see
[Main class](#main-class)).

- Sources of the app module, and *(unreleased)* of every module whose `target/classes` the app
  runs from (the ones `-am` builds), are watched and recompiled when you save. A change to a
  library that breaks app code is reported right away. With 0.1.0, library classes are only
  swapped when an IDE rebuilds them (IntelliJ's *Build Project*, Ctrl+F9).
- Without `-am`, other modules come from jars in `~/.m2` and aren't watched.
- The changed files of all modules are compiled together, with the app module's compiler
  settings, and each class goes to the `target/classes` of its own module.

## Gradle

Gradle runs tasks inside its daemon, which has no TTY, so a TUI can't run inside a Gradle task.
Instead, a small task writes a Java argument file, and you start the session with `java`:

*(unreleased)* Copy [`tamboui-dev.gradle.kts`](../examples/counter-app/tamboui-dev.gradle.kts)
next to your app's `build.gradle.kts` and apply it at the end of that file:

```kotlin
plugins {
    application
}
application {
    mainClass = "com.example.App"   // or: extra["tambouiDevMainClass"] = "com.example.App"
}
repositories {
    mavenCentral()
}
// ... your java toolchain and dependencies

extra["tambouiDevVersion"] = "0.1.0"   // the default; DevTools comes from Maven Central
apply(from = "tamboui-dev.gradle.kts")
```

Then, in a terminal:

```bash
./gradlew tambouiDev   # compiles, writes build/tamboui-dev.args and prints the command:
                       #   Start the dev session with:  /path/to/jdk-25/bin/java @/…/build/tamboui-dev.args
/path/to/jdk-25/bin/java @build/tamboui-dev.args
```

The session runs on your build's Java toolchain (JDK 25 or newer). The task takes the classpath,
sources and javac settings (`release`, `encoding`, `compilerArgs`, annotation processors) from the
`main` source set and `compileJava`, and works with the configuration cache and the daemon. Optional
`extra` properties: `tambouiDevJvmArgs` and `tambouiDevAppArgs` (lists of strings) for the app's
JVM options and arguments. For `DevState`, also add DevTools to `implementation`.

In a multi-project build, apply it in the app's project. Library projects the app depends on run
from their classes directories, and from 0.2.0 their sources are recompiled on save too. Run
`./gradlew :app:tambouiDev` again after changing the build or dependencies.

Checked with Gradle 9.9.4, with and without the daemon and the configuration cache, and with a
library project (`tools/tty_gradle_test.py`). The script works with DevTools 0.1.0 too; the task in
the 0.1.0 release's example build script hard-codes `--release 25` and breaks with library projects.

## Other build tools: the CLI

The supervisor is a plain Java program inside the `tamboui-devtools` jar:

```bash
java -cp tamboui-devtools-0.1.0.jar io.github.mmallya775.tamboui.devtools.launcher.DevLauncher \
    --main com.example.App \
    --classes target/classes \
    --classpath "target/classes:<dependency jars>" \
    --sources src/main/java --resources src/main/resources \
    -- app arguments
```

Run it without arguments to list every option. For a library module whose sources should be
compiled on save too, add `--module classes=lib/target/classes,sources=lib/src/main/java` (and put
its classes directory on `--classpath`) *(unreleased)*.

## Troubleshooting

| Symptom | What to do |
|---|---|
| "No plugin found for prefix 'tamboui-dev'" | The plugin isn't in the `pom.xml` of the directory you ran Maven in. Add it there, or run from the app module (`-pl app -am`). |
| "Plugin io.github.mmallya775:tamboui-devtools-maven-plugin… could not be resolved" | Check the version: released versions come from Maven Central (is Maven offline, `-o`?); a `-SNAPSHOT` version needs `mvn install` in the DevTools repository first (see [Installation](#installation)). |
| Nothing happens when I save | Check `target/tamboui-dev/dev.log`. Make sure the file was actually saved (Ctrl+S). Files in filtered resource directories aren't watched (the goal warns about them at start). |
| Every save fails with "cannot find symbol" for getters, builders or mappers | Annotation processors aren't running; see [Annotation processors](#annotation-processors). |
| State isn't restored after a restart | Search `dev.log` for "state". "app state not kept across restarts" means it was too large to capture in time: mark big fields `transient`. |
| "No main class configured, and several found" | Set `<mainClass>` in the plugin, or pass `-Dtamboui.mainClass=…`. |
| "No interactive terminal detected", or a blank screen | Start it from a terminal, not an IDE Run configuration. |
| "Another TamboUI dev session is already running" | Quit the other session, which may be in another terminal tab. |
| A change shows up only after a restart | Expected for structural changes; see the table above. Code already running in a loop picks up the change only when the method is called again. |
| F-keys or other keys don't reach the app | Your terminal or tmux may be taking them. |
| Changed `pom.xml` or dependencies | Stop the session and start it again. |
| Reloads feel slow | Typical times are ~0.1 s from save to screen for a hot swap and ~0.5 s for a restart. Check `dev.log`: "compiled … in N ms" shows the compile time. |
| Want structural changes swapped too | Run the app on the JetBrains Runtime, see [full structural hot swap](#full-structural-hot-swap-with-the-jetbrains-runtime). |
| A restart takes 3 seconds or more | `dev.log` says "the app hangs in shutdown, ending it": a shutdown hook of your app (or of a library) doesn't finish. DevTools ends the app after 3 seconds and starts it again *(unreleased; 0.1.0 waits forever)*. |
| A restart you didn't expect | `dev.log` says why on the `restarting:` line, for example "added field count". |

## How it works

```
 terminal ─┬─ supervisor (the Maven JVM, or DevLauncher)
           │    • watches the source and resource folders
           │    • compiles saved .java files in-process (plus the files depending on changed
           │      APIs or constants) and publishes them to target/classes only if all compile
           │    • copies changed resources into target/classes
           │    • writes target/tamboui-dev/compile.status and dev.log
           │    • pokes the agent over a loopback socket right after publishing
           │    • starts the app, and starts it again when asked to
           │
           └─ app JVM (inherits the TTY)   java -javaagent:tamboui-devtools.jar …
                • the agent scans the classes folders when poked, and also watches them
                  (for IDE builds)
                • changed classes → Instrumentation.redefineClasses → repaint
                  (added lambdas/private methods moved to a companion class first)
                • refused (structural change) or resource changed →
                    restart marker, TuiRunner.quit(), save the app's objects, exit →
                    supervisor relaunches; the new run gets them back before its first frame
                • exits if the supervisor process goes away
```

The app gets the real terminal because its process inherits the supervisor's stdin, stdout and
stderr; that's also why the session has to be started from a terminal. For the internals, see
[CLAUDE.md](../CLAUDE.md).
