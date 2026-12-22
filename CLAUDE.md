# CLAUDE.md

Guidance for anyone changing this repository, whether a person or an AI coding assistant. For
using DevTools, see [README.md](README.md) and [docs/guide.md](docs/guide.md); for what changed,
[CHANGELOG.md](CHANGELOG.md); for publishing, [RELEASING.md](RELEASING.md).

## What this is

Hot reload for TamboUI terminal apps. A **supervisor** (inside the Maven plugin, or the
`DevLauncher` CLI) owns the dev session. It compiles saved sources and runs the app in a child
JVM that inherits the terminal. A **Java agent** in that app JVM hot-swaps changed classes, or
asks for a restart when it can't. The two processes only talk through files in the session
directory (`target/tamboui-dev`).

## Build and test

```bash
mvn install                         # build, all tests and the plugin's invoker ITs, install to ~/.m2 (~20 s)
mvn install -Dinvoker.skip          #   the same without the invoker ITs
mvn test -pl tamboui-devtools -Dtest=IncrementalCompileTest
mvn test -pl tamboui-devtools -Dtest=SwapFuzzIT -Dswapfuzz.cases=2000   # long hot-swap fuzz run
mvn verify -pl tamboui-devtools-maven-plugin -Dinvoker.test=multi-module   # one invoker IT
python3 tools/run_tty_tests.py      # all real-terminal tests (needs: pip install pyte, mvn install)
python3 tools/run_tty_tests.py smoke  #   or only some: smoke, state, gradle
python3 tools/tty_smoke_test.py     #   end-to-end check: counter-app, and css-app (resource edits)
python3 tools/tty_state_test.py     #   UI state survives hot swaps and restarts (stateful, toolkit)
GRADLE=/path/to/bin/gradle python3 tools/tty_gradle_test.py  # the Gradle flow (skipped without Gradle)
python3 tools/bench_reload.py       # save-to-screen latency of hot swap and restart (median of 10)
python3 tools/check_links.py        # relative links and anchors in the Markdown files
python3 tools/compat_matrix.py      # unit tests against other TamboUI releases (--tty: terminal tests too)
python3 tools/chaos.py              # seeded random dev session, ~40 s (--seed N --steps N --mode, --memory N)
```

- JDK 25 is required: the agent uses `java.lang.classfile`.
- `*IT.java` tests start real JVMs with the agent attached (`SupervisorProcessIT` the CLI
  supervisor as a real process). Surefire runs them together with the unit tests (see the parent
  pom).
- The plugin's invoker ITs (`tamboui-devtools-maven-plugin/src/it/*`, run by maven-invoker-plugin
  in `verify`) run real Maven builds of small apps through `tamboui-dev:run`; each app quits by
  itself and `verify.groovy` checks the build log and what the app wrote. Cover Maven behaviour
  (configuration, classpath, main class, reactor builds, annotation processors) there. Logs are in
  `tamboui-devtools-maven-plugin/target/it/<name>/build.log`.
- The build runs `dependency:analyze` with `failOnWarning`: declare every dependency the code uses
  directly, and nothing else.
- Test classes run in parallel, and so do the methods of the IT classes marked
  `@Execution(CONCURRENT)` (`src/test/resources/junit-platform.properties`). Give every test its
  own `@TempDir`; a test that changes JVM-wide state (system properties, `DevState`) must declare
  it with `@ResourceLock`. Wait for conditions with a deadline, never for a fixed time.
- Coverage: JaCoCo is not in the poms; run it from the command line. Attaching its agent through
  `JAVA_TOOL_OPTIONS` reaches every JVM of the build: the test JVMs, the app JVMs of the `*IT`
  tests, the CLI supervisors, and the invoker ITs' Maven builds and apps.
  ```bash
  mvn -q dependency:copy -Dartifact=org.jacoco:org.jacoco.agent:0.8.14:jar:runtime -DoutputDirectory=/tmp/jacoco
  mvn -q dependency:copy -Dartifact=org.jacoco:org.jacoco.cli:0.8.14:jar:nodeps -DoutputDirectory=/tmp/jacoco
  JAVA_TOOL_OPTIONS="-javaagent:/tmp/jacoco/org.jacoco.agent-0.8.14-runtime.jar=destfile=/tmp/jacoco/all.exec,append=true,includes=io.github.mmallya775.tamboui.devtools.*" mvn install -Dmaven.test.failure.ignore=true
  java -jar /tmp/jacoco/org.jacoco.cli-0.8.14-nodeps.jar report /tmp/jacoco/all.exec \
    --classfiles tamboui-devtools/target/classes --classfiles tamboui-devtools-maven-plugin/target/classes \
    --sourcefiles tamboui-devtools/src/main/java --sourcefiles tamboui-devtools-maven-plugin/src/main/java \
    --html /tmp/jacoco/html
  ```
  The tests that need a standby JVM fail in this run (`StandbyIT`, two `SupervisorProcessIT`
  cases): the JVM announces `JAVA_TOOL_OPTIONS` on startup, so the session rightly turns the
  standby off, and its code is undercounted. Not counted either: JVMs killed with SIGKILL write
  no data, and a line ending in `System.exit` shows as missed. The generated `HelpMojo` is in
  the report.
- `examples/` is **not** a reactor module. It uses the *installed* plugin, so run `mvn install`
  before trying a change there.
- Anything involving the TTY (key input, screen output, terminal cleanup) can only be checked
  with the terminal tests or by hand in a terminal. Run `tools/run_tty_tests.py` after changes to
  the agent, the overlay, swapping, repainting, state restore or the supervisor's process
  handling. They share `tools/ttylib.py` (a dev session on a temporary copy of an example, read
  through the pyte emulator); `KEEP_WORK=1` keeps the copy and its `dev.log`. They need only
  Python 3 and pyte, and CI runs them on Linux (`.github/workflows/ci.yml`).
- `tools/chaos.py` plays a long, seeded random dev session on `tools/chaos-app` (key presses,
  resizes, swappable and structural edits, new/deleted/renamed classes, compile errors, throwing
  render code, editor-style saves, crashes, stylesheet edits) and checks the screen, the kept
  state and the reload decision after every step. Run a few hundred steps with new seeds after
  changes to swapping, state restore or the supervisor; a failure prints the seed and the steps
  to repeat it. `--memory N` measures heap, metaspace and classes over N hot swaps.

## Layout

```
tamboui-devtools/                     runtime jar: agent + supervisor + DevState, no runtime deps
  io/github/mmallya775/tamboui/devtools/
    DevState.java                     public API: state kept across restarts
    internal/SessionLayout.java       file names/keys shared by supervisor and agent (the "protocol")
    internal/DevLog.java              session log (file, plus console only while the app isn't running)
    watch/                            DirectoryWatcher (watch service + fallback scan), FileChange,
                                      DirectorySnapshot (CRC diff), IgnoredFiles (editor noise)
    agent/                            runs INSIDE the app JVM
      DevAgent.java                   premain; class changes → swap / restart decision; exits when
                                      the supervisor process goes away
      AgentConfig.java                what the supervisor wrote into session.properties
      AgentLogger.java                logging seam (dev.log)
      PokeServer.java                 loopback socket: "rescan now" from the supervisor
      HotSwapper.java                 Instrumentation.redefineClasses
      ClassFiles.java                 tells a half-written class file from a whole one
      StructuralSwap.java             records loaded class bytes; prepares enhanced swaps (below)
      SwapPlanner.java                class-file diff/rewrite: companion class, lambda pairing
      HotSwapLinker.java              invokedynamic bootstraps for moved methods (public)
      CompanionAccess.java            what code moved to a companion may still access
      TuiRunnerTransformer.java       injects RunnerRegistry.register(this) into TuiRunner.<init>
                                      (and a modifiable post-render processor list), and
                                      AutoRestore.runStarting/runEnded around TuiRunner.run
      AutoRestore.java                state across restarts without app code (public: instrumented code)
      Standby.java                    standby JVM side: waits in premain, prepares library classes
      StateCapture.java               object graph → StateSnapshot by reflection; the exclusion list
      StateSnapshot.java              class-independent graph copy + binary form
      StateMerger.java                three-way restore (base / last / current) into live objects
      RunnerRegistry.java             weak refs to live TuiRunners (public: called from instrumented code)
      TamboUiBridge.java              repaint / quit / leave error screen (links against TamboUI)
      UiHooks.java                    in-app feedback seam; NONE until a TuiRunner exists
      StatusOverlay.java              the badge, as a PostRenderProcessor (links against TamboUI)
    launcher/                         the supervisor
      DevSession.java                 session loop: launch, watch, compile, relaunch
      StandbyJvm.java                 keeps the next app JVM started and prepared for a restart
      AgentPoke.java                  client side of the PokeServer
      IncrementalBuild.java           staging, API-change detection, dependents, pending failures,
                                      stale classes, routing classes to their module
      ClassApi.java                   class fingerprint / references (class-file API)
      SourceCompiler.java             javax.tools wrapper; which source produced which class;
                                      processors on the classpath that javac won't run
      TerminalModes.java              saves the terminal's modes, restores them after a failed run
      SessionLock.java                one session per session directory
      JavaRuntime.java                JetBrains Runtime → -XX:+AllowEnhancedClassRedefinition;
                                      JDK 26+ → --enable-final-field-mutation
      DevConfig.java, DevLauncher.java, AgentJarLocator.java
tamboui-devtools-maven-plugin/        Maven plugin, goal prefix tamboui-dev (plus generated help goal)
  io/github/mmallya775/tamboui/devtools/maven/
    RunMojo.java                      tamboui-dev:run: builds a DevConfig from the project; reactor
                                      modules, annotationProcessorPaths resolution; its parameter
                                      javadoc is what `mvn tamboui-dev:help -Ddetail` shows
    CompilerSettings.java             maven-compiler-plugin settings → javac options
    MainClasses.java                  configured main class, or detection in the compiled classes
    Arguments.java                    splits tamboui.args / tamboui.jvmArgs respecting quotes
    ResourceRoots.java                resource dirs safe to copy raw (not filtered, no targetPath)
  src/it/                             invoker ITs: run-app, multi-module, annotation-processor,
                                      processor-managed-version, processor-without-version,
                                      preview-features, autodetect-main, ambiguous-main
examples/counter-app/                 standalone Maven + Gradle example (not in the reactor);
                                      tamboui-dev.gradle.kts is the Gradle support users copy
examples/stateful-app/                widgets with ListState/TableState/TabsState (not in the reactor)
examples/toolkit-app/                 Toolkit DSL: list, text inputs, focus (not in the reactor)
examples/css-app/                     Toolkit styled by a .tcss stylesheet (not in the reactor)
tools/ttylib.py                       pseudo-terminal session helpers shared by the scripts below
tools/run_tty_tests.py                runs every terminal test
tools/tty_smoke_test.py               pseudo-terminal end-to-end test
tools/tty_state_test.py               pseudo-terminal test: state kept across hot swaps and restarts
tools/tty_gradle_test.py              pseudo-terminal test of the Gradle flow (also multi-project)
tools/bench_reload.py                 reload latency benchmark
tools/check_links.py                  Markdown link checker
tools/compat_matrix.py                tests against other TamboUI versions
tools/chaos.py, tools/chaos-app/      seeded random dev-session test and the app it edits
.github/workflows/ci.yml              CI: build and tests (Linux, macOS), terminal tests (Linux)
docs/guide.md                         user guide
```

## How a change flows

1. The supervisor's `DirectoryWatcher` notices a saved file (watch service, plus a full rescan
   every 2 s as a fallback) and calls `DevSession.onSourcesChanged`. It watches the source and
   resource roots of the app module and of every extra module (`DevConfig.Module`: other reactor
   modules, `--module`).
2. `IncrementalBuild` compiles the file, plus any that failed earlier, into `session/staging`, in
   one javac run for all modules.
   - If the public API or a constant value of a compiled class changed, the files that depend on
     it are compiled in the same batch. Dependents are found through constant-pool references,
     plus a name match in the source text, because inlined constants leave no reference behind.
   - Classes a compiled source used to produce but no longer does (a deleted nested class) are
     *stale*: treated like removed classes, hidden from javac, their users recompiled.
   - Only if the whole batch compiles are the classes *moved* into the classes directory of the
     module their source belongs to, and stale classes deleted.
   - Changed resources are copied by `DevSession`, as they are (filtered directories aren't
     watched).
3. The supervisor writes `compile.status` (`OK` or `ERROR` + summary) for the badge.
4. The supervisor pokes the agent (`AgentPoke` → `PokeServer`, loopback socket, port in
   `agent.port`). The agent rescans at once and calls `HotSwapper`. Its own file watcher
   (250 ms quiet period) only matters for classes written by others, such as IDE builds. Those
   write in place, so the agent waits up to 2 s for a half-written class file, then leaves it out
   until the rest arrives: never restart onto one.
   - **Swapped:** leave TamboUI's error screen, show the badge, dispatch a `ResizeEvent` to every
     `TuiRunner`. A resize is the one event that always repaints.
   - **Refused, or a resource changed:** write `restart.requested`, call `TuiRunner.quit()`,
     `System.exit` after 1.5 s at the latest. Shutdown hooks restore the terminal, save
     `DevState` and, when the restart marker exists, `app-state.bin` (see below). An app whose
     hooks take longer than 3 s is halted with a killed process's exit code, so that the
     supervisor puts back the terminal.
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
   the supervisor closes, deleting the temporary files libraries unpacked. The supervisor starts
   them one at a time (they connect to the same port). The first one of a session is a probe whose output goes to a file: a JVM
   that prints at startup would print over the app, so then there is none. `tamboui.standby=false`
   turns it off; Windows, non-HotSpot JVMs and options that clash in two JVMs (debug ports, other
   agents, log files) never get one.

At session start, before the first launch, the supervisor starts a warm-up compile so javac is
loaded when the first save comes. When compiles run annotation processors, it waits for it (at
most 5 s): processors load into the supervisor's JVM, and JDK warnings they trigger must be
printed before the app owns the terminal. The agent, for its part, exits when the supervisor
process goes away (`supervisorPid` in `session.properties`, since a dead supervisor is no longer
the parent), so a killed supervisor never leaves the app holding the terminal. When the app is the
one that is killed, `TerminalModes` in the supervisor puts the terminal back.

## Automatic state restore

`TuiRunner.run(handler, renderer)` calls `AutoRestore.runStarting` before the first frame. The
handler and renderer are the roots: lambdas keep what they use in `arg$N` fields. The graph is
captured there (the *base*: what the code created) and again on a restart (the *last* state) when
`run` returns, before the app's own cleanup (the Toolkit clears its runner field then), or by a
shutdown hook for runs still going; both go into `app-state.bin`. The next run captures its own fresh graph and
`StateMerger` writes a *last* value only where *current* still equals *base*, so the developer's
edits win over old runtime values. All writes are planned first and applied at the end.

- When something is restored that shouldn't be (a cache, a clock value, a per-frame registry of a
  library), add its class to `StateCapture`'s exclusion list. Apps opt fields out with `transient`.
- The roots and the run index are matched by position; classes and fields by name. Objects are
  matched one to one: the last capture records, for each object that existed at its run's start,
  its node in the base (by identity, held weakly), so it stands for this run's object at the same
  place as that base node; the others are matched by path. Hashed collections are compared and
  matched by content, never by iteration order (identity hash codes and `Set.of`'s salt differ
  between runs).
- A container (collection, array, record, optional) is only created when all its items can be: never
  half filled (`StateMerger.recreatable` must agree with what `rebuild` creates). JDK wrappers come
  back as the same kind (synchronized, unmodifiable, sorted). A run whose state couldn't be captured
  keeps its position with a placeholder.
- Objects that wouldn't come back the same are never recreated, only updated when the new run
  has them: views of JDK collections (they show their restored backing collection), sorted
  collections with their own comparator, instances of anonymous and local classes (javac numbers
  them). Hashed and sorted collections are re-filled after field writes that may change their
  elements' hash or order.
- Planning recurses over the graph on a thread with a large stack (deep linked structures); the
  writes run on the app's thread.
- Keep it fast: capture ~1 ms and restore ~5-25 ms for typical apps (logged in `dev.log`). A
  capture gives up after 250 ms (`AutoRestore.DEFAULT_BUDGET_NANOS`), 250,000 objects or
  4 million values in primitive arrays (`StateCapture.MAX_PRIMITIVES`) and logs that the state
  wasn't kept. Primitive arrays are kept unboxed (`StateSnapshot.PrimitiveItems`).
- Hold nothing in the app JVM that the next capture doesn't need: the previous run's snapshots are
  dropped once merged (they are several times the size of the app's state), runners and the
  objects of the base are held weakly, and only the first `AutoRestore.MAX_RUNS` run calls are kept.
- `app-state.bin` starts with a format version (`AutoRestore.MAGIC`, now `TDS3`); files of another
  version are ignored. Change the magic whenever the binary format changes.
- Saved bytes are untrusted input. Java-serialized values in `app-state.bin` are read with a
  filter that allows only `StateCapture.isValueClass`, and the `DevState` file with one that
  allows only its map of byte arrays. Never add an unfiltered `ObjectInputStream`.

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
  must fail softly (catch, log, carry on without that feature). The same goes for TamboUI's public
  API in `TamboUiBridge` and `StatusOverlay`: an app may use another TamboUI version than the one
  DevTools is built against, so catch `LinkageError` (`LinkageProblems` logs it once). After
  bumping `tamboui.version`, run the tests (`TuiRunnerTransformerTest` checks the transform), the
  smoke test and `tools/compat_matrix.py`.
- **Writing `final` fields by reflection** (state restore) goes through `FinalFields`: from JDK 26
  on the JVM prints a warning onto the app's terminal unless the supervisor enabled it
  (`JavaRuntime.finalFieldOptions`), and later JDKs deny it.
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
  machine (other builds running at the same time easily double the numbers). Keep work out of
  `premain` (the parent-process watch runs on its own thread for that reason). Don't leave threads
  blocked in native I/O at exit: on JDK 25 that alone adds ~300 ms to every restart, which is why
  the agent closes its watch service and socket in a shutdown hook.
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
- The first bridge of a moved method is kept for good and rewritten hosts get a new constant pool,
  so that superseded companions can be unloaded and editing a moved method costs the host nothing.
- Lambda methods are paired with the previous version by enclosing method, signature and code
  (line numbers ignored) and renamed to their JVM names, so javac renumbering can't make an old
  lambda object run another lambda's body. Ambiguous ones get fresh names: old objects keep the
  old code.
- Always refused, even where enhanced redefinition exists: a changed static initializer (with the
  methods and lambdas of the class it uses; the JVM never runs it again); changed instance
  initialization (every constructor, so field initializers and initializer blocks, with the
  methods and lambdas of the class they use, except lambdas stored straight into a field: objects
  that exist were built by the old code); and anonymous or local classes that may have swapped
  numbers (their `EnclosingMethod` changed, or a changed one shares its method with another).
  Code is compared without line numbers, debug labels, constant pool positions and javac's lambda
  numbers, so code that only moved isn't a change.

Tests: `SwapPlannerTest` (class-file level) and `StructuralSwapIT` (real JVMs, every accepted and
some refused changes), and `SwapFuzzIT`: generated apps and edits, every swapped version compared
with the same version run fresh (`-Dswapfuzz.cases=2000` for a long run; failures are minimized
into `target/swap-fuzz`). On a JetBrains Runtime, other refused changes are redefined as compiled
instead, since the supervisor enables `-XX:+AllowEnhancedClassRedefinition` there.

## Adding a configuration option

An option normally passes through every layer, in this order:

1. `DevConfig`: field plus builder method.
2. `DevLauncher`: CLI flag and `usage()` text, plus a case in `DevLauncherTest`.
3. `RunMojo`: `@Parameter` with a `tamboui.*` property, passed into the builder. Its javadoc is
   the user-facing help (`mvn tamboui-dev:help -Ddetail`); cover Maven-side behaviour with an
   invoker IT in `src/it`.
4. If the agent needs it: a key in `SessionLayout`, written in `DevSession.prepareSessionDir`, read
   in `AgentConfig`.
5. `docs/guide.md`: the configuration table; `CHANGELOG.md`: a line under *Unreleased*.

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

- Filtered resources (and those with a `targetPath`) aren't watched; applying Maven's filtering
  in the session would fix that.
- Gradle has no plugin, only the script `examples/counter-app/tamboui-dev.gradle.kts`, applied
  with `apply(from = ...)`; the session is started by `java`, not by Gradle.
- Annotation processors in dev mode are only tested with Lombok (the `annotation-processor`
  invoker IT).
- Windows hasn't been tested. `Process.destroy()` there doesn't let shutdown hooks run, so the
  terminal may not be restored if the supervisor is killed.
- Enhanced hot swap doesn't cover added fields, non-private methods, or new nested/anonymous
  classes (they change the nest attributes, which HotSpot can't redefine). Added fields might be
  done by keeping their values in a side table, rewriting field accesses in the companion.
- Methods moved to a companion are invisible to debuggers (breakpoints don't trigger).
- Hot swaps use up some metaspace: 12-19 KB each over the first 500 (`tools/chaos.py --memory`),
  rising to about 35 KB near 1,200 when every edit brings new constants. Most of it is HotSpot's:
  plain body edits cost the same with a bare `redefineClasses`. It frees old class versions, but
  only ever adds to a class's constant pool and copies the whole pool each time, and the freed
  copies are too small for the next one. So a swap costs more the more *new* constants the class had
  since its start. It also never unloads a lambda's class, and every lambda call site links a new
  one after a swap. Ours on top: each private method or lambda added under a new name keeps one
  companion. A restart frees it all, and the agent asks for one when metaspace or a constant pool
  runs out.
