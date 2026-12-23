#!/usr/bin/env python3
"""Unit tests for `scripts/android-backend-acceptance.py` (GH-157).

Run:

    python3 scripts/tests/test_android_backend_acceptance.py
    python3 -m unittest discover -s scripts/tests -p test_android_backend_acceptance.py -v

Nothing here needs a device, an emulator, Gradle or a backend. The three things that
decide this scenario's verdict are all reproducible offline:

- **The report requirement.** The scenario passes only on a fresh Gradle XML that
  carries this one class and method with no `<skipped>`, `<failure>` or `<error>`
  child. An absent method, a method under a different class, a skipped case, a failed
  case, an errored case, a suite header with no testcase behind it, a malformed file
  and a missing report directory all have to be refused.
- **Mapping ownership.** `adb reverse --no-rebind` either creates this run's mapping
  or refuses because somebody else holds that port. The run removes what it created —
  exactly once, and only that — and removes *nothing* after a refusal, so a
  pre-existing mapping survives. adb is a fake script that records every call it was
  given, including the adb that refuses while still exiting 0.
- **The evidence.** The harness audits a scenario log against the status that printed
  it with `poc-smoke.py --check-evidence`, so the wrapper's own output is fed to that
  existing parser here: a green run with exit 0, a failed case with exit 1, a cleanup
  failure with exit 1, and a refused argument with exit 1 must all be consistent with
  the status they exited with.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import os
import pathlib
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

# `android-backend-acceptance.py` is named after the scenario the harness runs, and a
# hyphen is not legal in a module name — so it is loaded from its path rather than
# imported by name. It carries the harness's own evidence half (`poc-smoke.py`, loaded
# the same way by the scenario itself) as its `poc_smoke` attribute, which is what this
# file audits the wrapper's output with.
SCRIPT_PATH = pathlib.Path(__file__).resolve().parent.parent / "android-backend-acceptance.py"
_spec = importlib.util.spec_from_file_location("android_backend_acceptance", SCRIPT_PATH)
scenario = importlib.util.module_from_spec(_spec)
sys.modules["android_backend_acceptance"] = scenario
_spec.loader.exec_module(scenario)
poc_smoke = scenario.poc_smoke

TEST_CLASS = scenario.TEST_CLASS
TEST_METHOD = scenario.TEST_METHOD
BASE_URL = "http://127.0.0.1:18081"
PORT = 18081
SERIAL = "emulator-5554"

# adb scripts: one line per call, space-joined, into the log the test named.
FAKE_ADB = """#!/usr/bin/env python3
import os
import sys

with open(os.environ["FAKE_ADB_LOG"], "a", encoding="utf-8") as log:
    log.write(" ".join(sys.argv[1:]) + "\\n")

mode = os.environ.get("FAKE_ADB_MODE", "ok")
arguments = " ".join(sys.argv[1:])
if "--no-rebind" in arguments:
    if mode == "collision":
        print("cannot bind. Address already in use", file=sys.stderr)
        sys.exit(1)
    if mode == "collision-wording":
        # The exact refusal a real adb prints for an already-mapped tcp port, with the
        # exit status that run had: refused on the wording alone, because a refusal is
        # a refusal even when adb does not say so with its status.
        print("adb: error: cannot rebind existing socket", file=sys.stderr)
        sys.exit(0)
    if mode == "collision-quiet":
        print("cannot bind tcp:%s" % arguments.rsplit("tcp:", 1)[-1])
        sys.exit(0)
    sys.exit(0)
if "--remove" in arguments:
    if mode == "remove-fails":
        print("error: could not remove the mapping", file=sys.stderr)
        sys.exit(1)
    sys.exit(0)
sys.exit(0)
"""

# Gradle scripts: one line per call, then whatever report the test described, then the
# status the test asked for.
FAKE_GRADLEW = """#!/usr/bin/env python3
import os
import sys

with open(os.environ["FAKE_GRADLEW_LOG"], "a", encoding="utf-8") as log:
    log.write(" ".join(sys.argv[1:]) + "\\n")

body = os.environ.get("FAKE_GRADLEW_XML_BODY")
if body is not None:
    results = os.environ["FAKE_GRADLEW_RESULTS_DIR"]
    os.makedirs(results, exist_ok=True)
    with open(os.path.join(results, "emulator-5554.xml"), "w", encoding="utf-8") as report:
        report.write(body)
sys.exit(int(os.environ.get("FAKE_GRADLEW_STATUS", "0")))
"""


def suite(classname: str, method: str, child: str = "") -> str:
    """One Gradle-shaped instrumentation report with a single testcase.

    The suite header always claims `tests="1"`, whichever child the testcase carries:
    the code under test must decide from the `<testcase>`, and a header it trusted
    would accept a skipped case and a header with nothing behind it.
    """
    case = f'<testcase name="{method}" classname="{classname}" time="1.0"'
    case = f"{case}>{child}</testcase>" if child else f"{case}/>"
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="{classname}" tests="1" skipped="0" failures="0" errors="0" '
        'timestamp="2026-12-23T10:00:00" hostname="runner" time="1.0">\n'
        f"  {case}\n"
        "</testsuite>\n"
    )


PASS_XML = suite(TEST_CLASS, TEST_METHOD)
SKIPPED_XML = suite(TEST_CLASS, TEST_METHOD, "<skipped/>")
FAILED_XML = suite(TEST_CLASS, TEST_METHOD, '<failure message="expected stored but was generated">expected stored but was generated</failure>')
ERRORED_XML = suite(TEST_CLASS, TEST_METHOD, '<error message="adb instrument failed">adb instrument failed</error>')
OTHER_CLASS_XML = suite("dev.phrasematch.android.lookup.OtherTest", TEST_METHOD)
ABSENT_METHOD_XML = suite(TEST_CLASS, "someOtherCase")
HEADER_ONLY_XML = '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="%s" tests="1" skipped="0" failures="0" errors="0"></testsuite>\n' % TEST_CLASS
MALFORMED_XML = '<?xml version="1.0"?><testsuite name="broken"><testcase name="x" classname="y"'


class Run:
    """One scenario run: its status, its captured output and the calls its fakes saw."""

    def __init__(self, status: int, output: str, adb_calls: list[str], gradlew_calls: list[str], results_dir: pathlib.Path):
        self.status = status
        self.output = output
        self.adb_calls = adb_calls
        self.gradlew_calls = gradlew_calls
        self.results_dir = results_dir

    def evidence(self) -> str:
        """The last non-blank line, which the harness's parser requires to be the
        evidence line."""
        return [line for line in self.output.splitlines() if line.strip()][-1]


class AndroidBackendAcceptanceTest(unittest.TestCase):

    def setUp(self) -> None:
        self._temp = tempfile.TemporaryDirectory()
        self.addCleanup(self._temp.cleanup)
        self.root = pathlib.Path(self._temp.name)
        # A fake SDK home so the scenario resolves adb exactly as it does for a real
        # run, and a fake wrapper standing in for android/gradlew.
        self.adb = self.root / "sdk" / "platform-tools" / "adb"
        self.gradlew = self.root / "gradlew"
        self.adb_log = self.root / "adb-calls.log"
        self.gradlew_log = self.root / "gradlew-calls.log"
        self.results_dir = self.root / "connected"
        self._write(self.adb, FAKE_ADB)
        self._write(self.gradlew, FAKE_GRADLEW)

    @staticmethod
    def _write(path: pathlib.Path, text: str) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        path.chmod(path.stat().st_mode | stat.S_IEXEC | stat.S_IXGRP | stat.S_IXOTH)

    @staticmethod
    def _read(path: pathlib.Path) -> list[str]:
        if not path.is_file():
            return []
        return [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]

    def run_scenario(
        self,
        *,
        argv: list[str] | None = None,
        adb_mode: str = "ok",
        gradlew_status: int = 0,
        xml_body: str | None = None,
        serial: str | None = SERIAL,
        stale_xml: str | None = None,
    ) -> Run:
        """Run the scenario's `main` against the fakes, with only the environment and
        the two paths the scenario reads from the repository swapped out.

        Each run starts with empty call logs and no report directory, so what a run is
        judged on is only what that run did.
        """
        for log in (self.adb_log, self.gradlew_log):
            log.write_text("", encoding="utf-8")
        if self.results_dir.is_dir():
            shutil.rmtree(self.results_dir)
        environment = {
            "ANDROID_HOME": str(self.root / "sdk"),
            "FAKE_ADB_LOG": str(self.adb_log),
            "FAKE_ADB_MODE": adb_mode,
            "FAKE_GRADLEW_LOG": str(self.gradlew_log),
            "FAKE_GRADLEW_STATUS": str(gradlew_status),
            "FAKE_GRADLEW_RESULTS_DIR": str(self.results_dir),
        }
        if xml_body is not None:
            environment["FAKE_GRADLEW_XML_BODY"] = xml_body
        if stale_xml is not None:
            self.results_dir.mkdir(parents=True, exist_ok=True)
            (self.results_dir / "stale-report.xml").write_text(stale_xml, encoding="utf-8")

        with mock.patch.dict(os.environ, environment, clear=False), \
            mock.patch.object(scenario, "GRADLEW", self.gradlew), \
            mock.patch.object(scenario, "ANDROID_DIR", self.root), \
            mock.patch.object(scenario, "CONNECTED_RESULTS_DIR", self.results_dir):
            if serial is None:
                os.environ.pop("ANDROID_SERIAL", None)
            else:
                os.environ["ANDROID_SERIAL"] = serial
            captured = io.StringIO()
            with contextlib.redirect_stdout(captured):
                status = scenario.main(argv if argv is not None else [str(SCRIPT_PATH), BASE_URL])
        return Run(
            status,
            captured.getvalue(),
            self._read(self.adb_log),
            self._read(self.gradlew_log),
            self.results_dir,
        )

    # ---- AC4: only one exact passing case counts ------------------------------------

    def test_requires_exact_passing_case(self):
        with tempfile.TemporaryDirectory() as raw:
            directory = pathlib.Path(raw)

            def write(body: str) -> None:
                for stale in directory.iterdir():
                    stale.unlink()
                (directory / "emulator-5554.xml").write_text(body, encoding="utf-8")

            # The accepted shape first: this class, this method, no child of any kind.
            write(PASS_XML)
            scenario.require_passing_case(directory, TEST_CLASS, TEST_METHOD)

            # label -> (report body, the fragments its refusal has to name). A file that
            # will not parse is refused whatever the case inside it claims, so that one
            # names the file rather than the method.
            cases = {
                "absent method": (ABSENT_METHOD_XML, ("no <testcase", TEST_METHOD)),
                "different class": (OTHER_CLASS_XML, ("no <testcase", "dev.phrasematch.android.lookup.OtherTest")),
                "skipped": (SKIPPED_XML, (f"{TEST_CLASS}#{TEST_METHOD}", "was skipped")),
                "failed": (FAILED_XML, (f"{TEST_CLASS}#{TEST_METHOD}", "failed", "expected stored but was generated")),
                "errored": (ERRORED_XML, (f"{TEST_CLASS}#{TEST_METHOD}", "errored")),
                "malformed": (MALFORMED_XML, ("malformed JUnit XML",)),
                "header with no testcase": (HEADER_ONLY_XML, ("no <testcase",)),
            }
            for label, (body, fragments) in cases.items():
                with self.subTest(label=label):
                    write(body)
                    with self.assertRaises(scenario.AcceptanceFailure) as caught:
                        scenario.require_passing_case(directory, TEST_CLASS, TEST_METHOD)
                    report = str(caught.exception)
                    for fragment in fragments:
                        self.assertIn(fragment, report)

            # A missing directory and a directory with no XML are both "no fresh report".
            for stale in list(directory.iterdir()):
                stale.unlink()
            with self.assertRaises(scenario.AcceptanceFailure) as caught:
                scenario.require_passing_case(directory, TEST_CLASS, TEST_METHOD)
            self.assertIn("no Gradle XML report", str(caught.exception))
            with self.assertRaises(scenario.AcceptanceFailure) as caught:
                scenario.require_passing_case(directory / "absent", TEST_CLASS, TEST_METHOD)
            self.assertIn("no Gradle report directory", str(caught.exception))

    def test_a_passing_case_is_read_from_the_report_gradle_wrote(self):
        """The scenario requires the report its own run produced, not an old one."""
        run = self.run_scenario(gradlew_status=0, xml_body=PASS_XML, stale_xml=HEADER_ONLY_XML)
        self.assertEqual(0, run.status, run.output)
        self.assertFalse((self.results_dir / "stale-report.xml").exists(),
                         "the previous connected-test report survived into this run")
        self.assertTrue((self.results_dir / "emulator-5554.xml").is_file())

    def test_a_leftover_passing_report_does_not_pass_a_run_that_wrote_none(self):
        run = self.run_scenario(gradlew_status=0, xml_body=None, stale_xml=PASS_XML)
        self.assertEqual(1, run.status)
        # The stale report is gone, so the run has no report at all rather than a pass
        # it did not earn.
        self.assertIn("no Gradle report directory", run.output)
        self.assertFalse((self.results_dir / "stale-report.xml").exists())

    # ---- AC5: who owns the reverse mapping ------------------------------------------

    def test_reverse_mapping_ownership(self):
        # The mapping this run created is removed exactly once after the instrumentation
        # case fails, and it is the only mapping adb is asked about.
        failed_run = self.run_scenario(adb_mode="ok", gradlew_status=1, xml_body=FAILED_XML)
        self.assertEqual(1, failed_run.status)
        self.assertEqual(
            [f"-s {SERIAL} reverse --no-rebind tcp:{PORT} tcp:{PORT}"],
            [call for call in failed_run.adb_calls if "--no-rebind" in call])
        self.assertEqual(
            [f"-s {SERIAL} reverse --remove tcp:{PORT}"],
            [call for call in failed_run.adb_calls if "--remove" in call])
        self.assertEqual(1, len(failed_run.gradlew_calls))

        # A --no-rebind refusal is a setup failure, and a mapping this run did not create
        # is left alone: zero removal calls, and the instrumentation never started.
        for label, mode in (("adb refusing with a nonzero exit", "collision"),
                            ("adb refusing while exiting 0", "collision-quiet"),
                            ("adb refusing with the wording a real adb uses", "collision-wording")):
            with self.subTest(label=label):
                collision = self.run_scenario(adb_mode=mode, gradlew_status=0, xml_body=PASS_XML)
                self.assertEqual(1, collision.status)
                self.assertIn("did not create this run's mapping", collision.output)
                self.assertEqual([], [call for call in collision.adb_calls if "--remove" in call])
                self.assertEqual([], collision.gradlew_calls)

        # A removal adb will not confirm is a failed cleanup check, not a crash: the run
        # still reports both of its checks.
        uncleaned = self.run_scenario(adb_mode="remove-fails", gradlew_status=0, xml_body=PASS_XML)
        self.assertEqual(1, uncleaned.status)
        self.assertIn('"name":"android-backend-acceptance","outcome":"pass"', uncleaned.output)
        self.assertIn('"name":"android-reverse-cleanup","outcome":"fail"', uncleaned.output)

    # ---- AC6: the harness's evidence parser accepts these outcomes -------------------

    def test_scenario_evidence(self):
        runs = {
            "successful run": self.run_scenario(adb_mode="ok", gradlew_status=0, xml_body=PASS_XML),
            "failed case": self.run_scenario(adb_mode="ok", gradlew_status=0, xml_body=FAILED_XML),
            "failed gradle with a green report": self.run_scenario(adb_mode="ok", gradlew_status=1, xml_body=PASS_XML),
            "cleanup failure": self.run_scenario(adb_mode="remove-fails", gradlew_status=0, xml_body=PASS_XML),
            "absent url": self.run_scenario(argv=[str(SCRIPT_PATH)]),
        }
        for label, run in runs.items():
            with self.subTest(label=label):
                self.assertEqual(
                    [], poc_smoke.check_scenario_evidence(run.output, run.status),
                    f"{label} exited {run.status}:\n{run.output}")
                self.assertTrue(run.evidence().startswith(poc_smoke.EVIDENCE_MARKER), run.evidence())

        success = runs["successful run"]
        # The named passing result the CI log has to carry for AC1-AC3, in the format
        # `report-android-tests.py` prints. Only a run whose case passed prints it.
        passed_line = f"Test Case '-[{TEST_CLASS} {TEST_METHOD}]' passed."
        self.assertIn(passed_line, success.output)
        self.assertEqual(0, success.status)
        self.assertEqual(
            '{"checks":[{"name":"android-backend-acceptance","outcome":"pass"},'
            '{"name":"android-reverse-cleanup","outcome":"pass"}]}',
            success.evidence()[len(poc_smoke.EVIDENCE_MARKER) + 1:])
        for label in ("failed case", "failed gradle with a green report", "cleanup failure", "absent url"):
            with self.subTest(label=f"{label} reports a failure"):
                self.assertEqual(1, runs[label].status)
                self.assertIn('"outcome":"fail"', runs[label].evidence())
                # A run that never earned the case prints no passing result. The cleanup
                # failure is the exception: its case did pass, only the teardown failed.
                if label != "cleanup failure":
                    self.assertNotIn(passed_line, runs[label].output)
                else:
                    self.assertIn(passed_line, runs[label].output)

    # ---- the arguments are refused before the device is touched -----------------------

    def test_a_serial_that_is_not_an_emulator_is_refused_before_anything_is_sent_to_adb(self):
        for label, serial in (("a physical device", "RFC1832D6-A2fd23"),
                              ("a network adb host", "192.168.1.40:5555"),
                              ("no serial at all", None),
                              ("a port that is not digits", "emulator-a")):
            with self.subTest(label=label):
                run = self.run_scenario(serial=serial, gradlew_status=0, xml_body=PASS_XML)
                self.assertEqual(1, run.status)
                self.assertIn("emulator", run.output)
                self.assertEqual([], run.adb_calls)
                self.assertEqual([], run.gradlew_calls)

    def test_the_harness_command_line_reaches_main_as_argv(self):
        """The harness runs `python3 scripts/android-backend-acceptance.py <url>`, so the URL has
        to be at argv[1] *of the process*: slice it one way and every real run reports a missing
        URL, slice it the other and the URL never arrives at all. Both unit-test runs above call
        `main` with the list a started process really holds (`[script, url]`); this one starts the
        process. The URL is refused before anything device-shaped happens, so the child needs no
        adb, no Gradle and no backend.
        """
        environment = dict(os.environ)
        environment["ANDROID_SERIAL"] = SERIAL
        process = subprocess.run(
            [sys.executable, str(SCRIPT_PATH), "http://192.168.1.40:18081"],
            cwd=str(self.root),
            env=environment,
            capture_output=True,
            text=True,
        )
        self.assertEqual(1, process.returncode, process.stdout)
        self.assertIn("http://192.168.1.40:18081", process.stdout)
        self.assertEqual(
            [], poc_smoke.check_scenario_evidence(process.stdout, process.returncode), process.stdout)

    def test_a_url_that_is_not_the_disposable_backend_is_refused_before_anything_is_sent_to_adb(self):
        for label, url in (("a non-loopback host", "http://192.168.1.40:18081"),
                           ("an IPv6 loopback the mapping does not serve", "http://[::1]:18081"),
                           ("https", "https://127.0.0.1:18081"),
                           ("no port", "http://localhost"),
                           ("a port outside 1..65535", "http://127.0.0.1:65536"),
                           ("port zero", "http://127.0.0.1:0"),
                           ("no url at all", None)):
            with self.subTest(label=label):
                argv = [str(SCRIPT_PATH)] if url is None else [str(SCRIPT_PATH), url]
                run = self.run_scenario(argv=argv, gradlew_status=0, xml_body=PASS_XML)
                self.assertEqual(1, run.status)
                self.assertEqual([], run.adb_calls)
                self.assertEqual([], run.gradlew_calls)

    def test_a_loopback_url_is_passed_to_instrumentation_unchanged_and_the_case_is_the_only_one_run(self):
        run = self.run_scenario(gradlew_status=0, xml_body=PASS_XML)
        self.assertEqual(1, len(run.gradlew_calls), run.gradlew_calls)
        arguments = run.gradlew_calls[0]
        self.assertIn(":app:connectedDebugAndroidTest", arguments)
        self.assertIn(f"-Pandroid.testInstrumentationRunnerArguments.class={TEST_CLASS}#{TEST_METHOD}", arguments)
        self.assertIn(f"-Pandroid.testInstrumentationRunnerArguments.{scenario.BACKEND_URL_ARGUMENT}={BASE_URL}", arguments)


if __name__ == "__main__":
    unittest.main()
