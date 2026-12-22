#!/usr/bin/env python3
"""Offline tests for .github/scripts/report-ios-tests.py (#74).

Run from the repository root:

    python3 -m unittest discover -s .github/scripts -p test_report_ios_tests.py -v

Each case feeds a synthetic xcresulttool ``test-results tests`` document —
one unit bundle and one UI bundle, each holding one Test Case whose
``nodeIdentifier`` carries the source suite and method identifiers — into
the real reporter and asserts on the printed XCTest-format case lines and
the exit status. No Xcode, no result bundle, no network.

The reporter module's filename carries a hyphen, so it cannot be imported
by name; it is loaded from its path with importlib.
"""

import contextlib
import importlib.util
import io
import os
import tempfile
import unittest

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPORTER = os.path.join(SCRIPT_DIR, "report-ios-tests.py")

_spec = importlib.util.spec_from_file_location("report_ios_tests", REPORTER)
report_ios_tests = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(report_ios_tests)

UNIT_TARGET = "PhraseMatchTests"
UI_TARGET = "PhraseMatchUITests"
UNIT_CASE = ("SQLiteCardStoreTests", "reopeningPreservesCachedCardAndSubmissionOrder")
UI_CASE = ("BootstrapUITests", "testLaunchExposesLookupInput")


def _case(suite, method, result="Passed"):
    return {
        "nodeType": "Test Case",
        "name": method,
        "nodeIdentifier": "%s/%s()" % (suite, method),
        "result": result,
        "durationInSeconds": 0.044,
    }


def _bundle(target, case):
    return {
        "nodeType": "UI test bundle" if target == UI_TARGET else "Unit test bundle",
        "name": target,
        "children": [case],
    }


def _document(unit_result="Passed", ui_result="Passed"):
    """A two-target document: one passing case in each bundle."""
    return {"testNodes": [
        _bundle(UNIT_TARGET, _case(*UNIT_CASE, result=unit_result)),
        _bundle(UI_TARGET, _case(*UI_CASE, result=ui_result)),
    ]}


def _run_report(document, targets=(UNIT_TARGET, UI_TARGET)):
    """Call report_tests on ``document``; return (status, stdout, stderr)."""
    stdout, stderr = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        status = report_ios_tests.report_tests(document, targets)
    return status, stdout.getvalue(), stderr.getvalue()


class IOSResultsTest(unittest.TestCase):
    def test_reports_each_source_case(self):
        status, stdout, stderr = _run_report(_document())
        self.assertEqual(status, 0, stderr)
        # Exactly two case lines, each carrying its bundle (target), suite
        # and method source identifiers and the passed outcome — never the
        # Swift Testing display labels.
        self.assertEqual(
            [line for line in stdout.splitlines() if line.startswith("Test Case ")],
            [
                "Test Case '-[PhraseMatchTests.SQLiteCardStoreTests "
                "reopeningPreservesCachedCardAndSubmissionOrder]' passed "
                "(0.044 seconds).",
                "Test Case '-[PhraseMatchUITests.BootstrapUITests "
                "testLaunchExposesLookupInput]' passed (0.044 seconds).",
            ],
        )

    def test_rejects_empty_or_skipped_target(self):
        nodes = _document()["testNodes"]
        for scenario, document in (
            # Absent unit target: only the UI bundle is present.
            ("absent unit target", {"testNodes": [nodes[1]]}),
            # Absent UI target: only the unit bundle is present.
            ("absent UI target", {"testNodes": [nodes[0]]}),
            # Skipped-only UI target: a skipped case is never an executed
            # case, so the UI target ends up with zero executed cases.
            ("skipped-only UI target", _document(ui_result="Skipped")),
        ):
            with self.subTest(scenario):
                status, _, stderr = _run_report(document)
                self.assertEqual(status, 1, stderr)

    def test_rejects_failed_case_or_missing_bundle(self):
        with self.subTest("failed UI case"):
            status, _, stderr = _run_report(_document(ui_result="Failed"))
            self.assertEqual(status, 1, stderr)
        with self.subTest("missing bundle"):
            with tempfile.TemporaryDirectory() as temp_dir:
                missing = os.path.join(temp_dir, "absent.xcresult")
                stdout, stderr = io.StringIO(), io.StringIO()
                with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                    status = report_ios_tests.main(
                        ["report-ios-tests.py", missing, UNIT_TARGET, UI_TARGET])
                self.assertEqual(status, 1)
                self.assertIn("does not exist", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()