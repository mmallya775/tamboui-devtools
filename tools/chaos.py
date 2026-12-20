#!/usr/bin/env python3
"""
Chaos test: a long, seeded random sequence of the things a developer does during a dev session,
with the app's invariants checked after every step.

Runs `mvn tamboui-dev:run` on a temporary copy of tools/chaos-app, in a pseudo-terminal read
through pyte, once per mode: `widgets` (TuiRunner + widgets, F-key screens, a list, a text field)
and `toolkit` (Toolkit DSL styled by a .tcss stylesheet). Both have a background thread that
updates the model every 100 ms through runOnRenderThread. The steps are

  * key presses (counter, list selection, screens, typing, focus), checked on screen, and
    resizing the terminal;
  * edits: a body string, added/removed lambdas, private helpers and constants (hot swap), the
    body of the key handler (a lambda created once), added/removed fields, package-private
    methods and nested classes (restart), a new class, a deleted class, a renamed class, a compile
    error and its fix, render code that throws and its fix, two files saved together, one file
    saved twice quickly or several times within 100 ms, keys typed during a hot swap, a file
    touched or saved without changes (nothing happens), and (toolkit) the stylesheet (restart).

After each step it checks that the app is alive (its clock ticks), the screen shows exactly the
markers the sources should produce, the state typed in by keys is still there (after hot swaps
and restarts), the decision in dev.log (hot swap / restart / nothing) matches the kind of edit,
the pid changed only for restarts, no stack trace or JVM warning is on the screen, and dev.log
has no unexpected failure. At the end it quits the app and checks for exit code 0 and no
leftover processes. It also samples the app JVM's resident memory after every hot swap; --memory
runs hot swaps only and reports heap, metaspace and loaded classes after a full GC (jcmd).

    pip install pyte
    mvn install                                   # the app uses the installed plugin
    python3 tools/chaos.py                        # short run: seed 1, 40 steps per mode
    python3 tools/chaos.py --seed 7 --steps 400 --mode widgets
    python3 tools/chaos.py --memory 500           # 500 hot swaps in a row, prints memory samples

A failure prints the seed, the step number and the step history, so the run can be repeated
with the same --seed. KEEP_WORK=1 keeps the temporary copy and its target/tamboui-dev/dev.log.
"""
import argparse, os, random, re, shutil, subprocess, sys, tempfile, time

sys.dont_write_bytecode = True  # no __pycache__ in tools/
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ttylib import COLS, ROOT, ROWS, START_TIMEOUT, App, Failed, Session

DOWN, UP, TAB, BACKSPACE = "\x1b[B", "\x1b[A", "\t", "\x7f"
F_KEYS = {"LIST": "\x1bOP", "FORM": "\x1bOQ", "CLOCK": "\x1bOR"}
PKG = "com.example.chaos"
SWAP_TIMEOUT, RESTART_TIMEOUT, QUIET = 20, 60, 1.2
MAX_ELEMENTS = 6
CSS_COLORS = ["green", "red", "yellow", "magenta", "blue"]
PYTE_COLOR = {"yellow": "brown"}  # pyte's name for ANSI colour 33

# Text that must never be on screen, except where a step expects an exception.
BAD_SCREEN = re.compile(r"Exception|\tat |\bat [a-z]+\.[\w.$]+\(|WARNING|restricted method|Picked up")
# dev.log lines that are failures, unless the step expects them.
BAD_LOG = re.compile(r"fail|exception|error|cannot|could not|crash", re.IGNORECASE)


class ChaosApp(App):
    """A dev session on a temporary copy of tools/chaos-app, with `main` as the main class."""

    def __init__(self, main):
        self.work = tempfile.mkdtemp(prefix="tamboui-dev-chaos-")
        self.dir = os.path.join(self.work, "chaos-app")
        shutil.copytree(os.path.join(ROOT, "tools", "chaos-app"), self.dir,
                        ignore=shutil.ignore_patterns("target", "build"))
        self.src = os.path.join(self.dir, "src", "main", "java", *PKG.split("."))
        self.log = os.path.join(self.dir, "target", "tamboui-dev", "dev.log")
        self.main = main
        self.session = None

    def launch(self):
        self.session = Session(self.dir, [f"-Dtamboui.mainClass={PKG}.{self.main}"])

    def close(self):
        if self.session:
            self.session.kill()
        if os.environ.get("KEEP_WORK"):
            print(f"kept {self.work}")
        else:
            shutil.rmtree(self.work, ignore_errors=True)


def rss_kb(pid):
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1])
    except OSError:
        pass
    return None


def jvm_memory(pid):
    """After a full GC: (heap used MB, metaspace used MB, classes loaded - unloaded), from jcmd."""
    def jcmd(*args):
        return subprocess.run(["jcmd", str(pid), *args], capture_output=True, text=True, timeout=60).stdout
    try:
        jcmd("GC.run")
        heap = re.search(r"used (\d+)K", jcmd("GC.heap_info"))
        meta = re.search(r"Metaspace\s+used (\d+)K", jcmd("VM.metaspace"))
        perf = jcmd("PerfCounter.print")
        loaded = re.search(r"java\.cls\.loadedClasses=(\d+)", perf)
        unloaded = re.search(r"java\.cls\.unloadedClasses=(\d+)", perf)
        hidden = re.search(r"sun\.cls\.hiddenClassesCount=(\d+)", perf)
        return (int(heap.group(1)) // 1024 if heap else None, int(meta.group(1)) // 1024 if meta else None,
                int(loaded.group(1)) - int(unloaded.group(1)) if loaded and unloaded else None)
    except (OSError, subprocess.SubprocessError):
        return None


class Elem:
    """One marker in the chaos line: how the body produces it, and what it needs elsewhere."""

    KINDS = ("lambda", "helper", "const", "field", "method", "extra", "nested")
    # A field, a non-private method or a nested class changes what HotSpot can redefine.
    RESTART_KINDS = ("field", "method", "nested")

    def __init__(self, kind, n):
        self.kind, self.n = kind, n

    def marker(self):
        return {"plain": f"body=B{self.n}", "lambda": f"lam=L{self.n}", "helper": f"hlp=H{self.n}",
                "const": f"cst=C{self.n}", "field": f"fld={self.n}", "method": f"mth=M{self.n}",
                "extra": f"ext=E{self.n}", "nested": f"nst=N{self.n}"}[self.kind]

    def expr(self):
        n = self.n
        return {"plain": f'"body=B{n}"', "lambda": f'((Supplier<String>) () -> "lam=L{n}").get()',
                "helper": f"hlp{n}()", "const": f"CST{n}", "field": f'"fld=" + fld{n}', "method": f"mth{n}()",
                "extra": f"Extra{n}.text()", "nested": f"Nest{n}.text()"}[self.kind]

    def field_decl(self):
        if self.kind == "const":
            return f'    private static final String CST{self.n} = "cst=C{self.n}";'
        if self.kind == "field":
            return f"    static int fld{self.n} = {self.n};"
        return None

    def helper_decl(self):
        if self.kind == "helper":
            return f'    private static String hlp{self.n}() {{\n        return "hlp=H{self.n}";\n    }}'
        if self.kind == "method":
            return f'    static String mth{self.n}() {{\n        return "mth=M{self.n}";\n    }}'
        if self.kind == "nested":
            return (f'    private static final class Nest{self.n} {{\n        static String text() {{\n'
                    f'            return "nst=N{self.n}";\n        }}\n    }}')
        return None


class Chaos:
    def __init__(self, mode, seed, verbose):
        self.mode, self.rng, self.verbose = mode, random.Random(seed), verbose
        self.seed = seed
        self.view = "View.java" if mode == "widgets" else "ToolkitView.java"
        self.n = 0
        self.elems = [Elem("plain", 0)]
        self.footer = 0
        self.css = "green"
        self.history = []
        self.rss = []  # (step, pid, kB) after hot swaps
        self.jvm = []  # memory mode: (step, heap MB, metaspace MB, loaded classes) after a full GC
        self.counts = {}
        # Expected UI state, set by key steps.
        self.size = (ROWS, COLS)
        if mode == "widgets":
            self.state = {"screen": "LIST", "count": 0, "sel": 0, "inp": "", "done": set()}
            self.count_step = 1
        else:
            self.state = {"focus": "planets", "sel": 0, "inp": ""}
        self.app = ChaosApp("WidgetsApp" if mode == "widgets" else "ToolkitMain")
        self.log_offset = 0

    # --- source generation ----------------------------------------------------------------------

    def next_n(self):
        self.n += 1
        return self.n

    def write_view(self, extra_body=""):
        write(os.path.join(self.app.src, self.view), self.view_text(extra_body))

    def view_text(self, extra_body=""):
        path = os.path.join(self.app.src, self.view)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        if self.mode == "widgets":
            body = "".join(f"        lines.add(Line.from({e.expr()}));\n" for e in self.elems)
        else:
            body = "".join(f"        lines.append({e.expr()}).append(' ');\n" for e in self.elems)
        fields = "\n".join(d for d in (e.field_decl() for e in self.elems) if d)
        helpers = "\n\n".join(d for d in (e.helper_decl() for e in self.elems) if d)
        text = replace_region(text, "CHAOS-BODY", extra_body + body, "        ")
        text = replace_region(text, "CHAOS-FIELDS", fields + "\n" if fields else "", "    ")
        return replace_region(text, "CHAOS-HELPERS", helpers + "\n" if helpers else "", "    ")

    def write_extra(self, n):
        write(os.path.join(self.app.src, f"Extra{n}.java"),
              f'package {PKG};\n\nfinal class Extra{n} {{\n\n    private Extra{n}() {{}}\n\n'
              f'    static String text() {{\n        return "ext=E{n}";\n    }}\n}}\n')

    def write_footer(self):
        path = os.path.join(self.app.src, "Footer.java")
        with open(path, encoding="utf-8") as f:
            text = f.read()
        write(path, replace_region(text, "CHAOS-FOOTER", f'        String mark = "foot=F{self.footer}";\n',
                                   "        "))

    def css_path(self):
        return os.path.join(self.app.dir, "src", "main", "resources", "styles", "chaos.tcss")

    def css_text(self):
        with open(self.css_path(), encoding="utf-8") as f:
            text = f.read()
        return replace_region(text, "CHAOS-CSS", f".cssmark {{\n    color: {self.css};\n}}\n", "",
                              comment=("/* ", " */"))

    def write_css(self):
        write(self.css_path(), self.css_text())

    # --- what the screen and the log must show ----------------------------------------------------

    def markers(self):
        return [e.marker() for e in self.elems] + [f"foot=F{self.footer}"]

    def state_ok(self, t):
        s = self.state
        if self.mode == "widgets":
            want = [f"screen={s['screen']}", f"count={s['count']};", f"sel={s['sel']};", f"inp={s['inp']};",
                    f"done={len(s['done'])};"]
        else:
            # The list keeps its selection in view.
            want = [f"focus={s['focus']};", f"sel={s['sel']};", f"inp={s['inp']};", f">> Planet {s['sel'] + 1:03}"]
        return all(w in t for w in want) and self.window in (None, self.first_row(t))

    def screen_ok(self, t):
        if not all(shown(m, t) for m in self.markers()):
            return False
        if any(shown(g, t) for g in self.gone):
            return False
        if self.mode == "toolkit" and self.css_cell() != PYTE_COLOR.get(self.css, self.css):
            return False
        return self.state_ok(t) and not BAD_SCREEN.search(t)

    @staticmethod
    def first_row(t):
        """The first list row on screen: the list's scroll offset, which edits must keep."""
        m = re.search(r"(?:Task|Planet) \d{3}", t)
        return m.group(0) if m else None

    def css_cell(self):
        try:
            return self.app.cell(r"CSSMARK").fg
        except Failed:
            return None

    def new_log(self):
        return self.app.log_text()[self.log_offset:]

    def ticks(self):
        m = re.search(r"ticks=(\d+)", self.app.text())
        return int(m.group(1)) if m else None

    # --- steps ------------------------------------------------------------------------------------

    def fail(self, what, detail=""):
        t = self.app.text()
        detail += (f"\nexpected markers {self.markers()}, gone {self.gone}, state {self.state}"
                   f"\nmissing {[m for m in self.markers() if not shown(m, t)]}, still there {[g for g in self.gone if shown(g, t)]}"
                   f", state ok {self.state_ok(t)}, bad text {BAD_SCREEN.findall(t)}")
        if self.mode == "toolkit":
            detail += f", css colour {self.css_cell()} (want {self.css}), highlighted {re.findall(r'>> (Planet \d+)', t)}"
        raise Failed(f"{what}\n{detail}\n--- screen ---\n{self.app.text()}\n--- dev.log (this step) ---\n"
                     f"{self.new_log()[-4000:]}")

    def wait(self, pred, what, timeout):
        try:
            self.app.wait(pred, what, timeout)
        except Failed as e:
            self.fail(f"timed out waiting for {what}", str(e).splitlines()[0])

    def begin(self):
        self.log_offset = len(self.app.log_text())
        self.begin_keep_log()
        self.gone = []

    def begin_keep_log(self):
        """Takes the run's pid and counts as they are now, still checking the log from begin()."""
        self.pid = self.app.pids()[-1]
        self.runs = self.app.runs_started()
        self.restarts_before = self.app.log_text().count("restarting app")

    def expect(self, decision, allowed_log=(), timeout=None):
        """Waits for the outcome of an edit: 'swap', 'restart' or 'none', then checks everything."""
        if decision == "swap":
            self.wait(lambda t: "hot-swapped" in self.new_log() and self.screen_ok(t), "the hot swap on screen",
                      timeout or SWAP_TIMEOUT)
        elif decision == "restart":
            self.wait(lambda t: self.app.runs_started() > self.runs, "the restarted app to take over the terminal",
                      timeout or RESTART_TIMEOUT)
            self.wait(lambda t: self.screen_ok(t), "the restarted app with its state restored", SWAP_TIMEOUT)
        else:
            self.app.session.pump(QUIET)
            self.wait(lambda t: self.screen_ok(t), "the unchanged screen", SWAP_TIMEOUT)
        log = self.new_log()
        swapped, restarted = "hot-swapped" in log, "restarting:" in log
        if decision == "swap" and restarted:
            self.fail("expected a hot swap, but the app restarted")
        if decision == "none" and (swapped or restarted):
            self.fail("expected no reload")
        if decision == "none_or_swap" and restarted:
            self.fail("expected no restart")
        pid = self.app.pids()[-1]
        if decision != "restart" and pid != self.pid:
            self.fail(f"the app was restarted unexpectedly (pid {self.pid} -> {pid})")
        if decision == "restart":
            if pid == self.pid:
                self.fail("expected a restart, but the pid is the same")
            if not self.app.state_restored() or "restored" not in log:
                self.fail("restart without a state restore in dev.log")
        # Any reason is fine for a restart (the JVM's own refusal of a nested class included).
        self.check_log(tuple(allowed_log) + (("restarting",) if decision == "restart" else ()))
        self.check_alive()
        if decision == "swap":
            kb = rss_kb(pid)
            if kb:
                self.rss.append((len(self.history), pid, kb))

    def check_log(self, allowed):
        for line in self.new_log().splitlines():
            if BAD_LOG.search(line) and not any(a in line for a in allowed):
                self.fail(f"unexpected dev.log line: {line}")

    def check_alive(self):
        first = self.ticks()
        self.wait(lambda t: self.ticks() is not None and self.ticks() != first, "the clock to tick", 5)

    def step_keys(self):
        s, r = self.state, self.rng
        if self.mode == "widgets":
            choices = ["count", "move", "screen", "toggle"] if s["screen"] != "FORM" else ["type", "erase", "screen"]
            if s["screen"] != "LIST":
                choices = [c for c in choices if c != "toggle"]
            what = r.choice(choices)
            if what == "count":
                k = r.randint(1, 5)
                keys, s["count"] = "+" * k, s["count"] + k * self.count_step
            elif what == "move":
                k = r.randint(-30, 40)
                keys, s["sel"] = (DOWN if k > 0 else UP) * abs(k), max(0, min(149, s["sel"] + k))
            elif what == "toggle":
                keys = " "
                s["done"] ^= {s["sel"]}
            elif what == "screen":
                s["screen"] = r.choice([x for x in F_KEYS if x != s["screen"]])
                keys = F_KEYS[s["screen"]]
            elif what == "type":
                word = "".join(r.choice("abcdefghijklmnoprstuvwxyz") for _ in range(r.randint(1, 4)))
                if len(s["inp"]) + len(word) > 20:
                    word = ""
                keys, s["inp"] = word, s["inp"] + word
            else:
                k = min(len(s["inp"]), r.randint(1, 3))
                keys, s["inp"] = BACKSPACE * k, s["inp"][: len(s["inp"]) - k]
        else:
            choices = ["focus"] + (["move"] if s["focus"] == "planets" else ["type", "erase"])
            what = r.choice(choices)
            if what == "focus":
                keys, s["focus"] = TAB, "note" if s["focus"] == "planets" else "planets"
            elif what == "move":
                k = r.randint(-20, 30)
                keys, s["sel"] = (DOWN if k > 0 else UP) * abs(k), max(0, min(79, s["sel"] + k))
            elif what == "type":
                word = "".join(r.choice("abcdefghijklmnoprstuvwxyz") for _ in range(r.randint(1, 4)))
                if len(s["inp"]) + len(word) > 20:
                    word = ""
                keys, s["inp"] = word, s["inp"] + word
            else:
                k = min(len(s["inp"]), r.randint(1, 3))
                keys, s["inp"] = BACKSPACE * k, s["inp"][: len(s["inp"]) - k]
        self.history[-1] += f" {what}"
        self.app.session.send(keys)
        self.window = None  # moving the selection may scroll the list: take the new window from the screen
        self.wait(lambda t: self.screen_ok(t), f"the screen after keys ({what})", SWAP_TIMEOUT)
        self.app.session.pump(0.05)
        self.window = self.first_row(self.app.text())

    def step_body(self):
        old = self.elems[0]
        self.gone.append(old.marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.write_view()
        self.expect("swap")

    def step_add(self):
        kind = self.rng.choice(Elem.KINDS)
        self.history[-1] += f" {kind}"
        e = Elem(kind, self.next_n())
        if kind == "extra":
            self.write_extra(e.n)
        self.elems.insert(self.rng.randint(1, len(self.elems)), e)
        self.write_view()
        self.expect("restart" if kind in Elem.RESTART_KINDS else "swap")

    def step_remove(self):
        e = self.rng.choice(self.elems[1:])
        self.history[-1] += f" {e.kind}"
        self.elems.remove(e)
        self.gone.append(e.marker())
        self.write_view()
        if e.kind == "extra":
            os.remove(os.path.join(self.app.src, f"Extra{e.n}.java"))
        self.expect("restart" if e.kind in Elem.RESTART_KINDS else "swap")

    def step_rename_class(self):
        old = self.rng.choice([e for e in self.elems if e.kind == "extra"])
        new = Elem("extra", self.next_n())
        self.write_extra(new.n)
        self.elems[self.elems.index(old)] = new
        self.gone.append(old.marker())
        self.write_view()
        os.remove(os.path.join(self.app.src, f"Extra{old.n}.java"))
        self.expect("swap")

    def step_compile_error(self):
        self.write_view(extra_body="        int broken = ;\n")
        self.wait(lambda t: "compilation failed" in self.new_log() and "compile error" in t,
                  "the compile error badge", SWAP_TIMEOUT)
        if "hot-swapped" in self.new_log() or "restarting:" in self.new_log():
            self.fail("a compile error reloaded the app")
        self.check_alive()
        if self.rng.random() < 0.5:
            # Fix it with the same edit undone: the classes are unchanged, nothing to reload.
            self.write_view()
            self.wait(lambda t: "compile error" not in t, "the compile error badge to go away", SWAP_TIMEOUT)
            self.expect("none", allowed_log=("compilation failed", "error:", "^", "int broken"))
        else:
            self.step_body_after_error()

    def step_body_after_error(self):
        self.history[-1] += " fixed-with-change"
        self.gone.append(self.elems[0].marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.write_view()
        self.expect("swap", allowed_log=("compilation failed", "error:", "^", "int broken"))

    def step_throw(self):
        n = self.next_n()
        root = "lines" if self.mode == "widgets" else "app"
        self.write_view(extra_body=f'        if ({root} != null) throw new IllegalStateException("chaos-boom-{n}");\n')
        self.wait(lambda t: f"chaos-boom-{n}" in t and "hot-swapped" in self.new_log(), "the render error on screen",
                  SWAP_TIMEOUT)
        self.app.session.pump(0.3)
        self.gone.append(self.elems[0].marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.gone.append(f"chaos-boom-{n}")
        self.write_view()
        self.wait(lambda t: self.new_log().count("hot-swapped") >= 2 and self.screen_ok(t),
                  "the fixed render code on screen", SWAP_TIMEOUT)
        self.expect("swap", allowed_log=(f"chaos-boom-{n}",))

    def step_two_files(self):
        self.gone += [self.elems[0].marker(), f"foot=F{self.footer}"]
        self.elems[0] = Elem("plain", self.next_n())
        self.footer = self.next_n()
        self.write_footer()
        self.write_view()
        self.expect("swap")

    def step_double_save(self):
        self.gone.append(self.elems[0].marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.write_view()
        time.sleep(self.rng.choice([0, 0.005, 0.03, 0.08, 0.2]))
        self.gone.append(self.elems[0].marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.write_view()
        self.expect("swap")

    def step_handler(self):
        """Edits the body of the key handler, a lambda object created once at startup."""
        self.count_step = self.rng.choice([x for x in (1, 2, 3, 5) if x != self.count_step])
        path = os.path.join(self.app.src, "WidgetsApp.java")
        with open(path, encoding="utf-8") as f:
            text = f.read()
        write(path, replace_region(text, "CHAOS-STEP", f"                            model.counter += {self.count_step};\n",
                                   "                            "))
        self.expect("swap")
        if self.state["screen"] != "FORM":
            self.state["count"] += self.count_step
            self.app.session.send("+")
            self.wait(lambda t: self.screen_ok(t), "the edited key handler to count", SWAP_TIMEOUT)

    def step_type_during_swap(self):
        """Saves an edit and presses keys right away, while the swap is under way: no key is lost."""
        self.gone.append(self.elems[0].marker())
        self.elems[0] = Elem("plain", self.next_n())
        self.write_view()
        if self.mode == "widgets" and self.state["screen"] != "FORM":
            self.state["count"] += 3 * self.count_step
            keys = "+++"
        elif self.mode == "toolkit" and self.state["focus"] == "note" and len(self.state["inp"]) < 15:
            self.state["inp"] += "xyz"
            keys = "xyz"
        else:
            keys = ""
        for ch in keys:
            self.app.session.send(ch)
            self.app.session.pump(self.rng.choice([0, 0.01, 0.03]))
        self.expect("swap")

    def step_burst(self):
        """Saves several versions within ~100 ms, like an editor with format-on-save or a quick undo."""
        for _ in range(self.rng.randint(3, 6)):
            self.gone.append(self.elems[0].marker())
            self.elems[0] = Elem("plain", self.next_n())
            self.write_view()
            time.sleep(self.rng.choice([0, 0.01, 0.02, 0.04]))
        self.expect("swap")

    def step_resize(self):
        rows, cols = self.rng.choice([s for s in [(30, 100), (34, 110), (28, 96), (40, 120)] if s != self.size])
        self.size = (rows, cols)
        self.app.session.resize(rows, cols)
        self.window = None  # the list may scroll to keep the selection visible
        self.wait(lambda t: self.screen_ok(t), f"the app redrawn at {cols}x{rows}", SWAP_TIMEOUT)
        self.app.session.pump(0.1)
        self.window = self.first_row(self.app.text())
        self.check_alive()

    def step_editor_save(self):
        """Saves like editors that never write the file in place: through temporary files, renames
        and backups next to it. Only the final content may count."""
        style = self.rng.choice(["jetbrains", "vim", "gedit", "emacs"])
        self.history[-1] += f" {style}"
        css = self.mode == "toolkit" and self.rng.random() < 0.3
        if css:
            self.css = self.rng.choice([c for c in CSS_COLORS if c != self.css])
            path = self.css_path()
            content = self.css_text()
        else:
            self.gone.append(self.elems[0].marker())
            self.elems[0] = Elem("plain", self.next_n())
            path = os.path.join(self.app.src, self.view)
            content = self.view_text()
        folder, name = os.path.split(path)
        if style == "jetbrains":
            write(path + "___jb_tmp___", content)
            os.replace(path, path + "___jb_old___")
            os.replace(path + "___jb_tmp___", path)
            os.remove(path + "___jb_old___")
        elif style == "vim":
            probe = os.path.join(folder, "4913")
            write(probe, "")
            os.remove(probe)
            swp = os.path.join(folder, f".{name}.swp")
            write(swp, "vim swap " * 50)
            os.replace(path, path + "~")
            write(path, content)
            os.remove(path + "~")
            os.remove(swp)
        elif style == "gedit":
            tmp = os.path.join(folder, ".goutputstream-" + "".join(self.rng.choice("ABCDEFGH123") for _ in range(6)))
            write(tmp, content)
            os.replace(tmp, path)
        else:
            lock = os.path.join(folder, f".#{name}")
            os.symlink("user@host.1234:1700000000", lock)
            write(os.path.join(folder, f"#{name}#"), content)
            write(path, content)
            os.remove(os.path.join(folder, f"#{name}#"))
            os.remove(lock)
        self.expect("restart" if css else "swap")
        if css and self.app.log_text().count("restarting app") > self.restarts_before + 1:
            self.fail("one save restarted the app more than once")

    def step_crash(self):
        """The app dies (System.exit(3) on a key): the session waits, and the next save starts it
        again, with fresh state since nothing was saved for a restart."""
        path = os.path.join(self.app.src, "WidgetsApp.java")
        with open(path, encoding="utf-8") as f:
            text = f.read()
        crash = ("                        if (k.isChar('!')) {\n"
                 "                            System.exit(3);\n                        }\n")
        write(path, replace_region(text, "CHAOS-CRASH", crash, "                        "))
        self.expect("swap")
        self.begin()
        self.app.session.send("!")
        self.wait(lambda t: "app exited with code 3" in self.new_log(), "the app to exit with code 3", SWAP_TIMEOUT)
        self.app.session.pump(0.5)
        if BAD_SCREEN.search(self.app.text()):
            self.fail("stack trace or warning on the console after the crash")
        write(path, text)  # the crash code goes away again
        self.state = {"screen": "LIST", "count": 0, "sel": 0, "inp": "", "done": set()}
        self.window = "Task 001"
        self.wait(lambda t: self.app.runs_started() > self.runs, "the app to start again after a save", RESTART_TIMEOUT)
        self.wait(lambda t: self.screen_ok(t), "the app started again with fresh state", SWAP_TIMEOUT)
        self.check_log(("app exited with code 3",))
        self.check_alive()

    def step_css_error(self):
        """A stylesheet that doesn't parse, then fixed."""
        self.history[-1] += " broken"
        write(self.css_path(), self.css_text().replace(f"color: {self.css};", "color: ;; }} {{ @@"))
        self.wait(lambda t: "restarting app" in self.new_log() or "app exited with code" in self.new_log(),
                  "the restart for the broken stylesheet", RESTART_TIMEOUT)
        self.app.session.pump(1.5)
        self.history[-1] += " -> " + ("exited" if "app exited with code" in self.new_log() else "ran")
        self.begin_keep_log()
        self.css = self.rng.choice([c for c in CSS_COLORS if c != self.css])
        self.write_css()
        if "app exited with code" in self.new_log():
            # It failed before its UI started, so the state saved by the restart is still there.
            self.wait(lambda t: self.app.runs_started() > self.runs, "the app to start again", RESTART_TIMEOUT)
            self.wait(lambda t: self.screen_ok(t), "the fixed stylesheet on screen", SWAP_TIMEOUT)
            self.check_alive()
        else:
            self.expect("restart")

    def step_delete_referenced(self):
        """Deletes a class that is still used (a mistaken delete), then brings it back (undo)."""
        e = self.rng.choice([e for e in self.elems if e.kind == "extra"])
        path = os.path.join(self.app.src, f"Extra{e.n}.java")
        with open(path, encoding="utf-8") as f:
            content = f.read()
        os.remove(path)
        self.wait(lambda t: "compile error" in t and "compilation failed" in self.new_log(),
                  "the compile error for the missing class", SWAP_TIMEOUT)
        self.check_alive()
        write(path, content)
        self.wait(lambda t: "compile error" not in t, "the compile error to go away", SWAP_TIMEOUT)
        # The class file comes back with the bytes the JVM has; redefining it again is harmless.
        self.expect("none_or_swap", allowed_log=("compilation failed", "error:", f"Extra{e.n}", "^", "symbol"))

    def step_touch(self):
        os.utime(os.path.join(self.app.src, self.rng.choice([self.view, "Footer.java"])))
        self.expect("none")

    def step_same_content(self):
        """Saves a file with exactly the content it has (an editor's 'save' with no changes)."""
        path = os.path.join(self.app.src, self.view)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        write(path, text)
        self.expect("none")

    def step_css(self):
        self.css = self.rng.choice([c for c in CSS_COLORS if c != self.css])
        self.write_css()
        self.expect("restart")

    def choose(self):
        steps = {"keys": 30, "body": 12, "add": 10, "remove": 8, "compile_error": 4, "throw": 4,
                 "two_files": 4, "double_save": 4, "touch": 3, "same_content": 2, "type_during_swap": 4,
                 "burst": 2, "resize": 2}
        steps["editor_save"] = 4
        if self.mode == "widgets":
            steps["handler"] = 3
            steps["crash"] = 1
        else:
            steps["css_error"] = 2
        if self.mode == "toolkit":
            steps["css"] = 4
        if len(self.elems) >= MAX_ELEMENTS:
            steps["add"] = 0
        if len(self.elems) == 1:
            steps["remove"] = 0
        if any(e.kind == "extra" for e in self.elems):
            steps["rename_class"] = 3
            steps["delete_referenced"] = 2
        names = list(steps)
        return self.rng.choices(names, weights=[steps[k] for k in names])[0]

    # --- the run -----------------------------------------------------------------------------------

    def start(self):
        self.write_view()  # the generated form of the initial sources
        self.app.launch()
        self.app.wait(lambda t: "body=B0" in t and "ticks=" in t, "the app to start", START_TIMEOUT)
        self.log_offset = 0
        self.window = None
        self.gone = []
        self.wait(lambda t: self.screen_ok(t), "the initial screen", SWAP_TIMEOUT)
        self.check_log(())

    def run_step(self, i, name):
        self.history.append(f"{i}:{name}")
        self.counts[name] = self.counts.get(name, 0) + 1
        self.begin()
        start = time.monotonic()
        getattr(self, "step_" + name)()
        if self.verbose:
            print(f"  [{self.mode}] {self.history[-1]} ({time.monotonic() - start:.2f} s)", flush=True)

    def quit(self):
        if self.mode == "widgets":
            if self.state["screen"] == "FORM":
                self.app.session.send(F_KEYS["LIST"])
                self.app.session.pump(0.3)
            self.app.session.send("q")
        else:
            self.app.session.send("\x03")
        code = self.app.session.finish(60)
        if code != 0:
            raise Failed(f"quitting exited with {code}\n{self.app.text()}")
        if self.app.session.leftovers():
            raise Failed("processes left behind after quitting")
        left = subprocess.run(["pgrep", "-f", self.app.work], capture_output=True, text=True).stdout.split()
        if left:
            raise Failed(f"processes of the session still running: {left}")

    def memory(self, swaps):
        """Hot swaps only (body edits, lambdas and helpers added and removed), RSS sampled throughout."""
        for i in range(swaps):
            self.history.append(f"{i}:mem")
            self.begin()
            r = self.rng.random()
            lambdas = [e for e in self.elems if e.kind in ("lambda", "helper")]
            if r < 0.4 or (r < 0.7 and len(self.elems) >= MAX_ELEMENTS) or (r >= 0.7 and not lambdas):
                self.step_body()
            elif r < 0.7:
                e = Elem(self.rng.choice(["lambda", "helper"]), self.next_n())
                self.elems.insert(1, e)
                self.write_view()
                self.expect("swap")
            else:
                e = self.rng.choice(lambdas)
                self.elems.remove(e)
                self.gone.append(e.marker())
                self.write_view()
                self.expect("swap")
            if i % 50 == 0 or i == swaps - 1:
                heap, meta, classes = jvm_memory(self.app.pids()[-1]) or (None, None, None)
                self.jvm.append((i, heap, meta, classes))
                print(f"  [{self.mode}] after {i + 1} swaps: rss {self.rss[-1][2] // 1024} MB; after a full GC: "
                      f"heap {heap} MB, metaspace {meta} MB, classes {classes}", flush=True)


def shown(marker, text):
    """Whether `marker` is on screen as a whole word: mth=M5 is not shown by mth=M51."""
    return re.search(re.escape(marker) + r"(?![\w-])", text) is not None


def replace_region(text, name, content, indent, comment=("// ", "")):
    begin = f"{indent}{comment[0]}{name}-BEGIN{comment[1]}\n"
    end = f"{indent}{comment[0]}{name}-END{comment[1]}"
    a, b = text.index(begin) + len(begin), text.index(end)
    return text[:a] + content + text[b:]


def write(path, text):
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def summarize_rss(rss):
    if not rss:
        return "no samples"
    by_pid = {}
    for step, pid, kb in rss:
        by_pid.setdefault(pid, []).append(kb)
    longest = max(by_pid.values(), key=len)
    return (f"{len(rss)} samples over {len(by_pid)} run(s); longest run: {len(longest)} swaps, "
            f"first={longest[0] // 1024} MB min={min(longest) // 1024} MB max={max(longest) // 1024} MB "
            f"last={longest[-1] // 1024} MB")


def run_mode(mode, args):
    seed = args.seed if mode == "widgets" else args.seed + 1000
    print(f"=== {mode}: seed {seed}, {args.memory or args.steps} {'memory ' if args.memory else ''}steps", flush=True)
    chaos = Chaos(mode, seed, args.verbose)
    started = time.monotonic()
    try:
        chaos.start()
        if args.memory:
            chaos.memory(args.memory)
        else:
            for i in range(args.steps):
                chaos.run_step(i, chaos.choose())
        chaos.history.append("quit")
        chaos.quit()
    except Failed as e:
        print(f"FAIL {mode} (seed {seed}) at step {chaos.history[-1] if chaos.history else 'start'}")
        print("history: " + " | ".join(chaos.history[-15:]))
        print(e)
        return False
    finally:
        chaos.app.close()
    took = time.monotonic() - started
    print(f"PASS {mode}: {len(chaos.history) - 1} steps in {took:.0f} s; "
          + ", ".join(f"{k}={v}" for k, v in sorted(chaos.counts.items())))
    print(f"     rss after hot swaps: {summarize_rss(chaos.rss)}", flush=True)
    if args.memory and len(chaos.rss) > 50:
        kbs = [kb for _, _, kb in chaos.rss]
        tenth = len(kbs) // 10
        early, late = max(kbs[tenth: 2 * tenth]), max(kbs[-tenth:])
        print(f"     rss max in the 2nd tenth {early // 1024} MB, in the last tenth {late // 1024} MB")
    return True


def main():
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[1], formatter_class=argparse.RawTextHelpFormatter)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--steps", type=int, default=40, help="steps per mode (default 40)")
    p.add_argument("--mode", choices=["widgets", "toolkit", "both"], default="both")
    p.add_argument("--memory", type=int, default=0, help="run N hot swaps only and report memory")
    p.add_argument("-v", "--verbose", action="store_true", help="print every step")
    args = p.parse_args()
    modes = ["widgets", "toolkit"] if args.mode == "both" else [args.mode]
    ok = all([run_mode(m, args) for m in modes])
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
