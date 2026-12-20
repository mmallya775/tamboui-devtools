#!/usr/bin/env python3
"""
Checks in a real terminal that UI state survives hot swaps of visual edits.

Runs `mvn tamboui-dev:run` on temporary copies of examples/stateful-app (TuiRunner + widgets)
and examples/toolkit-app (Toolkit DSL). For each it scrolls, selects, types, switches tabs and
moves the focus, then edits the rendering code like a user would (labels, colours, border types,
layout constraints, element structure) and checks that

  * the app was not restarted (same pid in dev.log), and
  * the screen shows the same scroll window, selection, focus and text as before.

It also checks that fixing an exception thrown by render code brings the app straight back, and
checks that a structural edit (a new field, so a restart) restores that state automatically.

    pip install pyte
    mvn install                        # the examples use the installed plugin
    python3 tools/tty_state_test.py [stateful|toolkit]
"""
import os, re, shutil, sys, tempfile, time

sys.dont_write_bytecode = True  # don't leave a __pycache__ behind when importing the smoke test
from tty_smoke_test import ROOT, Session

POLL = 0.02


class Failed(Exception):
    pass


class App:
    """A dev session on a temporary copy of one example."""

    def __init__(self, example, package):
        self.work = tempfile.mkdtemp(prefix="tamboui-dev-state-")
        self.dir = os.path.join(self.work, example)
        shutil.copytree(os.path.join(ROOT, "examples", example), self.dir,
                        ignore=shutil.ignore_patterns("target", "build", ".gradle"))
        self.src = os.path.join(self.dir, "src", "main", "java", *package.split("."))
        self.log = os.path.join(self.dir, "target", "tamboui-dev", "dev.log")
        self.session = Session(self.dir)

    def close(self):
        self.session.kill()
        if os.environ.get("KEEP_WORK"):  # keep the copy and its dev.log for debugging
            print(f"kept {self.work}")
        else:
            shutil.rmtree(self.work, ignore_errors=True)

    # --- screen -------------------------------------------------------------------------------

    def text(self):
        return self.session.text()

    def wait(self, predicate, what, timeout=15):
        """Polls the screen every POLL seconds until predicate(screen text) holds."""
        end = time.time() + timeout
        while time.time() < end:
            if not self.session.pump(POLL):
                break
            try:
                if predicate(self.text()):
                    return
            except Failed:
                pass  # e.g. a cell not drawn yet
        raise Failed(f"timed out waiting for {what}\n{self.text()}")

    def wait_re(self, pattern, timeout=15):
        self.wait(lambda t: re.search(pattern, t), repr(pattern), timeout)

    def keys(self, keys, settle_pattern):
        self.session.send(keys)
        self.wait_re(settle_pattern)

    def cell(self, pattern):
        """The screen cell at the first character of the first match of `pattern`."""
        for y, line in enumerate(self.session.screen.display):
            m = re.search(pattern, line)
            if m:
                return self.session.screen.buffer[y][m.start()]
        raise Failed(f"{pattern!r} not on screen\n{self.text()}")

    def column_of(self, pattern):
        for line in self.session.screen.display:
            m = re.search(pattern, line)
            if m:
                return m.start()
        return -1

    # --- dev.log ------------------------------------------------------------------------------

    def log_text(self):
        try:
            with open(self.log, encoding="utf-8", errors="replace") as f:
                return f.read()
        except FileNotFoundError:
            return ""

    def pids(self):
        return re.findall(r"app started \(pid (\d+)\)", self.log_text())

    def state_restored(self):
        """Whether the agent logged a successful automatic state restore."""
        return re.search(r"restored \d+ value\(s\) of the previous run's state", self.log_text()) is not None

    def runs_started(self):
        """How many runs have reached TuiRunner, i.e. own the terminal and draw."""
        return self.log_text().count("TuiRunner started")

    def wait_restarted(self, runs_before, predicate, what):
        """Waits until a new run has taken over the terminal, then until predicate(screen) holds.
        Until then the screen still shows the old run's last frame."""
        self.wait(lambda t: self.runs_started() > runs_before, "the new run to take over the terminal", 60)
        self.wait(lambda t: predicate(t) and self.state_restored(), what)

    def swaps(self):
        return self.log_text().count("hot-swapped")

    # --- edits --------------------------------------------------------------------------------

    def edit(self, name, old, new=None):
        """Replaces `old` by `new` in one write; `old` may be a list of (old, new) pairs."""
        path = os.path.join(self.src, name)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for o, n in old if isinstance(old, list) else [(old, new)]:
            if o not in text:
                raise Failed(f"{o!r} not found in {name}")
            text = text.replace(o, n, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)

    def swap(self, name, old, new, shows, timeout=15):
        """Edits a file and waits until the swap is logged and `shows(screen)` holds."""
        before = self.swaps()
        start = time.time()
        self.edit(name, old, new)
        self.wait(lambda t: self.swaps() > before and shows(t), f"hot swap of {name}: {old!r} -> {new!r}", timeout)
        return time.time() - start


class Checks:
    def __init__(self):
        self.failures = 0

    def __call__(self, name, ok, detail=""):
        print(("PASS " if ok else "FAIL ") + name + (f"\n     {detail}" if detail and not ok else ""), flush=True)
        if not ok:
            self.failures += 1


# ---------------------------------------------------------------------------------------------
# examples/stateful-app: ListState, TableState, TabsState and a paragraph scroll offset
# ---------------------------------------------------------------------------------------------

DOWN, UP, LEFT, RIGHT, PGDN = "\x1b[B", "\x1b[A", "\x1b[D", "\x1b[C", "\x1b[6~"


def stateful_snapshot(app, tab):
    """Goes to `tab` and returns what the user sees there: visible rows, highlighted row, state line."""
    current = int(re.search(r"tab=(\d)", app.text()).group(1))
    if current != tab:
        app.keys((RIGHT if tab > current else LEFT) * abs(tab - current), rf"tab={tab}")
    text = app.text()
    rows = {0: r"(?:Item|Entry) \d{3}", 1: r"R\d{3}", 2: r"Line \d{3}"}[tab]
    visible = re.findall(rows, text)
    highlighted = re.findall(r">> (" + rows + ")", text)
    state = re.findall(r"(?:list|table) sel=\S+ off=\d+|text scroll=\d+", text)
    return visible, highlighted, state


def stateful_all(app):
    """Snapshots of all tabs, ending on the list tab."""
    return {tab: stateful_snapshot(app, tab) for tab in (1, 2, 0)}


def test_stateful(check):
    app = App("stateful-app", "com.example.stateful")
    try:
        app.wait_re(r"Item 001", 120)
        check("stateful: app renders", True)
        pid = app.pids()

        # Scroll down and back up a little, so the selection sits inside the window and the offset
        # is not simply "selection at the bottom": recomputing the offset would show.
        app.keys(DOWN * 60, r"list sel=60 ")
        app.keys(UP * 5, r"list sel=55 ")
        app.keys(RIGHT, r"tab=1")
        app.keys(DOWN * 40, r"table sel=40 ")
        app.keys(UP * 3, r"table sel=37 ")
        app.keys(RIGHT, r"tab=2")
        app.keys(PGDN * 4, r"text scroll=40")
        baseline = stateful_all(app)
        visible, highlighted, _ = baseline[0]
        check("stateful: list scrolled with selection inside the window",
              highlighted == ["Item 056"] and visible[0] != "Item 001" and visible[-1] != "Item 056",
              f"{visible[:2]}..{visible[-1:]} highlighted={highlighted}")

        def same_state(name):
            now = stateful_all(app)
            check(f"stateful: {name}: no restart", app.pids() == pid, f"pids {pid} -> {app.pids()}")
            for tab in (0, 1, 2):
                check(f"stateful: {name}: tab {tab} shows the same rows, selection and offsets",
                      now[tab] == baseline[tab], f"before {baseline[tab]}\n     after  {now[tab]}")

        took = app.swap("View.java", 'panel("Items")', 'panel("Things")', lambda t: "Things" in t)
        same_state(f"label edit (swapped in {took:.2f} s)")

        app.swap("View.java", "fg(Color.BLACK).bg(Color.CYAN)", "fg(Color.BLACK).bg(Color.MAGENTA)",
                 lambda t: app.cell(r">> Item 056").bg == "magenta")
        same_state("highlight colour edit")

        app.swap("View.java", "BorderType.ROUNDED", "BorderType.DOUBLE", lambda t: "╔" in t)
        same_state("border type edit")

        info_x = app.column_of("State(?!ful)")
        app.swap("View.java", "Constraint.percentage(70)", "Constraint.percentage(40)",
                 lambda t: 0 < app.column_of("State(?!ful)") != info_x)
        same_state("layout constraint edit")

        # Render code throws: TamboUI shows its error screen. Saving the fix must bring the app
        # back by itself, without a key press, with the state intact.
        app.swap("View.java", "        renderInfo(frame, body.get(1), state);",
                 '        if (state.tab() >= 0) throw new IllegalStateException("boom");\n'
                 "        renderInfo(frame, body.get(1), state);",
                 lambda t: "boom" in t)
        check("stateful: render exception shows the error screen", "IllegalStateException" in app.text())
        # Let the repaint scheduled for the end of the previous swap's badge (2 s) pass first: it
        # would hide a fix that only shows up with the next repaint.
        app.session.pump(2.5)
        try:
            took = app.swap("View.java", '        if (state.tab() >= 0) throw new IllegalStateException("boom");\n', "",
                            lambda t: "Item 056" in t, timeout=1.0)
            detail = f"back after {took:.2f} s"
        except Failed as e:
            took, detail = None, str(e).splitlines()[0]
        check(f"stateful: fixing the exception leaves the error screen at once ({detail})", took is not None)
        if took is None:
            app.wait_re(r"Item 056")
        same_state("error screen recovery")

        # Event handling is code too: the handler lambda in main() is swapped like any method body.
        app.swap("StatefulApp.java", "state.move(10);", "state.move(20);", lambda t: True)
        stateful_snapshot(app, 2)
        app.keys(PGDN, r"text scroll=60")
        check("stateful: edited key handling applies to the next key press", app.pids() == pid)

        # Field initializers don't run again after a swap: the edit is applied, but existing
        # objects keep the values they were built with until the next restart.
        stateful_snapshot(app, 0)
        app.swap("AppState.java", '"Item %03d"', '"Entry %03d"', lambda t: True)
        app.session.pump(0.3)
        check("stateful: edited field initializer does not change existing state (expected)",
              "Item 056" in app.text() and "Entry" not in app.text() and app.pids() == pid)

        # A structural edit (new field) can't be swapped: the app restarts, and the automatic
        # restore brings back every selection and offset, with no DevState in the app.
        before = [stateful_snapshot(app, tab) for tab in (0, 1, 2)]
        runs = app.runs_started()
        app.edit("AppState.java", "    int textScroll;", "    int textScroll;\n    int extra;")
        # The snapshots leave the app on tab 2; the restore brings that tab back too.
        app.wait_restarted(runs, lambda t: "tab=2" in t and all(line in t for line in before[0][2]),
                           "the restored state")
        after = [stateful_snapshot(app, tab) for tab in (0, 1, 2)]
        # The list items come from the field initializer edited above ("Item" -> "Entry"): the
        # edited code wins for them, while selections and offsets come back.
        check("stateful: structural edit restarts and restores lists, table and scroll",
              len(app.pids()) > len(pid) and app.state_restored()
              and after[0][1] == ["Entry 056"] and repr(after).replace("Entry", "Item") == repr(before),
              "".join(f"\n  tab {i}: {b} != {a}" for i, (b, a) in enumerate(zip(before, after)) if b != a)
              + "\n" + app.text())

        app.session.send("q")
        check("stateful: quits with exit 0", app.session.finish() == 0)
    finally:
        app.close()


# ---------------------------------------------------------------------------------------------
# examples/toolkit-app: ListElement selection and scroll, TextInputState, focus
# ---------------------------------------------------------------------------------------------

TAB, SHIFT_TAB = "\t", "\x1b[Z"


def toolkit_snapshot(app):
    text = app.text()
    focus = re.search(r"focus=(\w+)", text)
    return {
        "visible": re.findall(r"Fruit \d{3}", text),
        "highlighted": re.findall(r">> (Fruit \d{3})", text),
        "focus": focus.group(1) if focus else None,
        "name": "Alice" in text,
        "note": "hello world" in text,
    }


def test_toolkit(check):
    app = App("toolkit-app", "com.example.toolkit")
    try:
        app.wait_re(r"Fruit 001", 120)
        check("toolkit: app renders", True)
        app.wait_re(r"focus=fruits")
        pid = app.pids()

        app.keys(DOWN * 50, r"selected=50")
        app.keys(UP * 4, r"selected=46")
        app.keys(TAB, r"focus=name")
        app.keys("Alice", r"Alice")
        app.keys(TAB, r"focus=note")
        app.keys("hello world", r"hello world")
        baseline = toolkit_snapshot(app)
        check("toolkit: list scrolled, text typed, focus on the last input",
              baseline["highlighted"] == ["Fruit 047"] and baseline["visible"][0] != "Fruit 001"
              and baseline["focus"] == "note", str(baseline))

        def same_state(name):
            now = toolkit_snapshot(app)
            check(f"toolkit: {name}: no restart", app.pids() == pid, f"pids {pid} -> {app.pids()}")
            check(f"toolkit: {name}: same list window, selection, focus and text", now == baseline,
                  f"before {baseline}\n     after  {now}")

        took = app.swap("Screen.java", '.title("Name")', '.title("Full name")', lambda t: "Full name" in t)
        same_state(f"label edit (swapped in {took:.2f} s)")

        app.swap("Screen.java", ".focusedBorderColor(Color.GREEN)", ".focusedBorderColor(Color.MAGENTA)",
                 lambda t: app.cell(r"Note").fg == "magenta")
        same_state("focus colour edit")

        app.swap("Screen.java", 'text(" Toolkit demo ").bold().cyan()).rounded()',
                 'text(" Toolkit demo ").bold().cyan()).doubleBorder()', lambda t: "╔" in t)
        same_state("border type edit")

        list_right = app.column_of(r"╮\s*╭")
        app.swap("Screen.java", "Constraint.percentage(50)", "Constraint.percentage(40)",
                 lambda t: 0 < app.column_of(r"╮\s*╭") != list_right)
        same_state("layout constraint edit")

        # Wrapping elements in a panel changes the element tree. Ids are explicit, so focus stays.
        app.swap("Screen.java",
                 [("        return column(\n                textInput(app.name)",
                   '        return panel("Inputs", column(\n                textInput(app.name)'),
                  ("                spacer());", "                spacer()));")],
                 None, lambda t: "Inputs" in t)
        same_state("element structure edit (inputs wrapped in a panel)")

        app.keys("!", r"hello world!")
        check("toolkit: typing still goes to the same input after the swaps",
              "Alice" in app.text() and "hello world!" in app.text())

        before_restart = toolkit_snapshot(app)
        runs = app.runs_started()
        app.edit("ToolkitDemo.java", "    final TextInputState note = new TextInputState();",
                 "    final TextInputState note = new TextInputState();\n    int extra;")
        app.wait_restarted(runs, lambda t: "focus=" in t and "Alice" in t, "the restored state")
        snap = toolkit_snapshot(app)
        # The list window is compared by its edges: text printed to the console between the two
        # runs can cover a row here, because this emulator has no alternate screen to hide it.
        def window(sn):
            return {**sn, "visible": sn["visible"][:1] + sn["visible"][-1:]}

        check("toolkit: structural edit restarts and restores list, text and focus",
              len(app.pids()) > len(pid) and app.state_restored()
              and window(snap) == window(before_restart), "".join(f"\n  {k}: {before_restart[k]} != {snap[k]}" for k in snap if snap[k] != before_restart[k])
              + "\n" + app.text())

        check("toolkit: no JDK native-access warning on the terminal after the restart",
              "restricted method" not in app.text(), app.text())

        app.session.send("\x03")
        code = app.session.finish()
        check("toolkit: quits with exit 0", code == 0, f"exit code {code}\n{app.text()}")
    finally:
        app.close()


def main():
    which = sys.argv[1:] or ["stateful", "toolkit"]
    check = Checks()
    for name in which:
        try:
            {"stateful": test_stateful, "toolkit": test_toolkit}[name](check)
        except Failed as e:
            check(f"{name}: {str(e).splitlines()[0]}", False, "\n".join(str(e).splitlines()[1:]))
    print("all checks passed" if check.failures == 0 else f"{check.failures} check(s) failed")
    sys.exit(1 if check.failures else 0)


if __name__ == "__main__":
    main()
