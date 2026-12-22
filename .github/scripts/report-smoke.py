#!/usr/bin/env python3
"""Print one named outcome per smoke check from a captured `poc-smoke.sh` log."""
import json
import sys

MARKER = "poc-smoke-evidence:"


def main(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as log:
            lines = [line.split(MARKER, 1)[1] for line in log if MARKER in line]
    except OSError as error:
        print("::error::no smoke log: %s" % error)
        return 1
    # One evidence record per phase, in order. The two phases both start with a
    # "health-ok" check, so the second record's is labelled after the restart to
    # keep every printed case name distinct.
    checks = []
    for index, line in enumerate(lines):
        for check in json.loads(line)["checks"]:
            name = check["name"]
            if index == 1 and name == "health-ok":
                name = "health-ok-after-restart"
            checks.append((name, check["outcome"]))
    for name, outcome in checks:
        print("%s smoke %s (0ms)" % ("✔" if outcome == "pass" else "✖", name))
    failed = [(name, outcome) for name, outcome in checks if outcome != "pass"]
    print("%d passed, %d failed" % (len(checks) - len(failed), len(failed)))
    if not checks:
        print("::error::the smoke log records no checks")
    return 1 if failed or not checks else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
