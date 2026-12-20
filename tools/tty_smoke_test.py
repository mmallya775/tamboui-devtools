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
import fcntl, os, pty, re, select, shutil, signal, struct, sys, tempfile, termios, time

try:
    import pyte
except ImportError:
    sys.exit("pyte is required: pip install pyte")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
COLS, ROWS = 100, 30


class Session:
    def __init__(self, app_dir):
        self.screen = pyte.Screen(COLS, ROWS)
        self.stream = pyte.ByteStream(self.screen)
        self.raw = bytearray()
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            os.chdir(app_dir)
            os.environ["TERM"] = "xterm-256color"
            os.execvp("mvn", ["mvn", "-q", "tamboui-dev:run"])
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))

    def pump(self, seconds=0.1):
        """Reads output for `seconds`; returns False once the process has closed the terminal."""
        end = time.time() + seconds
        while time.time() < end:
            ready, _, _ = select.select([self.fd], [], [], max(0, end - time.time()))
            if not ready:
                continue
            try:
                data = os.read(self.fd, 65536)
            except OSError:
                return False
            if not data:
                return False
            self.raw.extend(data)
            self.stream.feed(data)
        return True

    def text(self):
        return "\n".join(self.screen.display)

    def wait_for(self, pattern, timeout=30):
        end = time.time() + timeout
        while time.time() < end:
            if not self.pump(0.2):
                break
            if re.search(pattern, self.text()):
                return True
        print(self.text())
        return False

    def send(self, keys):
        os.write(self.fd, keys.encode())

    def finish(self):
        while self.pump(0.2):
            pass
        _, status = os.waitpid(self.pid, 0)
        return os.waitstatus_to_exitcode(status)

    def kill(self):
        try:
            os.kill(self.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


def main():
    work = tempfile.mkdtemp(prefix="tamboui-dev-smoke-")
    app = os.path.join(work, "counter-app")
    shutil.copytree(os.path.join(ROOT, "examples", "counter-app"), app,
                    ignore=shutil.ignore_patterns("target", "build", ".gradle"))
    src = os.path.join(app, "src", "main", "java", "com", "example", "counter")

    def edit(name, old, new):
        path = os.path.join(src, name)
        text = open(path).read()
        assert old in text, f"{old!r} not found in {name}"
        with open(path, "w") as f:
            f.write(text.replace(old, new))

    session = Session(app)
    failures = 0

    def check(name, ok):
        nonlocal failures
        print(("PASS " if ok else "FAIL ") + name, flush=True)
        if not ok:
            failures += 1
            session.kill()
            sys.exit(1)

    try:
        check("app renders", session.wait_for(r"Count: 0", 120))
        for _ in range(3):
            session.send("+")
            session.pump(0.15)
        check("keys reach the app", session.wait_for(r"Count: 3"))

        edit("View.java", '"Counter"', '"Clicks"')
        check("method body edit is hot-swapped", session.wait_for(r"Clicks"))
        check("state kept by hot swap", "Count: 3" in session.text())
        check("reload badge shown", "reloaded" in session.text())

        edit("View.java", "int percent = ", "int percent = oops + ")
        check("compile error badge shown", session.wait_for(r"compile error: View\.java"))
        edit("View.java", "int percent = oops + ", "int percent = ")
        check("badge cleared after fix", session.wait_for(r"^(?![\s\S]*compile error)[\s\S]*Count: 3"))

        edit("CounterState.java", "    int count() {",
             "    private int extra;\n\n    int extra() {\n        return extra;\n    }\n\n    int count() {")
        edit("View.java", '"Count: " + state.count()', '"Count: " + state.count() + " extra: " + state.extra()')
        check("structural change restarts with DevState restored", session.wait_for(r"Count: 3 extra: 0", 60))

        # Without DevState, the agent restores the app's objects by itself.
        edit("CounterApp.java", 'DevState.retain("counter", CounterState::new)', "new CounterState()")
        edit("CounterState.java", "    private int extra;", "    private int extra;\n    private int more;")
        edit("View.java", '" extra: " + state.extra()', '" extra: " + state.extra() + " more"')
        check("restart without DevState", session.wait_for(r"extra: 0 more", 60))
        session.send("r++")
        check("keys reach the restarted app", session.wait_for(r"Count: 2 extra: 0 more"))
        edit("CounterState.java", "    private int more;", "    private int more;\n    private int evenMore;")
        edit("View.java", '" more"', '" more2"')
        check("structural change restarts with state restored automatically",
              session.wait_for(r"Count: 2 extra: 0 more2", 60))

        session.send("q")
        check("quitting ends the session with exit 0", session.finish() == 0)
        check("terminal restored (alternate screen left)", b"\x1b[?1049l" in session.raw[-4000:])
    finally:
        session.kill()
        shutil.rmtree(work, ignore_errors=True)
    print("all checks passed" if failures == 0 else f"{failures} check(s) failed")


if __name__ == "__main__":
    main()
