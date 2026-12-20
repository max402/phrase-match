#!/usr/bin/env python3
"""Lint every workflow file with one named outcome per file (#208).

Usage (repository root):

    python3 .github/scripts/lint-workflows.py <verified-actionlint-path> <repository-root>

Enumerates the regular ``.yml`` and ``.yaml`` files under ``.github/workflows``
in sorted repository-relative order, runs the verified actionlint executable
separately for each file, retains its diagnostics, measures the elapsed
milliseconds, and prints exactly one node-spec-style outcome line per file:

    ✔ actionlint .github/workflows/ci.yml (200.0ms)
    ✖ actionlint .github/workflows/ci.yml (200.0ms)

A finding does not stop the run: the remaining files are still checked, and
the aggregate exit is nonzero when any file produced findings, an execution
error, or when the inventory is empty.
"""

import pathlib
import subprocess
import sys
import time


def _workflow_files(root: pathlib.Path):
    """The regular .yml/.yaml workflow files, in repository-relative order."""
    workflows = root / ".github" / "workflows"
    if not workflows.is_dir():
        return []
    files = [
        path
        for path in workflows.iterdir()
        if path.suffix in (".yml", ".yaml") and path.is_file() and not path.is_symlink()
    ]
    return sorted(files, key=lambda path: path.relative_to(root).as_posix())


def _print_outcome(mark: str, relative: str, elapsed_ms: float) -> None:
    print("%s actionlint %s (%.1fms)" % (mark, relative, elapsed_ms))


def lint_workflows(executable: pathlib.Path, root: pathlib.Path) -> int:
    files = _workflow_files(root)
    if not files:
        print(
            "error: no .yml/.yaml workflow files found under %s" % (root / ".github" / "workflows"),
            file=sys.stderr,
        )
        return 1

    findings = 0
    for path in files:
        relative = path.relative_to(root).as_posix()
        started = time.monotonic()
        try:
            completed = subprocess.run(
                [str(executable), relative],
                cwd=str(root),
                capture_output=True,
                text=True,
            )
        except OSError as error:
            _print_outcome("✖", relative, (time.monotonic() - started) * 1000.0)
            print("    could not run %s: %s" % (executable, error))
            findings += 1
            continue
        elapsed_ms = (time.monotonic() - started) * 1000.0
        if completed.returncode == 0:
            _print_outcome("✔", relative, elapsed_ms)
            continue
        _print_outcome("✖", relative, elapsed_ms)
        diagnostics = "\n".join(filter(None, (completed.stdout.strip(), completed.stderr.strip())))
        if diagnostics:
            for line in diagnostics.splitlines():
                print("    %s" % line)
        findings += 1
    return 1 if findings else 0


def main(argv) -> int:
    if len(argv) != 3:
        print(
            "usage: %s <verified-actionlint-path> <repository-root>" % pathlib.Path(argv[0]).name,
            file=sys.stderr,
        )
        return 1
    return lint_workflows(pathlib.Path(argv[1]), pathlib.Path(argv[2]))


if __name__ == "__main__":
    sys.exit(main(sys.argv))
