#!/usr/bin/env python3
"""
Runs every terminal test, one after the other, and prints a summary. Exits with 1 if any failed.

    pip install pyte
    mvn install                        # the examples use the installed plugin
    python3 tools/run_tty_tests.py     # or name some: smoke state

Each test runs in its own Python process, with the same interpreter and environment.
"""
import os, subprocess, sys, time

TOOLS = os.path.dirname(os.path.abspath(__file__))
TESTS = {
    "smoke": ["tty_smoke_test.py"],
    "state": ["tty_state_test.py"],
    "gradle": ["tty_gradle_test.py"],  # skipped without Gradle: set GRADLE, or put gradle on the PATH
}


def main():
    names = sys.argv[1:] or list(TESTS)
    unknown = [n for n in names if n not in TESTS]
    if unknown:
        sys.exit(f"unknown test(s) {unknown}; choose from {list(TESTS)}")
    results = []
    for name in names:
        script, *args = TESTS[name]
        print(f"=== {name}: {script} {' '.join(args)}".rstrip(), flush=True)
        start = time.monotonic()
        code = subprocess.run([sys.executable, "-B", os.path.join(TOOLS, script), *args]).returncode
        results.append((name, code, time.monotonic() - start))
    print("=== summary")
    for name, code, took in results:
        print(f"{'PASS' if code == 0 else 'FAIL'} {name} ({took:.0f} s)")
    sys.exit(0 if all(code == 0 for _, code, _ in results) else 1)


if __name__ == "__main__":
    main()
