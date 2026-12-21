#!/usr/bin/env python3
"""
The Gradle flow of docs/guide.md, end to end in a pseudo-terminal (Linux/macOS): on a temporary
copy of examples/counter-app, `gradle tambouiDev` writes the argument file, then the command it
prints starts the dev session, which is driven like the Maven one in tty_smoke_test.py.

Skipped (exit 0) when no Gradle is found: set GRADLE to a Gradle executable, or put `gradle` on
the PATH. The example takes DevTools from mavenLocal(); a -Dmaven.repo.local=... in MAVEN_ARGS is
passed on to Gradle, so the same `mvn install` serves both. Gradle runs without its daemon, with
the configuration cache (the second run must reuse it).

    pip install pyte
    mvn install
    GRADLE=/path/to/gradle python3 tools/tty_gradle_test.py [counter|multi]
"""
import os, re, shlex, shutil, subprocess, sys

sys.dont_write_bytecode = True  # no __pycache__ in tools/
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ttylib import START_TIMEOUT, App, Failed, run_suites

GRADLE = os.environ.get("GRADLE") or shutil.which("gradle")


def gradle_args():
    args = ["--no-daemon", "--configuration-cache", "--console=plain"]
    m = re.search(r"-Dmaven\.repo\.local=(\S+)", os.environ.get("MAVEN_ARGS", ""))
    if m:
        args.append(f"-Dmaven.repo.local={m.group(1)}")
    return args


def gradle(app_dir, *tasks):
    run = subprocess.run([GRADLE, *gradle_args(), *tasks], cwd=app_dir, text=True,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    if run.returncode != 0:
        raise Failed(f"gradle {' '.join(tasks)} failed ({run.returncode})\n{run.stdout[-4000:]}")
    return run.stdout


class GradleApp(App):
    """`gradle tambouiDev` (twice: the second run must reuse the configuration cache), then the
    printed command in the terminal."""

    def __init__(self, example, package, setup=None):
        self.outputs = []
        self.command = None

        def prepare(app_dir):
            if setup:
                setup(app_dir)
            for _ in range(2):
                self.outputs.append(gradle(app_dir, "tambouiDev"))
            m = re.search(r"Start the dev session with:\s+(.+)", self.outputs[-1])
            if not m:
                raise Failed("tambouiDev printed no command\n" + self.outputs[-1])
            self.command = shlex.split(m.group(1))

        super().__init__(example, package, command=lambda: self.command, prepare=prepare, build_dir="build")


def test_counter(check):
    app = GradleApp("counter-app", "com.example.counter")
    try:
        check("gradle: configuration cache reused", "Configuration cache entry reused" in app.outputs[-1],
              app.outputs[-1])
        check("gradle: no deprecation warnings", "Deprecated Gradle features" not in "".join(app.outputs),
              app.outputs[0])
        app.wait_re(r"Count: 0", START_TIMEOUT, "the app to render")
        check("gradle: app renders", True)
        for _ in range(3):
            app.session.send("+")
            app.session.pump(0.15)
        app.wait_re(r"Count: 3", what="keys to reach the app")
        check("gradle: keys reach the app", True)

        pids = app.pids()
        app.swap("View.java", '"Counter"', '"Clicks"', lambda t: "Clicks" in t)
        check("gradle: hot swap keeps state", "Count: 3" in app.text() and app.pids() == pids, app.text())

        app.edit("View.java", "int percent = ", "int percent = oops + ")
        app.wait_re(r"compile error: View\.java", what="the compile error badge")
        check("gradle: compile error shown", True)
        app.edit("View.java", "int percent = oops + ", "int percent = ")
        app.wait(lambda t: "compile error" not in t and "Count: 3" in t, "the badge to clear after the fix")
        check("gradle: compile error cleared after the fix", True)

        app.edit("CounterState.java", "    int count() {",
                 "    private int extra;\n\n    int extra() {\n        return extra;\n    }\n\n    int count() {")
        app.edit("View.java", '"Count: " + state.count()', '"Count: " + state.count() + " extra: " + state.extra()')
        app.wait_re(r"Count: 3 extra: 0", 60, "the restart with state kept")
        check("gradle: new field restarts with state kept", len(app.pids()) > len(pids))
        app.session.send("+")
        app.wait_re(r"Count: 4 extra: 0", what="keys to reach the restarted app")

        app.session.send("q")
        code = app.session.finish()
        check("gradle: quitting ends the session with exit 0", code == 0, f"exit code {code}\n{app.text()}")
        check("gradle: no process left behind", not app.session.leftovers())
    finally:
        app.close()


LABELS = """package com.example.lib;

public final class Labels {
    private Labels() {}

    public static String hello() {
        return "Hello from lib";
    }
}
"""


def add_library(app_dir):
    """Makes the app the root of a multi-project build, with a `lib` project it depends on."""
    lib_src = os.path.join(app_dir, "lib", "src", "main", "java", "com", "example", "lib")
    os.makedirs(lib_src)
    with open(os.path.join(lib_src, "Labels.java"), "w") as f:
        f.write(LABELS)
    with open(os.path.join(app_dir, "lib", "build.gradle.kts"), "w") as f:
        f.write('plugins {\n    `java-library`\n}\n\n'
                'java {\n    toolchain.languageVersion = JavaLanguageVersion.of(25)\n}\n')
    with open(os.path.join(app_dir, "settings.gradle.kts"), "a") as f:
        f.write('include("lib")\n')
    for path, old, new in [
        ("build.gradle.kts", "dependencies {", 'dependencies {\n    implementation(project(":lib"))'),
        ("src/main/java/com/example/counter/View.java", 'panel("Hello")', "panel(com.example.lib.Labels.hello())"),
    ]:
        path = os.path.join(app_dir, path)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        with open(path, "w", encoding="utf-8") as f:
            f.write(text.replace(old, new, 1))


def test_multi(check):
    app = GradleApp("counter-app", "com.example.counter", add_library)
    try:
        app.wait_re(r"Count: 0", START_TIMEOUT, "the app to render")
        app.wait_re(r"Hello from lib", what="the label from the library project")
        check("multi: app with a library project renders", True)
        app.session.send("++")
        app.wait_re(r"Count: 2", what="keys to reach the app")

        pids = app.pids()
        app.edit("Labels.java", '"Hello from lib"', '"Howdy from lib"', root="lib/src/main/java/com/example/lib")
        app.wait(lambda t: "Howdy from lib" in t, "the library edit to show")
        check("multi: library edit is hot-swapped with state kept", app.pids() == pids and "Count: 2" in app.text(),
              f"pids {pids} -> {app.pids()}\n{app.text()}")

        app.session.send("q")
        code = app.session.finish()
        check("multi: quitting ends the session with exit 0", code == 0, f"exit code {code}\n{app.text()}")
        check("multi: no process left behind", not app.session.leftovers())
    finally:
        app.close()


if __name__ == "__main__":
    if not GRADLE:
        print("SKIP: no Gradle found (set GRADLE or put gradle on the PATH)")
        sys.exit(0)
    run_suites({"counter": test_counter, "multi": test_multi}, sys.argv[1:])
