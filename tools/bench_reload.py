#!/usr/bin/env python3
"""
Measures reload latency in a real terminal: the time from saving a file to the change being on
screen, for a hot swap and for a restart, on a temporary copy of examples/counter-app.

    pip install pyte
    mvn install                        # the example uses the installed plugin
    python3 tools/bench_reload.py [-n 10] [--poll-ms 10] [-D<property>=<value> ...] [hotswap|restart ...]

Prints one line per kind, in a stable format meant for comparing runs (before/after a change):

    hotswap n=10 median_ms=95 min_ms=88 max_ms=120
    restart n=10 median_ms=460 min_ms=430 max_ms=520

-D options go to Maven, to compare settings: -Dtamboui.standby=false.
The screen is polled every --poll-ms, so results are accurate to about that much. One warm-up
round of each kind runs first and isn't counted. Exits with 1 if a reload never showed up.
"""
import argparse, os, random, statistics, sys, time

sys.dont_write_bytecode = True  # no __pycache__ in tools/
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ttylib
from ttylib import START_TIMEOUT, App, Failed

SETTLE = 0.5  # pause between rounds, so the debounce, badge and repaint of the last one are over
# Plus a random part. TamboUI's input thread sits in 100 ms terminal reads, and the app can only exit
# once the current one ends. With a fixed pause every round would hit the same point of that cycle
# and the restart times would be all short or all long instead of their real average.
JITTER = 0.1


def timed(app, edit, expected, timeout):
    """Applies `edit`, then returns the seconds until `expected` is on screen."""
    start = time.monotonic()
    edit()
    app.wait(lambda t: expected in t, repr(expected), timeout)
    took = time.monotonic() - start
    app.session.pump(SETTLE + random.uniform(0, JITTER))
    return took


def bench_hotswap(app, rounds):
    title = ['"Counter"']

    def round_(i):
        new = f'"Swap {i}"'
        old, title[0] = title[0], new
        return timed(app, lambda: app.edit("View.java", old, new), new.strip('"'), 15)

    return [round_(i) for i in range(rounds)]


def bench_restart(app, rounds):
    # A new static field is a structural change: the app restarts. The new title shows only once
    # the new run has drawn its first frame.
    title = ['"Hello"']

    def round_(i):
        new = f'"Restart {i}"'
        old, title[0] = title[0], new
        edit = [(old, new), ("    private View() {}", f"    static int bench{i};\n\n    private View() {{}}")]
        return timed(app, lambda: app.edit("View.java", edit), new.strip('"'), 60)

    return [round_(i) for i in range(rounds)]


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("-n", type=int, default=10, help="measured rounds per kind (default 10)")
    parser.add_argument("--poll-ms", type=int, default=10, help="screen polling interval (default 10)")
    parser.add_argument("-D", dest="props", action="append", default=[], metavar="PROPERTY=VALUE",
                        help="Maven property for the session, e.g. -Dtamboui.standby=false")
    parser.add_argument("kinds", nargs="*", choices=["hotswap", "restart"], default=["hotswap", "restart"])
    args = parser.parse_args()
    ttylib.POLL = args.poll_ms / 1000

    benches = {"hotswap": bench_hotswap, "restart": bench_restart}
    app = App("counter-app", "com.example.counter", [f"-D{p}" for p in args.props])
    try:
        app.wait_re(r"Count: 0", START_TIMEOUT, "the app to render")
        app.session.pump(1.0)  # let startup finish (state restore, first repaint)
        results = {}
        for kind in args.kinds:
            results[kind] = benches[kind](app, args.n + 1)[1:]  # first round is the warm-up
        settings = "".join(f", -D{p}" for p in args.props)
        print(f"# counter-app, polling every {args.poll_ms} ms, {args.n} rounds after 1 warm-up{settings}")
        for kind, times in results.items():
            ms = [round(t * 1000) for t in times]
            print(f"{kind} n={len(ms)} median_ms={round(statistics.median(ms))} min_ms={min(ms)} max_ms={max(ms)}")
    except Failed as e:
        print(f"FAIL {e}")
        sys.exit(1)
    finally:
        app.close()


if __name__ == "__main__":
    main()
