"""Fixtures for report-android-tests.py (the Android results reporter, #89).

Every fixture builds the two fresh report directories the test driver
refreshes — the JVM unit-test directory and the instrumentation directory —
from in-memory JUnit XML, so the reporter's validation rules (missing,
malformed, empty, skipped-only, failed, errored) and its per-case reporting
are exercised offline, exactly as the hosted CI runs them.
"""

import contextlib
import importlib.util
import io
import os
import pathlib
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))

_spec = importlib.util.spec_from_file_location(
    "report_android_tests", os.path.join(HERE, "report-android-tests.py"))
report_android_tests = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(report_android_tests)

UNIT_LABEL = "JVM unit tests"
CONNECTED_LABEL = "instrumentation tests"


def suite_xml(classname, cases):
    """One Gradle-shaped TEST-*.xml: a testsuite header (whose counts are
    deliberately never trusted by the reporter) and <testcase> elements."""
    lines = ['<?xml version="1.0" encoding="UTF-8"?>',
             '<testsuite name="%s" tests="%d" failures="%d" errors="%d" skipped="%d" timestamp="2026-12-22T00:00:00" hostname="ci" time="1.0">'
             % (classname, len(cases),
                sum(1 for c in cases if c[1] == "failed"),
                sum(1 for c in cases if c[1] == "errored"),
                sum(1 for c in cases if c[1] == "skipped"))]
    lines.append("  <properties/>")
    for name, outcome in cases:
        lines.append('  <testcase name="%s" classname="%s" time="0.1"/>' % (name, classname)
                     if outcome == "passed" else
                     '  <testcase name="%s" classname="%s" time="0.1">' % (name, classname))
        if outcome == "failed":
            lines.append("    <failure message=\"boom\" type=\"junit.framework.AssertionFailedError\">boom</failure>")
        elif outcome == "errored":
            lines.append("    <error message=\"boom\" type=\"java.lang.IllegalStateException\">boom</error>")
        elif outcome == "skipped":
            lines.append("    <skipped/>")
        if outcome != "passed":
            lines.append("  </testcase>")
    lines.append("  <system-out/>")
    lines.append("</testsuite>")
    return "\n".join(lines) + "\n"


UNIT_CASES = [("applicationIdMatchesBuildType", "passed"),
              ("contractFixturesAreReadableAsJvmTestResources", "passed"),
              ("mainViewModelExposesLookupInputAsStateFlow", "passed")]
CONNECTED_CASES = [("launchedMainActivityShowsEditableLookupInputField", "passed"),
                   ("contractFixturesAreReadableFromInstrumentationAssets", "passed")]


class AndroidResultsTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="phrasematch-android-results.")
        self.addCleanup(self._tmp.cleanup)
        self.root = pathlib.Path(self._tmp.name)
        self.unit_dir = self.root / "testDebugUnitTest"
        self.connected_dir = self.root / "connected"

    def write(self, directory, filename, text):
        directory.mkdir(parents=True, exist_ok=True)
        (directory / filename).write_text(text)

    def passing_fixture(self):
        # Reset both directories so each sub-case starts from exactly the
        # two passing report files, whatever an earlier sub-case left behind.
        for directory in (self.unit_dir, self.connected_dir):
            if directory.is_dir():
                for old in directory.glob("*.xml"):
                    old.unlink()
        self.write(self.unit_dir, "TEST-dev.phrasematch.android.BootstrapTest.xml",
                   suite_xml("dev.phrasematch.android.BootstrapTest", UNIT_CASES))
        self.write(self.connected_dir, "TEST-dev.phrasematch.android.BootstrapUiTest.xml",
                   suite_xml("dev.phrasematch.android.BootstrapUiTest", CONNECTED_CASES))

    def run_reporter(self, unit_dir=None, connected_dir=None):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            status = report_android_tests.report_results(
                unit_dir if unit_dir is not None else self.unit_dir,
                connected_dir if connected_dir is not None else self.connected_dir)
        return status, out.getvalue(), err.getvalue()

    # AC6: every executed case is reported by class and method, and a passing
    # two-directory fixture returns zero.
    def test_reports_executed_cases(self):
        self.passing_fixture()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 0, err)
        for classname, name in (("dev.phrasematch.android.BootstrapTest", n) for n, _ in UNIT_CASES):
            self.assertIn("Test Case '-[%s %s]' passed." % (classname, name), out)
        for classname, name in (("dev.phrasematch.android.BootstrapUiTest", n) for n, _ in CONNECTED_CASES):
            self.assertIn("Test Case '-[%s %s]' passed." % (classname, name), out)
        # Execution is counted from <testcase> elements, never from the suite
        # header: a header claiming tests="0" over passing cases does not
        # hide them, and its wrong count does not fake an execution.
        self.assertIn("%s: executed 3 case(s): 3 passed, 0 failed, 0 errored, 0 skipped"
                      % UNIT_LABEL, out)
        self.assertIn("%s: executed 2 case(s): 2 passed, 0 failed, 0 errored, 0 skipped"
                      % CONNECTED_LABEL, out)

    def test_a_suite_header_count_is_never_the_verdict(self):
        # A header that claims one test but carries no testcase element is
        # not an execution; a header that claims zero but carries passing
        # testcases is.
        self.write(self.unit_dir, "TEST-fake.xml",
                   '<testsuite name="fake" tests="1" failures="0"><properties/></testsuite>')
        self.write(self.connected_dir, "TEST-dev.phrasematch.android.BootstrapUiTest.xml",
                   '<testsuite name="dev.phrasematch.android.BootstrapUiTest" tests="0">'
                   '<testcase name="a" classname="dev.phrasematch.android.BootstrapUiTest"/>'
                   "</testsuite>")
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn(UNIT_LABEL, err)
        self.assertIn("no executed case", err)

        # The same header-only defect in the connected directory alone.
        self.passing_fixture()
        (self.connected_dir / "TEST-dev.phrasematch.android.BootstrapUiTest.xml").write_text(
            '<testsuite name="dev.phrasematch.android.BootstrapUiTest" tests="3"/>\n')
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn(CONNECTED_LABEL, err)

    # AC5: missing, malformed, empty, skipped-only, failed and errored
    # reports are all rejected.
    def test_rejects_invalid_suite(self):
        self.passing_fixture()

        # A missing directory (neither one, then each one on its own).
        missing = self.root / "nowhere"
        status, _out, err = self.run_reporter(missing, missing)
        self.assertEqual(status, 1)
        self.assertIn("does not exist", err)
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").unlink()
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn(UNIT_LABEL, err)
        self.assertIn("no JUnit XML reports", err)
        self.passing_fixture()
        (self.connected_dir / "TEST-dev.phrasematch.android.BootstrapUiTest.xml").unlink()
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn(CONNECTED_LABEL, err)
        self.assertIn("no JUnit XML reports", err)
        self.passing_fixture()

        # Malformed XML in either directory.
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").write_text(
            "<testsuite name=\"broken\"><testcase name=\"a\" classname=\"b\"\n")
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("malformed JUnit XML", err)
        self.passing_fixture()
        (self.connected_dir / "TEST-dev.phrasematch.android.BootstrapUiTest.xml").write_text(
            "not xml at all <<<\n")
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("malformed JUnit XML", err)
        self.passing_fixture()

        # A malformed report that sorts before a valid one must not hide the
        # valid report's cases: an interrupted run can leave a truncated XML
        # file ahead of complete ones, the scan continues through the
        # remaining files, and the directory still fails.
        self.write(self.unit_dir, "TEST-aaa-truncated.xml",
                   "<testsuite name=\"broken\"><testcase name=\"a\" classname=\"b\"\n")
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("malformed JUnit XML", err)
        for name, _outcome in UNIT_CASES:
            self.assertIn("Test Case '-[dev.phrasematch.android.BootstrapTest %s]' passed."
                          % name, out)
        self.passing_fixture()

        # A positive suite header with zero testcase elements.
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").write_text(
            '<testsuite name="dev.phrasematch.android.BootstrapTest" tests="3" '
            'failures="0" errors="0"/>\n')
        status, _out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn(UNIT_LABEL, err)
        self.assertIn("no executed case", err)
        self.passing_fixture()

        # A skipped-only suite: the header counts a case, no case executed.
        self.write(self.unit_dir, "TEST-skipped.xml",
                   suite_xml("dev.phrasematch.android.SkippedOnly",
                             [("onlySkipped", "skipped")]))
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").unlink()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("Test Case '-[dev.phrasematch.android.SkippedOnly onlySkipped]' skipped.", out)
        self.assertIn(UNIT_LABEL, err)
        self.assertIn("no executed case", err)
        self.passing_fixture()

        # A testcase carrying <failure> in either directory.
        self.write(self.unit_dir, "TEST-failed.xml",
                   suite_xml("dev.phrasematch.android.BootstrapTest",
                             [("applicationIdMatchesBuildType", "failed")]))
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").unlink()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("Test Case '-[dev.phrasematch.android.BootstrapTest "
                      "applicationIdMatchesBuildType]' failed.", out)
        self.assertIn("1 failed", err)
        self.passing_fixture()
        self.write(self.connected_dir, "TEST-failed.xml",
                   suite_xml("dev.phrasematch.android.BootstrapUiTest",
                             [("launchedMainActivityShowsEditableLookupInputField", "failed")]))
        (self.connected_dir / "TEST-dev.phrasematch.android.BootstrapUiTest.xml").unlink()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("Test Case '-[dev.phrasematch.android.BootstrapUiTest "
                      "launchedMainActivityShowsEditableLookupInputField]' failed.", out)
        self.assertIn("1 failed", err)
        self.passing_fixture()

        # A testcase carrying <error> in either directory.
        self.write(self.unit_dir, "TEST-errored.xml",
                   suite_xml("dev.phrasematch.android.BootstrapTest",
                             [("mainViewModelExposesLookupInputAsStateFlow", "errored")]))
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").unlink()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("Test Case '-[dev.phrasematch.android.BootstrapTest "
                      "mainViewModelExposesLookupInputAsStateFlow]' errored.", out)
        self.assertIn("1 errored", err)
        self.passing_fixture()

        # A mix of passing and failing cases in one directory is still a
        # rejection, and the passing cases are reported, not hidden.
        self.write(self.unit_dir, "TEST-mixed.xml",
                   suite_xml("dev.phrasematch.android.BootstrapTest",
                             [("applicationIdMatchesBuildType", "passed"),
                              ("contractFixturesAreReadableAsJvmTestResources", "failed")]))
        (self.unit_dir / "TEST-dev.phrasematch.android.BootstrapTest.xml").unlink()
        status, out, err = self.run_reporter()
        self.assertEqual(status, 1)
        self.assertIn("Test Case '-[dev.phrasematch.android.BootstrapTest "
                      "contractFixturesAreReadableAsJvmTestResources]' failed.", out)
        self.assertIn("1 failed", err)


if __name__ == "__main__":
    unittest.main()