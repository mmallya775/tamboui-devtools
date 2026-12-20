#!/usr/bin/env python3
"""
Runs DevTools, as built against the TamboUI version in the pom, with other TamboUI versions: the
case of an app that uses another TamboUI release than the one DevTools was compiled with.

    mvn install                                     # builds DevTools once, as released
    python3 tools/compat_matrix.py                  # unit tests against every listed version
    python3 tools/compat_matrix.py --tty 0.6.0      # plus every terminal test, for 0.6.0 only

For each version the unit tests run again without recompiling (`surefire:test` with
-Dtamboui.version), so DevTools' classes are the ones linked against the pom's version. With --tty
the terminal tests run the examples on that version too (pyte needed). Exits with 1 if any failed.
A version with a different API may break the examples' own code or the tests' stand-in backend
(0.1.0 has no DiffResult); that is a failure of the example or the test, so read the output.
"""
import os, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.path.join(ROOT, "tools")
# Released versions on Maven Central the matrix covers by default (0.1.0 lacks APIs the tests use).
VERSIONS = ["0.2.0", "0.3.0", "0.4.0", "0.5.0", "0.6.0", "0.7.0"]


def run(name, command, env):
    print(f"=== {name}: {' '.join(command)}", flush=True)
    return subprocess.run(command, cwd=ROOT, env=env).returncode == 0


def main():
    args = sys.argv[1:]
    tty = "--tty" in args
    versions = [a for a in args if a != "--tty"] or VERSIONS
    results = []
    for version in versions:
        env = dict(os.environ)
        env["MAVEN_ARGS"] = (env.get("MAVEN_ARGS", "") + f" -Dtamboui.version={version}").strip()
        ok = run(f"{version} unit tests", ["mvn", "-q", "surefire:test", "-pl", "tamboui-devtools"], env)
        results.append((f"{version} unit tests", ok))
        if tty:
            ok = run(f"{version} terminal tests", [sys.executable, "-B", os.path.join(TOOLS, "run_tty_tests.py")], env)
            results.append((f"{version} terminal tests", ok))
    print("=== summary")
    for name, ok in results:
        print(f"{'PASS' if ok else 'FAIL'} {name}")
    sys.exit(0 if all(ok for _, ok in results) else 1)


if __name__ == "__main__":
    main()
