#!/usr/bin/env python3
"""
End-to-end check of a real dev session in a pseudo-terminal (Linux/macOS).

Runs `mvn tamboui-dev:run` on a temporary copy of examples/counter-app, presses keys and edits
sources like a user, and reads the screen through a terminal emulator. Covers what unit tests
cannot: the TTY hand-over, hot swap, the in-app badge, restart with DevState and with automatic
state restore, terminal cleanup.

    pip install pyte
    mvn install                        # the example uses the installed plugin
    python3 tools/tty_smoke_test.py
"""
import os, sys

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


if __name__ == "__main__":
    run_suites({"counter": test_counter}, sys.argv[1:])
