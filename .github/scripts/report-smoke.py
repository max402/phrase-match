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
    checks = [check for line in lines for check in json.loads(line)["checks"]]
    for check in checks:
        print("%s smoke %s (0ms)" % ("✔" if check["outcome"] == "pass" else "✖", check["name"]))
    failed = [check for check in checks if check["outcome"] != "pass"]
    print("%d passed, %d failed" % (len(checks) - len(failed), len(failed)))
    if not checks:
        print("::error::the smoke log records no checks")
    return 1 if failed or not checks else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
