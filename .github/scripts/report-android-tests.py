#!/usr/bin/env python3
"""Report the individual results of the two fresh Android JUnit XML report
directories (#89).

Usage (repository root):

    python3 .github/scripts/report-android-tests.py \
        android/app/build/test-results/testDebugUnitTest \
        android/app/build/outputs/androidTest-results/connected

Reads the JVM unit-test report directory and the instrumentation report
directory separately with xml.etree.ElementTree, prints one outcome line per
``<testcase>`` element carrying its class and method, and summarises each
directory:

    Test Case '-[dev.phrasematch.android.BootstrapTest applicationIdMatchesBuildType]' passed.

Execution is counted from ``<testcase>`` elements only; a suite header's
``tests=`` attribute is never trusted (it also counts skipped cases and can
claim a test that no testcase element supports). A testcase carries a
``<failure>`` or ``<error>`` child when it failed or errored and a
``<skipped>`` child when it was skipped; anything else is a passed case.

Each directory is rejected — reported on stderr and failed — when it is
missing, when any XML in it is malformed, when it holds no XML at all, when
it holds no executed case (an all-skipped suite counts as zero), or when any
case failed or errored.

Exit status: 0 only when both directories contain passing executed cases and
neither contains a failed or erroneous case; 1 otherwise.
"""

import pathlib
import sys
import xml.etree.ElementTree as ET

# The report directories the test driver (android/scripts/test.sh) refreshes
# before each run, relative to the repository root.
DEFAULT_UNIT_DIR = "android/app/build/test-results/testDebugUnitTest"
DEFAULT_CONNECTED_DIR = "android/app/build/outputs/androidTest-results/connected"


class _ReportInvalid(Exception):
    """A report directory failed validation; the message is reported as-is."""


def _outcome_of(case) -> str:
    """The outcome of one <testcase> element from its children, never from
    any suite header count."""
    if case.find("failure") is not None:
        return "failed"
    if case.find("error") is not None:
        return "errored"
    if case.find("skipped") is not None:
        return "skipped"
    return "passed"


def _read_directory(directory: pathlib.Path, label: str):
    """Validate one report directory and return (executed, passed, failed,
    errored, skipped) counted from its <testcase> elements.

    Raises _ReportInvalid for a missing directory, malformed XML, no XML, or
    no executed case. Prints one outcome line per testcase. A malformed file
    does not abort the scan: every remaining XML file is still parsed and its
    cases reported, and the parse errors are surfaced together after the
    directory has been read.
    """
    if not directory.is_dir():
        raise _ReportInvalid("%s: report directory %s does not exist" % (label, directory))

    reports = sorted(p for p in directory.rglob("*.xml") if p.is_file())
    if not reports:
        raise _ReportInvalid("%s: no JUnit XML reports under %s" % (label, directory))

    executed = passed = failed = errored = skipped = 0
    parse_errors = []
    for report in reports:
        try:
            root = ET.parse(report).getroot()
        except (ET.ParseError, ValueError) as error:
            # An interrupted run can leave one truncated report ahead of
            # complete ones; the remaining files must still be reported.
            parse_errors.append("%s: malformed JUnit XML in %s: %s" % (label, report, error))
            continue
        # Gradle's reports also carry <properties>, <system-out> and
        # <system-err> bookkeeping; those hold no test case, so only
        # <testcase> elements are collected.
        for case in root.iter("testcase"):
            classname = case.get("classname") or ""
            name = case.get("name") or ""
            if not classname or not name:
                raise _ReportInvalid(
                    "%s: testcase in %s carries no classname or no name" % (label, report))
            outcome = _outcome_of(case)
            print("Test Case '-[%s %s]' %s." % (classname, name, outcome))
            if outcome == "skipped":
                skipped += 1
            else:
                executed += 1
                if outcome == "failed":
                    failed += 1
                elif outcome == "errored":
                    errored += 1
                else:
                    passed += 1

    if parse_errors:
        raise _ReportInvalid("; ".join(parse_errors))

    print("%s: executed %d case(s): %d passed, %d failed, %d errored, %d skipped"
          % (label, executed, passed, failed, errored, skipped))
    if executed == 0:
        raise _ReportInvalid(
            "%s: no executed case in the reports under %s (a suite header count "
            "is not an execution)" % (label, directory))
    return executed, passed, failed, errored, skipped


def report_results(unit_dir, connected_dir) -> int:
    """Report both fresh Android report directories.

    Returns 0 only when both directories contain passing executed cases and
    neither contains a failed or erroneous case.
    """
    # Both directories are read and reported even when one is invalid, so a
    # Gradle failure still leaves every available result in the log.
    problems = []
    for directory, label in ((pathlib.Path(unit_dir), "JVM unit tests"),
                             (pathlib.Path(connected_dir), "instrumentation tests")):
        try:
            _executed, _passed, failed, errored, _skipped = _read_directory(directory, label)
            if failed or errored:
                problems.append("%s: %d failed, %d errored" % (label, failed, errored))
        except _ReportInvalid as invalid:
            problems.append(str(invalid))
    for problem in problems:
        print("error: %s" % problem, file=sys.stderr)
    return 1 if problems else 0


def main(argv) -> int:
    unit_dir = argv[1] if len(argv) > 1 else DEFAULT_UNIT_DIR
    connected_dir = argv[2] if len(argv) > 2 else DEFAULT_CONNECTED_DIR
    return report_results(unit_dir, connected_dir)


if __name__ == "__main__":
    sys.exit(main(sys.argv))