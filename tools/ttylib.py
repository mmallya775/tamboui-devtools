"""
Shared helpers for the terminal tests and the reload benchmark: a dev session of one example in a
pseudo-terminal, read through the pyte terminal emulator (Linux/macOS).

Every session runs `mvn -q tamboui-dev:run` on a temporary copy of an example, so the tests never
touch the examples themselves. `mvn install` must have run first: the examples use the installed
plugin. MAVEN_ARGS and the rest of the environment are passed on to Maven.

Set KEEP_WORK=1 to keep the temporary copy (with its target/tamboui-dev/dev.log) for debugging.
"""
import fcntl, os, pty, re, select, shutil, signal, struct, sys, tempfile, termios, time


try:
    import pyte
except ImportError:
    sys.exit("pyte is required: pip install pyte")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
COLS, ROWS = 100, 30
POLL = 0.02  # screen polling interval in seconds
START_TIMEOUT = 120  # first start: Maven resolves and compiles


class Failed(Exception):
    """A check failed; the message's first line says what, the rest shows the screen."""


class Session:
    """`mvn tamboui-dev:run` (or `command`, an argument list) in `app_dir`, attached to a
    pseudo-terminal."""

    def __init__(self, app_dir, maven_args=(), command=None):
        self.screen = pyte.Screen(COLS, ROWS)
        self.stream = pyte.ByteStream(self.screen)
        self.raw = bytearray()
        self.exit_code = None
        # pty.fork() makes the child a session and process-group leader. Maven, the supervisor and
        # the app JVM all stay in that group, so kill() can stop all of them at once.
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            try:
                os.chdir(app_dir)
                os.environ["TERM"] = "xterm-256color"
                argv = command or ["mvn", "-q", *maven_args, "tamboui-dev:run"]
                os.execvp(argv[0], argv)
            finally:
                os._exit(127)
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))

    def pump(self, seconds=0.1):
        """Reads output for `seconds`; returns False once the process has closed the terminal."""
        end = time.monotonic() + seconds
        while True:
            left = end - time.monotonic()
            ready, _, _ = select.select([self.fd], [], [], max(0.0, left))
            if ready:
                try:
                    data = os.read(self.fd, 65536)
                except OSError:  # EIO: every process holding the terminal is gone
                    return False
                if not data:
                    return False
                self.raw.extend(data)
                self.stream.feed(data)
            elif left <= 0:
                return True

    def text(self):
        return "\n".join(self.screen.display)

    def send(self, keys):
        os.write(self.fd, keys.encode())

    def resize(self, rows, cols):
        """Resizes the terminal, as a user dragging the window would (the app gets SIGWINCH)."""
        self.screen.resize(rows, cols)
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))

    def finish(self, timeout=30):
        """Waits until the session ends by itself; returns its exit code, or None after `timeout`."""
        end = time.monotonic() + timeout
        while time.monotonic() < end and self.pump(0.2):
            pass
        while time.monotonic() < end:
            pid, status = os.waitpid(self.pid, os.WNOHANG)
            if pid:
                self.exit_code = os.waitstatus_to_exitcode(status)
                return self.exit_code
            time.sleep(POLL)
        return None

    def leftovers(self):
        """Whether any process of the session (Maven, the app JVM) is still alive."""
        try:
            os.killpg(self.pid, 0)
            return True
        except (ProcessLookupError, PermissionError):
            return False

    def kill(self):
        """Stops Maven and the app JVM, and reaps Maven."""
        try:
            os.killpg(self.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        if self.exit_code is None:
            try:
                os.waitpid(self.pid, 0)
            except ChildProcessError:
                pass
        try:
            os.close(self.fd)
        except OSError:
            pass


class App:
    """A dev session on a temporary copy of `examples/<example>`; `package` locates its sources.
    `prepare(app_dir)`, if given, runs before the session starts. `command` (an argument list, or
    a function returning one after `prepare`) replaces Maven; `build_dir` is where its build puts
    the session directory."""

    def __init__(self, example, package, maven_args=(), command=None, prepare=None, build_dir="target"):
        self.work = tempfile.mkdtemp(prefix=f"tamboui-dev-{example}-")
        self.dir = os.path.join(self.work, example)
        shutil.copytree(os.path.join(ROOT, "examples", example), self.dir,
                        ignore=shutil.ignore_patterns("target", "build", ".gradle"))
        self.src = os.path.join(self.dir, "src", "main", "java", *package.split("."))
        self.log = os.path.join(self.dir, build_dir, "tamboui-dev", "dev.log")
        if prepare:
            try:
                prepare(self.dir)
            except BaseException:
                shutil.rmtree(self.work, ignore_errors=True)
                raise
        self.session = Session(self.dir, maven_args, command() if callable(command) else command)

    def close(self):
        self.session.kill()
        if os.environ.get("KEEP_WORK"):
            print(f"kept {self.work}")
        else:
            shutil.rmtree(self.work, ignore_errors=True)

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()

    # --- screen -------------------------------------------------------------------------------

    def text(self):
        return self.session.text()

    def wait(self, predicate, what, timeout=15):
        """Polls the screen every POLL seconds until predicate(screen text) holds."""
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if not self.session.pump(POLL):
                break
            try:
                if predicate(self.text()):
                    return
            except Failed:
                pass  # e.g. a cell not drawn yet
        raise Failed(f"timed out waiting for {what}\n{self.text()}")

    def wait_re(self, pattern, timeout=15, what=None):
        self.wait(lambda t: re.search(pattern, t), what or repr(pattern), timeout)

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

    def swaps(self):
        return self.log_text().count("hot-swapped")

    def wait_restarted(self, runs_before, predicate, what):
        """Waits until a new run has taken over the terminal, then until predicate(screen) holds
        and the state restore is logged. Until then the screen still shows the old run's frame."""
        self.wait(lambda t: self.runs_started() > runs_before, "the new run to take over the terminal", 60)
        self.wait(lambda t: predicate(t) and self.state_restored(), what)

    # --- edits --------------------------------------------------------------------------------

    def edit(self, name, old, new=None, root=None):
        """Replaces `old` by `new` in one write; `old` may be a list of (old, new) pairs. `name` is
        relative to the Java package directory, or to `root` (relative to the app) if given."""
        path = os.path.join(self.src if root is None else os.path.join(self.dir, root), name)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for o, n in old if isinstance(old, list) else [(old, new)]:
            if o not in text:
                raise Failed(f"{o!r} not found in {name}")
            text = text.replace(o, n, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)

    def swap(self, name, old, new, shows, timeout=15):
        """Edits a file and waits until the swap is logged and `shows(screen)` holds; returns the
        time from the save to the screen in seconds."""
        before = self.swaps()
        start = time.monotonic()
        self.edit(name, old, new)
        self.wait(lambda t: self.swaps() > before and shows(t), f"hot swap of {name}: {old!r} -> {new!r}", timeout)
        return time.monotonic() - start


class Checks:
    """Prints PASS/FAIL lines and counts failures."""

    def __init__(self):
        self.failures = 0

    def __call__(self, name, ok, detail=""):
        print(("PASS " if ok else "FAIL ") + name + (f"\n     {detail}" if detail and not ok else ""), flush=True)
        if not ok:
            self.failures += 1
        return ok


def run_suites(suites, argv):
    """Runs the named suites (all when argv is empty), each a function taking a Checks; a Failed
    escaping a suite counts as one failure. Exits with 1 if anything failed."""
    names = argv or list(suites)
    unknown = [n for n in names if n not in suites]
    if unknown:
        sys.exit(f"unknown test(s) {unknown}; choose from {list(suites)}")
    check = Checks()
    for name in names:
        try:
            suites[name](check)
        except Failed as e:
            lines = str(e).splitlines() or [""]
            check(f"{name}: {lines[0]}", False, "\n".join(lines[1:]))
    print("all checks passed" if check.failures == 0 else f"{check.failures} check(s) failed")
    sys.exit(1 if check.failures else 0)
