#!/usr/bin/env python3
"""
End-to-end check of a real dev session in a pseudo-terminal (Linux/macOS).

Runs `mvn tamboui-dev:run` on a temporary copy of examples/counter-app, presses keys and edits
sources like a user, and reads the screen through a terminal emulator. Covers what unit tests
cannot: the TTY hand-over, hot swap, the in-app badge, restart with DevState and with automatic
state restore, terminal cleanup. A second suite edits the stylesheet of examples/css-app: a
resource change, so a restart that must bring back the new styles and the selection. A third one
kills the app and checks that the session gives the terminal back.

    pip install pyte
    mvn install                        # the example uses the installed plugin
    python3 tools/tty_smoke_test.py [counter|css|killed]
"""
import os, signal, sys

sys.dont_write_bytecode = True  # no __pycache__ in tools/
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ttylib import START_TIMEOUT, App, run_suites


def test_counter(check):
    app = App("counter-app", "com.example.counter")
    try:
        app.wait_re(r"Count: 0", START_TIMEOUT, "the app to render")
        check("app renders", True)
        for _ in range(3):
            app.session.send("+")
            app.session.pump(0.15)
        app.wait_re(r"Count: 3", what="keys to reach the app")
        check("keys reach the app", True)

        app.swap("View.java", '"Counter"', '"Clicks"', lambda t: "Clicks" in t)
        check("method body edit is hot-swapped", True)
        check("state kept by hot swap", "Count: 3" in app.text(), app.text())
        check("reload badge shown", "reloaded" in app.text(), app.text())

        # Enhanced hot swap: a new private helper method and a new lambda.
        pids = app.pids()
        app.swap("View.java",
                 [('.block(panel("Progress"))', ".block(progressPanel())"),
                  ("    private static Block panel(String title) {",
                   "    private static Block progressPanel() {\n"
                   '        return panel(List.of("prog", "ress").stream().map(s -> s.toUpperCase())'
                   '.reduce("", String::concat));\n'
                   "    }\n\n"
                   "    private static Block panel(String title) {")],
                 None, lambda t: "PROGRESS" in t)
        check("added helper method and lambda are hot-swapped", app.pids() == pids and "Count: 3" in app.text(),
              f"pids {pids} -> {app.pids()}\n{app.text()}")

        app.edit("View.java", "int percent = ", "int percent = oops + ")
        app.wait_re(r"compile error: View\.java", what="the compile error badge")
        check("compile error badge shown", True)
        app.edit("View.java", "int percent = oops + ", "int percent = ")
        app.wait(lambda t: "compile error" not in t and "Count: 3" in t, "the badge to clear after the fix")
        check("badge cleared after fix", True)

        app.edit("CounterState.java", "    int count() {",
                 "    private int extra;\n\n    int extra() {\n        return extra;\n    }\n\n    int count() {")
        app.edit("View.java", '"Count: " + state.count()', '"Count: " + state.count() + " extra: " + state.extra()')
        app.wait_re(r"Count: 3 extra: 0", 60, "the restart with DevState restored")
        check("structural change restarts with DevState restored", True)

        # Without DevState, the agent restores the app's objects by itself.
        app.edit("CounterApp.java", 'DevState.retain("counter", CounterState::new)', "new CounterState()")
        app.edit("CounterState.java", "    private int extra;", "    private int extra;\n    private int more;")
        app.edit("View.java", '" extra: " + state.extra()', '" extra: " + state.extra() + " more"')
        app.wait_re(r"extra: 0 more", 60, "the restart without DevState")
        check("restart without DevState", True)
        app.session.send("r++")
        app.wait_re(r"Count: 2 extra: 0 more", what="keys to reach the restarted app")
        check("keys reach the restarted app", True)
        app.edit("CounterState.java", "    private int more;", "    private int more;\n    private int evenMore;")
        app.edit("View.java", '" more"', '" more2"')
        app.wait_re(r"Count: 2 extra: 0 more2", 60, "the restart with state restored automatically")
        check("structural change restarts with state restored automatically", True)

        app.session.send("q")
        code = app.session.finish()
        check("quitting ends the session with exit 0", code == 0, f"exit code {code}")
        check("terminal restored (alternate screen left)", b"\x1b[?1049l" in app.session.raw[-4000:])
        check("no process left behind", not app.session.leftovers())
    finally:
        app.close()


DOWN = "\x1b[B"


def test_css(check):
    app = App("css-app", "com.example.css")
    try:
        app.wait_re(r">> Mercury", START_TIMEOUT, "the app to render")
        check("css: app renders", True)
        check("css: stylesheet applied", app.cell(r">> Mercury").bg == "cyan", app.text())
        app.keys(DOWN * 2, r"selected=2")
        pids = app.pids()

        took = app.swap("CssApp.java", '.title("Planets")', '.title("Worlds")', lambda t: "Worlds" in t)
        check(f"css: code edit is hot-swapped ({took:.2f} s)", app.pids() == pids and "selected=2" in app.text())

        runs = app.runs_started()
        app.edit("app.tcss", "$accent: cyan;", "$accent: magenta;", root="src/main/resources/styles")
        app.wait_restarted(runs, lambda t: app.cell(r">> Earth").bg == "magenta", "the new styles after a restart")
        check("css: stylesheet edit restarts with the new styles and the selection restored",
              len(app.pids()) > len(pids) and "selected=2" in app.text(), app.text())

        app.session.send("q")
        code = app.session.finish()
        check("css: quits with exit 0", code == 0, f"exit code {code}\n{app.text()}")
        check("css: no process left behind", not app.session.leftovers())
    finally:
        app.close()


def test_killed(check):
    """An app killed outright (kill -9, out of memory) can't put the terminal back; the session does,
    or Ctrl+C would do nothing any more: in raw mode the terminal doesn't make it a signal."""
    app = App("counter-app", "com.example.counter")
    try:
        app.wait_re(r"Count: 0", START_TIMEOUT, "the app to render")
        os.kill(int(app.pids()[-1]), signal.SIGKILL)
        app.wait_re(r"app exited with code 137", what="the session to notice")
        check("killed: alternate screen left", b"\x1b[?1049l" in app.session.raw[-4000:])
        app.edit("View.java", '"Counter"', '"Clicks"')
        app.wait_re(r"Clicks", what="the app to start again after a change")
        check("killed: a change starts the app again", True)
        os.kill(int(app.pids()[-1]), signal.SIGKILL)
        app.wait_re(r"app exited with code 137", what="the session to notice again")
        # Leaving the alternate screen also moves the cursor back to where the app started: done
        # again after the message, the shell's prompt would land on top of it.
        killed = app.session.raw.rfind(b"\x1b[?1049h")
        check("killed: alternate screen left once", app.session.raw.count(b"\x1b[?1049l", killed) == 1)
        app.session.send("\x03")
        check("killed: Ctrl+C ends the session", app.session.finish(15) is not None, app.text())
        check("killed: not left again by Ctrl+C", app.session.raw.count(b"\x1b[?1049l", killed) == 1)
        check("killed: no process left behind", not app.session.leftovers())
    finally:
        app.close()


if __name__ == "__main__":
    run_suites({"counter": test_counter, "css": test_css, "killed": test_killed}, sys.argv[1:])
