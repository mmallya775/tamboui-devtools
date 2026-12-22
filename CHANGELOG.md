# Changelog

Notable changes to TamboUI DevTools. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/).

## [Unreleased]

On the `develop` branch as `0.2.0-SNAPSHOT`; see the [guide](docs/guide.md#installation) to try it.

### Added

- **Multi-module compile on save.** With `mvn tamboui-dev:run -pl app -am`, sources of the
  library modules the app runs from are watched and compiled on save too, together with the app
  module; a library change that breaks app code is reported right away. The CLI takes the same
  through `--module`.
- **Annotation processors** (Lombok, MapStruct, ...) run when the session recompiles: the goal
  resolves maven-compiler-plugin's `annotationProcessorPaths` (with transitive dependencies,
  exclusions and versions from `dependencyManagement`) and passes `proc` and
  `annotationProcessors` on. Generated sources go to the build's `generated-sources/annotations`.
  The session loads the processors before the app starts, so JDK warnings they trigger don't land
  on the app's screen. When a compile fails and processors on the classpath weren't run,
  `dev.log` says so.
- **Main class detection.** Without a configured main class, the goal uses the only launchable
  class in the compiled classes (a static or JDK 25 instance `main`). `-Dexec.mainClass` on the
  command line and maven-jar-plugin's manifest `mainClass` are honoured too.
- `mvn tamboui-dev:help -Ddetail` lists the goal's parameters and properties.
- The source encoding is also taken from maven-compiler-plugin's `encoding` or
  `maven.compiler.encoding`.
- The app stops when its supervisor is killed (`kill -9`, an IDE's forced stop), instead of
  running on in the background with the terminal in raw mode.
- Stack traces show the frames of methods added by a hot swap, so TamboUI's error screen points at
  the right line.
- A private helper changed between `static` and instance (an IDE's "make static") is hot-swapped
  instead of restarting.
- **Gradle:** a copy-and-apply script, `examples/counter-app/tamboui-dev.gradle.kts`, replaces
  the task pasted into the build script. Tested with Gradle 9.9.4 (daemon, configuration cache,
  multi-project). It reads release, encoding, compiler arguments and annotation processors from
  `compileJava` and the main class from the application plugin, runs the session on the build's
  Java toolchain, and runs library projects from their classes directories (their sources
  recompiled on save), where before the app didn't start because their jars weren't built. It no
  longer uses `by configurations.creating`, deprecated in Gradle 9.6.
- A stylesheet example (`examples/css-app`), and a short README in every example.

### Changed

- `tamboui.args` and `tamboui.jvmArgs` are split like a shell command line: quotes group words
  (`-Dtamboui.args="--title 'Hello world'"`). An unclosed quote fails the goal.
- Resource directories that the build filters, or copies to a `targetPath`, are no longer watched
  (a warning says so). Copying them raw put unfiltered files such as `${project.version}` into
  `target/classes`.
- In a reactor build, only the last module runs, unless an earlier one holds the configured main
  class. An `exec.mainClass` inherited from a parent made every module try to run it.
- Capturing the app's state for a restart gives up after 250 ms and logs which state wasn't kept,
  so a huge state no longer slows every restart. The saved-state file format is now version
  `TDS2`; older files are ignored.
- Restoring large states is faster (100k objects: ~230 ms → ~130 ms).

### Fixed

- Leftovers of a long session: renaming a source directory, or moving one out of the project, kept
  it watched until the session ended, and saves in a new directory with the old name took up to
  2 s to show. Deleted and renamed packages left empty directories in `target/classes`, and
  deleted annotated classes left the sources and classes generated from them. With the standby JVM
  off, each restart left a small file in the session directory.
- A project reached through a symbolic link (on macOS, anything under `/var` or `/tmp`, which
  link to `/private/...`) got no enhanced hot swap: adding a lambda or a helper restarted the app.
  Classes of library modules could also be copied into the app module, and a body-only edit
  recompiled its dependents. Paths are now compared with their links resolved.
- On macOS, the standby JVM never initialized classes ahead of a restart: the property the macOS
  launcher sets once the app starts (`apple.awt.application.name`) counted as a setting the app
  changed.
- Editing a constructor or a field initializer (`int step = 1;` → `5`) was hot-swapped, so
  objects that already existed, such as a view created once at startup, kept the old values and
  the edit never showed. It now restarts the app; the state comes back and the edited value wins.
  Method bodies are still hot-swapped.
- Adding many constants to a class, or a build without debug information (`-g`), could make an
  unchanged static initializer look changed and restart the app needlessly.
- Hot swap kept the old values when a static initializer changed (an edited `static final`
  list or style, enum constants, a new case in a switch on an enum): it now restarts.
- Reordering anonymous classes could make an existing object run another class's code; it now
  restarts.
- An inner class first used by a lambda added in a hot swap could fail with
  `NoSuchMethodError`.
- Removing a constant declared before other fields restarted the app instead of hot-swapping it.
- A record the app had replaced in a list or map (`tasks.set(i, task.toggled())`) came back with
  its old value after a restart.
- Source roots added during the build (build-helper's `add-source`) weren't watched.
- Classes a source no longer declares (a deleted nested class) stayed in `target/classes`, so code
  using them still compiled in dev mode.
- A directory deleted and recreated (a branch switch) was only noticed by the 2 s fallback scan.
  A directory that couldn't be read during a scan made its files look deleted. Symbolic links in
  source trees are followed.
- Watcher failures were printed onto the app's screen; they go to `dev.log` now.
- A class first loaded right after a hot swap could fail with `NoSuchMethodError`, or crash the app
  when it couldn't be linked; such cases now restart.
- A stray connection to the agent's poke port, or a failed poke, made later reloads fall back to
  slower file watching.
- State restore: deep object graphs (about 10,000 levels) overflowed the stack; collection views
  (`keySet()`, `values()`, `subList()`, unmodifiable wrappers) were broken or detached; hashed and
  sorted collections weren't re-indexed when their elements' fields were restored; sorted
  collections with their own comparator came back in natural order, and anonymous or local classes
  could come back as another class (both are now left as the new code creates them); one run
  skipped by the capture limit shifted the saved state of the others.
- State restore, found by fuzz testing with random object graphs: a `HashSet` or `Set.of` of app
  objects was never restored (its order differs between runs, which looked like a code change);
  collections inside a restored list or map came back with the new run's contents; a reference to
  another element than the code's (`selected = items.get(1)`) merged the wrong objects; synchronized
  and singleton collections came back unmodifiable; a collection that couldn't be fully restored
  could be left half filled. Objects are now matched one to one across runs. The saved-state file
  format is now version `TDS3`.
- State restore, in rarer cases: a changed object that is part of a cycle (a child and its parent)
  could count as unchanged and lose the change; an `AtomicReference` in a cycle came back twice; a
  list holding something that can't be recreated could come back empty; a record the app had
  replaced got `null` for a component that can't be restored, instead of the new run's value; an
  equal copy put in place of an object that moved became the same object.
- A toolkit app restarted shortly after it started showed an error screen (a
  `NullPointerException` on `runner()`): the restore wrote the last run's runner, cleared when that
  run ended, over the new run's.
- A damaged `DevState` file could make startup allocate gigabytes and fail with
  `OutOfMemoryError`; it now starts from the initial values.
- `DevState` save failures printed over the app and dropped every other value; each value is now
  saved on its own and failures go to `dev.log`.
- The app no longer holds the previous run's saved state in memory after restoring it (about three
  times the size of the app's own state), and an app that calls `TuiRunner.run` many times no longer
  keeps every closed screen alive: the state of the first 16 calls is kept across restarts.
- An error thrown by an app collection while its state was captured shifted the saved state of later
  `TuiRunner.run` calls to the wrong call.
- Primitive arrays in the app's state are no longer boxed for the restore: a 1 MB `byte[]` took 21 MB
  of the app's heap while it ran, now 1 MB. States with more than 4 million values in primitive
  arrays are not kept.
- An `IllegalStateException` of an app collection no longer drops the whole state as "too large".
- A save of the app's state that fails, for example on a full disk, leaves no partial file behind.
- Restarting faster than a standby JVM starts piled up standby JVMs, and could make the session take
  one for another. A standby still starting when a resource changed was used although it might have
  read the old one.
- Every session, and every resource edit, left an unpacked native library of JLine in the system's
  temporary directory (14 KB each, from unused standby JVMs).
- After the app was killed (`kill -9`, out of memory), the terminal stayed in raw mode and Ctrl+C
  could not end the session. Stopping Maven could leave the alternate screen on.
- The app no longer lives on when Maven is killed while the app is booting or hangs in a shutdown
  hook, and stopping Maven during a restart no longer starts the app once more.
- An app that hangs in a shutdown hook no longer blocks a restart: it is ended after 3 seconds and
  started again.
- A fix saved while the error screen was being drawn could end the app with a
  `NullPointerException`.
- An exception the app creates once and throws from every frame got a longer stack trace with each
  frame after a hot swap; the agent now stops at 1,024 frames, the JVM's own default.
- An app that loads plugins or scripts from ever new places no longer leaves an entry for each in
  the agent, and a standby JVM that died no longer leaves its log in the session directory.
- Hot swaps of a class that got a lambda or private helper since the app started leave less memory
  behind: replaced versions of the added methods are unloaded.
- When the JVM runs out of metaspace, or of room in a class's constant pool, after very many hot
  swaps, the app restarts instead of silently keeping the old code.
- A class file that an IDE or build was still writing could restart the app onto the half-written
  class, where it stayed on an error screen. The agent now waits for the rest.

### Security

- The saved app state and the `DevState` file are read with deserialization filters: only JDK
  value classes (and, for `DevState`, its own map of bytes) can be created while reading them.

## [0.1.0] - 2026-12-20

First release, on Maven Central as `io.github.mmallya775:tamboui-devtools-maven-plugin` and
`io.github.mmallya775:tamboui-devtools`.

- `mvn tamboui-dev:run`: compiles saved files with maven-compiler-plugin's settings (and the files
  depending on changed APIs or constants), publishes them only when the whole batch compiles, and
  runs the app in a child JVM that inherits the terminal.
- Hot swap of method bodies, plus added or removed lambdas, private methods and compile-time
  constants (enhanced hot swap through a companion class). Full structural hot swap on the
  JetBrains Runtime.
- Automatic restart for everything else, with the app's objects restored before the first frame
  (three-way merge, so edits in the code win), and `DevState` for values kept explicitly.
- Status badge for reloads and compile errors; the app keeps running on a compile error and
  leaves TamboUI's error screen once the fix is swapped in.
- Multi-module projects (`-pl app -am`: the app module's sources are compiled on save), one session
  per project, `DevLauncher` CLI and a Gradle argument-file task for other build tools.

[Unreleased]: https://github.com/mmallya775/tamboui-devtools/compare/v0.1.0...develop
[0.1.0]: https://github.com/mmallya775/tamboui-devtools/releases/tag/v0.1.0
