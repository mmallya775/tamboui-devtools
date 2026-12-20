# CLAUDE.md

Guidance for anyone changing this repository, whether a person or an AI coding assistant. For
using DevTools, see [README.md](README.md) and [docs/guide.md](docs/guide.md).

## What this is

Hot reload for TamboUI terminal apps. A **supervisor** (inside the Maven plugin, or the
`DevLauncher` CLI) owns the dev session. It compiles saved sources and runs the app in a child
JVM that inherits the terminal. A **Java agent** in that app JVM hot-swaps changed classes, or
asks for a restart when it can't. The two processes only talk through files in the session
directory (`target/tamboui-dev`).

## Build and test

```bash
mvn install                         # build, run all tests, install to ~/.m2 (under 10 s)
mvn test -pl tamboui-devtools -Dtest=IncrementalCompileTest
python3 tools/run_tty_tests.py      # all real-terminal tests (needs: pip install pyte, mvn install)
python3 tools/tty_smoke_test.py     #   end-to-end check: counter-app, and css-app (resource edits)
python3 tools/tty_state_test.py     #   UI state survives hot swaps and restarts (stateful, toolkit)
python3 tools/bench_reload.py       # save-to-screen latency of hot swap and restart (median of 10)
python3 tools/check_links.py        # relative links and anchors in the Markdown files
```

- JDK 25 is required: the agent uses `java.lang.classfile`.
- `*IT.java` tests start real JVMs with the agent attached. Surefire runs them together with the
  unit tests (see the parent pom).
- Test classes run in parallel, and so do the methods of the IT classes marked
  `@Execution(CONCURRENT)` (`src/test/resources/junit-platform.properties`). Give every test its
  own `@TempDir`; a test that changes JVM-wide state (system properties, `DevState`) must declare
  it with `@ResourceLock`. Wait for conditions with a deadline, never for a fixed time.
- `examples/` is **not** a reactor module. It uses the *installed* plugin, so run `mvn install`
  before trying a change there.
- Anything involving the TTY (key input, screen output, terminal cleanup) can only be checked
  with the terminal tests or by hand in a terminal. Run `tools/run_tty_tests.py` after changes to
  the agent, the overlay, swapping, repainting, state restore or the supervisor's process
  handling. They share `tools/ttylib.py` (a dev session on a temporary copy of an example, read
  through the pyte emulator); `KEEP_WORK=1` keeps the copy and its `dev.log`. They need only
  Python 3 and pyte, and CI runs them on Linux (`.github/workflows/ci.yml`).

## Layout

```
tamboui-devtools/                     runtime jar: agent + supervisor + DevState, no runtime deps
  io/github/mmallya775/tamboui/devtools/
    DevState.java                     public API: state kept across restarts
    internal/SessionLayout.java       file names/keys shared by supervisor and agent (the "protocol")
    internal/DevLog.java              session log (file, plus console only while the app isn't running)
    watch/                            DirectoryWatcher, DirectorySnapshot (CRC diff), IgnoredFiles
    agent/                            runs INSIDE the app JVM
      DevAgent.java                   premain; class changes → swap / restart decision
      HotSwapper.java                 Instrumentation.redefineClasses
      StructuralSwap.java             records loaded class bytes; prepares enhanced swaps (below)
      SwapPlanner.java                class-file diff/rewrite: companion class, lambda pairing
      HotSwapLinker.java              invokedynamic bootstraps for moved methods (public)
      CompanionAccess.java            what code moved to a companion may still access
      TuiRunnerTransformer.java       injects RunnerRegistry.register(this) into TuiRunner.<init>,
                                      and AutoRestore.runStarting(...) at the start of TuiRunner.run
      AutoRestore.java                state across restarts without app code (public: instrumented code)
      Standby.java                    standby JVM side: waits in premain, prepares library classes
      StateCapture.java               object graph → StateSnapshot by reflection; the exclusion list
      StateSnapshot.java              class-independent graph copy + binary form
      StateMerger.java                three-way restore (base / last / current) into live objects
      RunnerRegistry.java             weak refs to live TuiRunners (public: called from instrumented code)
      TamboUiBridge.java              repaint / quit / leave error screen (links against TamboUI)
      StatusOverlay.java              the badge, as a PostRenderProcessor (links against TamboUI)
    launcher/                         the supervisor
      DevSession.java                 session loop: launch, watch, compile, relaunch
      StandbyJvm.java                 keeps the next app JVM started and prepared for a restart
      IncrementalBuild.java           staging, API-change detection, dependents, pending failures,
                                      stale classes, routing classes to their module
      ClassApi.java                   class fingerprint / references (class-file API)
      SourceCompiler.java             javax.tools wrapper
      SessionLock.java                one session per session directory
      JavaRuntime.java                JetBrains Runtime → -XX:+AllowEnhancedClassRedefinition
      DevConfig.java, DevLauncher.java, AgentJarLocator.java
tamboui-devtools-maven-plugin/        RunMojo (goal tamboui-dev:run), CompilerSettings
examples/counter-app/                 standalone Maven + Gradle example (not in the reactor)
examples/stateful-app/                widgets with ListState/TableState/TabsState (not in the reactor)
examples/toolkit-app/                 Toolkit DSL: list, text inputs, focus (not in the reactor)
examples/css-app/                     Toolkit styled by a .tcss stylesheet (not in the reactor)
tools/ttylib.py                       pseudo-terminal session helpers shared by the scripts below
tools/run_tty_tests.py                runs every terminal test
tools/tty_smoke_test.py               pseudo-terminal end-to-end test
tools/tty_state_test.py               pseudo-terminal test: state kept across hot swaps and restarts
tools/bench_reload.py                 reload latency benchmark
tools/check_links.py                  Markdown link checker
.github/workflows/ci.yml              CI: build and tests (Linux, macOS), terminal tests (Linux)
docs/guide.md                         user guide
```

## How a change flows

1. The supervisor's `DirectoryWatcher` notices a saved file and calls
   `DevSession.onSourcesChanged`.
2. `IncrementalBuild` compiles the file, plus any that failed earlier, into `session/staging`.
   - If the public API or a constant value of a compiled class changed, the files that depend on
     it are compiled in the same batch. Dependents are found through constant-pool references,
     plus a name match in the source text, because inlined constants leave no reference behind.
   - Only if the whole batch compiles are the classes *moved* into the classes directory.
3. The supervisor writes `compile.status` (`OK` or `ERROR` + summary) for the badge.
4. The supervisor pokes the agent (`AgentPoke` → `PokeServer`, loopback socket, port in
   `agent.port`). The agent rescans at once and calls `HotSwapper`. Its own file watcher
   (250 ms quiet period) only matters for classes written by others, such as IDE builds.
   - **Swapped:** leave TamboUI's error screen, show the badge, dispatch a `ResizeEvent` to every
     `TuiRunner`. A resize is the one event that always repaints.
   - **Refused, or a resource changed:** write `restart.requested`, call `TuiRunner.quit()`,
     `System.exit` after 1.5 s at the latest. Shutdown hooks restore the terminal, save
     `DevState` and, when the restart marker exists, `app-state.bin` (see below).
5. When the child exits, the supervisor decides:
   - restart marker present → relaunch;
   - exit code 0 → end the session;
   - anything else → wait for the next good change, then relaunch.

   A relaunch normally releases the **standby JVM** (`StandbyJvm`, agent side `Standby`): started
   with the app's command line once the app is up, it waits in `premain` and meanwhile initializes
   the JDK and library classes the running app initialized, in order (from its
   `-Xlog:class+init` file). It never loads a class from a classes directory (it refuses if one
   gets loaded), touches nothing of the agent before its release, only loads classes when the app
   changed system properties, locale or time zone at run time, and halts when its connection to
   the supervisor closes. The first one of a session is a probe whose output goes to a file: a JVM
   that prints at startup would print over the app, so then there is none. `tamboui.standby=false`
   turns it off; Windows, non-HotSpot JVMs and options that clash in two JVMs (debug ports, other
   agents, log files) never get one.

## Automatic state restore

`TuiRunner.run(handler, renderer)` calls `AutoRestore.runStarting` before the first frame. The
handler and renderer are the roots: lambdas keep what they use in `arg$N` fields. The graph is
captured there (the *base*: what the code created) and again by a shutdown hook on a restart (the
*last* state); both go into `app-state.bin`. The next run captures its own fresh graph and
`StateMerger` writes a *last* value only where *current* still equals *base*, so the developer's
edits win over old runtime values. All writes are planned first and applied at the end.

- When something is restored that shouldn't be (a cache, a clock value, a per-frame registry of a
  library), add its class to `StateCapture`'s exclusion list. Apps opt fields out with `transient`.
- The roots and the run index are matched by position; classes and fields by name.
- Keep it fast: capture ~1 ms and restore ~5-25 ms for typical apps (logged in `dev.log`).

## Rules that keep it working

- **Nothing may write to the terminal while the app runs.** The app owns the TTY. The agent logs
  to `dev.log` only, and the supervisor's `DevLog` prints to the console only while no app is
  running. Never add `System.out`/`System.err` output to agent code paths.
- **The agent jar has no dependencies.** It is appended to the app's classpath, so a library
  inside it could clash with the app's own copy. Use only the JDK. `tamboui-tui` is a `provided`
  dependency, and only `TamboUiBridge` and `StatusOverlay` may reference TamboUI types. They are
  loaded lazily, once a `TuiRunner` has registered, so the agent still works in apps that don't
  use TamboUI's runner.
- **TamboUI internals are used by name.** These are reflection on the `TuiRunner` fields
  `inErrorState`, `lastError` and `postRenderProcessors`, the constructor and `run` transforms,
  and the TamboUI class names in `StateCapture`'s exclusion list. Every use
  must fail softly (catch, log, carry on without that feature). After bumping
  `tamboui.version`, run the tests (`TuiRunnerTransformerTest` checks the transform) and the smoke
  test.
- **The session directory is the only channel between the processes.** Add new file names or
  `session.properties` keys to `SessionLayout`; don't hard-code them.
- **The classes directory must never be half-updated.** Compiler output goes through staging and
  is published by atomic moves. Don't write temporary files into watched directories, and add new
  kinds of editor or tool noise to `IgnoredFiles`.
- **Hot swap is limited to method bodies on standard HotSpot.** The one workaround is the enhanced
  hot swap below, which turns a narrow set of changes into body-only ones. Anything outside it
  must go through the restart path. When in doubt, refuse (`SwapPlanner.Refusal`) and restart:
  a restart costs state, a wrong swap costs trust.
- **Keep reloads fast.** Hot swap takes ~0.1 s and a restart ~0.5 s from save to screen. Measure
  before and after anything on that path with `tools/bench_reload.py`, on an otherwise idle
  machine (other builds running at the same time easily double the numbers). Don't leave threads blocked in native I/O at exit: on
  JDK 25 that alone adds ~300 ms to every restart, which is why the agent closes its watch
  service and socket in a shutdown hook.
- `DevState` must stay a no-op outside dev mode (no session property → return
  `initial.get()`), because users keep it in production code.

## Enhanced hot swap

Standard HotSpot refuses any redefinition that changes a class's set of methods or fields, yet the
most common edits to render code do exactly that: javac compiles each lambda to a private
`lambda$method$N` method, and extracting a helper adds one. So the agent keeps the JVM's shape:

- `StructuralSwap` is a `ClassFileTransformer` that records the bytes of every app class as it
  loads (`SwapPlanner.History`), and after each swap what the JVM has and what was compiled.
- `SwapPlanner.analyze` compares the new class file with the JVM's shape. Accepted differences:
  added `private` methods (not in interfaces, not `synchronized`), removed `private` methods,
  added or removed compile-time constants. Anything else throws `Refusal` → restart.
- `SwapPlanner.build` produces
  - the host to redefine: the JVM's members exactly. Removed methods keep their last body (old
    lambda objects may still call them), added constants are left out (javac inlined them; a
    `getstatic` of one is refused);
  - a **companion**: added methods as static methods (receiver first), defined as a hidden class
    that is a nestmate of the host, so it can use the host's private members. `CompanionAccess`
    refuses what a nestmate can't do: `super` calls, inherited `protected` members of other
    packages, writing final fields.
- Calls to moved methods, and lambda factories whose implementation moved, become
  `invokedynamic` with bootstraps in `HotSwapLinker`. Each moved method has one `MutableCallSite`
  per host and key, retargeted by later swaps, so code linked earlier and existing lambda objects
  (through a bridge method) run the newest body. Classes loaded later that call moved methods
  (an inner class first used after the swap) are rewritten by the transformer.
- Lambda methods are paired with the previous version by enclosing method, signature and code
  (line numbers ignored) and renamed to their JVM names, so javac renumbering can't make an old
  lambda object run another lambda's body. Ambiguous ones get fresh names: old objects keep the
  old code.

Tests: `SwapPlannerTest` (class-file level) and `StructuralSwapIT` (real JVMs, every accepted and
some refused changes). On a JetBrains Runtime, refused changes are redefined as compiled instead,
since the supervisor enables `-XX:+AllowEnhancedClassRedefinition` there.

## Adding a configuration option

An option normally passes through every layer, in this order:

1. `DevConfig`: field plus builder method.
2. `DevLauncher`: CLI flag and `usage()` text, plus a case in `DevLauncherTest`.
3. `RunMojo`: `@Parameter` with a `tamboui.*` property, passed into the builder.
4. If the agent needs it: a key in `SessionLayout`, written in `DevSession.prepareSessionDir`, read
   in `AgentConfig`.
5. `docs/guide.md`: the configuration table.

## Conventions

- Java 25 language features are welcome (records, sealed types, pattern matching).
- Formatting: 4-space indentation, 120-column lines, wrapping like the existing code. Keep
  formatting changes in their own commit.
- Every bug fix starts with a test that fails without the fix. Bugs that need a real terminal get
  a step in a terminal test (`tools/tty_smoke_test.py` or `tools/tty_state_test.py`).
- One logical change per commit. The message says *why*, not only what.
- User-facing docs: keep the README short; details go in `docs/guide.md`.
- The groupId is `io.github.mmallya775` (the Maven Central namespace of the GitHub account) and
  packages are `io.github.mmallya775.tamboui.devtools.*`. Keep artifact IDs and the `tamboui-dev`
  goal prefix stable: users have them in their poms.

Contributions are accepted under the project's [MIT license](LICENSE).

## Known limitations (ideas for contributions)

- Annotation processors and resource filtering aren't applied in dev mode.
- Gradle has no plugin, only the argument-file task in the example.
- Windows hasn't been tested. `Process.destroy()` there doesn't let shutdown hooks run, so the
  terminal may not be restored if the supervisor is killed.
- Enhanced hot swap doesn't cover added fields, non-private methods, or new nested/anonymous
  classes (they change the nest attributes, which HotSpot can't redefine). Added fields might be
  done by keeping their values in a side table, rewriting field accesses in the companion.
- Methods moved to a companion are invisible to debuggers (breakpoints don't trigger).
