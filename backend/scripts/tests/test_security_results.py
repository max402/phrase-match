"""Synthetic policy-checker cases for #174 (SecurityResultsTest).

These cases run in CI / Backend independently of the live Trivy and
Gitleaks scan outcome: every fixture is written to a temporary directory
and the checker is invoked through its public interface, so their pass or
fail depends only on the checker and the committed fixtures.
"""

import contextlib
import datetime
import importlib.util
import io
import json
import pathlib
import tempfile
import unittest

CHECKER_PATH = pathlib.Path(__file__).resolve().parents[1] / "check-security-results.py"
_SPEC = importlib.util.spec_from_file_location("check_security_results", CHECKER_PATH)
assert _SPEC is not None and _SPEC.loader is not None
checker = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(checker)


def dependency_report(*vulnerabilities, target="app.jar"):
    return {"Results": [{"Target": target, "Vulnerabilities": list(vulnerabilities)}]}


def vulnerability(
    vulnerability_id="CVE-2099-0001",
    pkg="sample",
    version="1.0",
    severity="HIGH",
):
    return {
        "VulnerabilityID": vulnerability_id,
        "PkgName": pkg,
        "InstalledVersion": version,
        "Severity": severity,
    }


def exception_entry(
    identifier="CVE-2099-0001:sample:1.0",
    reason="Synthetic test fixture",
    expires="2030-01-02",
):
    return {"id": identifier, "reason": reason, "expires": expires}


class SecurityResultsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = pathlib.Path(temporary.name)

    def write(self, name, payload):
        path = self.directory / name
        if isinstance(payload, (dict, list)):
            path.write_text(json.dumps(payload), encoding="utf-8")
        else:
            path.write_text(payload, encoding="utf-8")
        return path

    def evaluate_paths(self, dependency_path, secret_path, exceptions_path,
                       today=datetime.date(2030, 1, 1)):
        """Run check_results over given paths, returning
        (status, stdout, stderr)."""
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            status = checker.check_results(
                pathlib.Path(dependency_path),
                pathlib.Path(secret_path),
                pathlib.Path(exceptions_path),
                today,
            )
        return status, stdout.getvalue(), stderr.getvalue()

    def evaluate(self, dependency, secret, exceptions,
                 today=datetime.date(2030, 1, 1)):
        """Write the fixtures and evaluate them."""
        return self.evaluate_paths(
            self.write("dependency-report.json", dependency),
            self.write("secret-report.json", secret),
            self.write("exceptions.json", exceptions),
            today,
        )

    # -- AC1 -------------------------------------------------------------

    def test_clean_reports_pass(self):
        # A dependency report with no vulnerabilities and an empty secret
        # array passes with the committed empty exception list.
        status, stdout, _ = self.evaluate(dependency_report(), [], [])
        self.assertEqual(status, 0)
        self.assertIn("PASS:", stdout)

        # The committed exception list next to the checker is valid, and the
        # same clean reports pass against that committed file itself. Its
        # entries are not pinned: the owner may add reviewed exceptions.
        committed_exceptions = CHECKER_PATH.parent / "security-exceptions.json"
        committed_errors: list[str] = []
        self.assertIsNotNone(
            checker.load_exceptions(committed_exceptions, committed_errors)
        )
        self.assertEqual(committed_errors, [])
        status, stdout, _ = self.evaluate_paths(
            self.write("committed-dependency.json", dependency_report()),
            self.write("committed-secret.json", []),
            committed_exceptions,
        )
        self.assertEqual(status, 0)
        self.assertIn("PASS:", stdout)

        # A Trivy result whose Vulnerabilities key is null or absent is
        # clean as well, and an empty Results list passes.
        self.assertEqual(
            self.evaluate({"Results": [{"Target": "app.jar", "Vulnerabilities": None}]}, [], [])[0],
            0,
        )
        self.assertEqual(
            self.evaluate({"Results": [{"Target": "app.jar"}]}, [], [])[0],
            0,
        )
        self.assertEqual(self.evaluate({"Results": []}, [], [])[0], 0)

        # Severities below HIGH do not block.
        status, _, _ = self.evaluate(
            dependency_report(
                vulnerability(severity="LOW"),
                vulnerability(vulnerability_id="CVE-2099-0002", severity="MEDIUM"),
                vulnerability(vulnerability_id="CVE-2099-0003", severity="UNKNOWN"),
            ),
            [],
            [],
        )
        self.assertEqual(status, 0)

        # main() with the production interface (dependency report path,
        # secret report path, exception list path) returns the same verdict.
        dependency_path = self.write("main-dependency.json", dependency_report())
        secret_path = self.write("main-secret.json", [])
        exceptions_path = self.write("main-exceptions.json", [])
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            status = checker.main(
                [
                    "check-security-results.py",
                    str(dependency_path),
                    str(secret_path),
                    str(exceptions_path),
                ]
            )
        self.assertEqual(status, 0)

        # main() rejects a missing argument and an unknown extra argument.
        for argv in (
            ["check-security-results.py", str(dependency_path)],
            ["check-security-results.py", str(dependency_path), str(secret_path),
             str(exceptions_path), "extra"],
        ):
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(checker.main(argv), 1)

    # -- AC2 -------------------------------------------------------------

    def test_blocking_findings_fail(self):
        # Each blocking kind fails on its own, with clean companions.
        status, stdout, _ = self.evaluate(
            dependency_report(vulnerability(severity="HIGH")), [], []
        )
        self.assertEqual(status, 1)
        self.assertIn(
            "dependency CVE-2099-0001:sample:1.0 severity=HIGH disposition=BLOCKED",
            stdout,
        )

        status, stdout, _ = self.evaluate(
            dependency_report(vulnerability(vulnerability_id="CVE-2099-0002", severity="CRITICAL")),
            [],
            [],
        )
        self.assertEqual(status, 1)
        self.assertIn(
            "dependency CVE-2099-0002:sample:1.0 severity=CRITICAL disposition=BLOCKED",
            stdout,
        )

        status, stdout, _ = self.evaluate(
            dependency_report(),
            [{"RuleID": "generic-api-key", "Fingerprint": "synthetic-fingerprint"}],
            [],
        )
        self.assertEqual(status, 1)
        self.assertIn(
            "secret synthetic-fingerprint severity=SECRET disposition=BLOCKED",
            stdout,
        )

        # A mixed report blocks on the HIGH and CRITICAL findings only; the
        # lower severities are ignored and named as such.
        status, stdout, _ = self.evaluate(
            dependency_report(
                vulnerability(severity="LOW"),
                vulnerability(vulnerability_id="CVE-2099-0003", severity="MEDIUM"),
                vulnerability(vulnerability_id="CVE-2099-0004", severity="HIGH"),
                vulnerability(vulnerability_id="CVE-2099-0005", severity="CRITICAL"),
            ),
            [],
            [],
        )
        self.assertEqual(status, 1)
        self.assertIn("severity=HIGH disposition=BLOCKED", stdout)
        self.assertIn("severity=CRITICAL disposition=BLOCKED", stdout)
        self.assertIn("CVE-2099-0003:sample:1.0 severity=MEDIUM disposition=IGNORED", stdout)

    # -- AC3 -------------------------------------------------------------

    def test_required_reports_fail_closed(self):
        # Every omitted report, invalid JSON and incompatible root fails
        # closed, even when the other report is clean.
        clean_dependency = dependency_report()
        clean_secret = []
        exceptions_path = self.write("exceptions.json", [])
        dependency_path = self.write("dependency.json", clean_dependency)
        secret_path = self.write("secret.json", clean_secret)
        absent = self.directory / "absent.json"

        # A missing dependency report fails even with clean secrets.
        status, _, stderr = self.evaluate_paths(absent, secret_path, exceptions_path)
        self.assertEqual(status, 1)
        self.assertIn("error: dependency report: missing", stderr)

        # A missing secret report fails even when dependency results are
        # clean (the ticket's worked example).
        status, _, stderr = self.evaluate_paths(dependency_path, absent, exceptions_path)
        self.assertEqual(status, 1)
        self.assertIn("error: secret report: missing", stderr)

        # Both reports missing, and a missing exception list.
        self.assertEqual(self.evaluate_paths(absent, absent, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, secret_path, absent)[0], 1)

        # Invalid JSON in each required input.
        malformed = self.write("malformed.json", "{not json")
        self.assertEqual(self.evaluate_paths(malformed, secret_path, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, malformed, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, secret_path, malformed)[0], 1)

        # A scanner execution failure leaves no usable report: an empty
        # file and a whitespace-only file are both rejected.
        empty = self.write("empty.json", "")
        whitespace = self.write("whitespace.json", "   \n")
        self.assertEqual(self.evaluate_paths(empty, secret_path, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, whitespace, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, secret_path, empty)[0], 1)

        # An unreadable report: a directory is not a readable report file.
        self.assertEqual(self.evaluate_paths(self.directory, secret_path, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, self.directory, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, secret_path, self.directory)[0], 1)

        # A non-UTF-8 input is reported as malformed, not raised.
        not_utf8 = self.directory / "not-utf8.json"
        not_utf8.write_bytes(b"\xff\xfe[]")
        status, _, stderr = self.evaluate_paths(not_utf8, secret_path, exceptions_path)
        self.assertEqual(status, 1)
        self.assertIn("error: dependency report: malformed JSON", stderr)
        self.assertEqual(self.evaluate_paths(dependency_path, not_utf8, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, secret_path, not_utf8)[0], 1)

        # Incompatible report roots.
        list_root = self.write("list-root.json", [{"Results": []}])
        self.assertEqual(self.evaluate_paths(list_root, secret_path, exceptions_path)[0], 1)
        object_root = self.write("object-root.json", {})
        self.assertEqual(self.evaluate_paths(object_root, secret_path, exceptions_path)[0], 1)
        self.assertEqual(self.evaluate_paths(dependency_path, object_root, exceptions_path)[0], 1)

        # A report whose whole JSON is null is not a clean report: a null
        # root is structurally incompatible and fails closed, even when the
        # other inputs are clean.
        null_dependency = self.write("null-dependency.json", "null")
        null_secret = self.write("null-secret.json", "null")
        null_exceptions = self.write("null-exceptions.json", "null")
        status, _, stderr = self.evaluate_paths(
            null_dependency, secret_path, exceptions_path
        )
        self.assertEqual(status, 1)
        self.assertIn("dependency report: incompatible report root", stderr)
        self.assertEqual(
            self.evaluate_paths(dependency_path, null_secret, exceptions_path)[0], 1
        )
        self.assertEqual(
            self.evaluate_paths(dependency_path, secret_path, null_exceptions)[0], 1
        )

        # A dependency object without a Results list.
        no_results = self.write("no-results.json", {"SchemaVersion": 2})
        self.assertEqual(self.evaluate_paths(no_results, secret_path, exceptions_path)[0], 1)
        results_not_list = self.write("results-not-list.json", {"Results": {}})
        self.assertEqual(self.evaluate_paths(results_not_list, secret_path, exceptions_path)[0], 1)

        # A vulnerability entry without a Severity.
        severityless = self.write(
            "severityless.json",
            {
                "Results": [
                    {
                        "Target": "app.jar",
                        "Vulnerabilities": [
                            {
                                "VulnerabilityID": "CVE-2099-0001",
                                "PkgName": "sample",
                                "InstalledVersion": "1.0",
                            }
                        ],
                    }
                ]
            },
        )
        self.assertEqual(self.evaluate_paths(severityless, secret_path, exceptions_path)[0], 1)

        # A secret finding without a fingerprint.
        fingerprintless = self.write(
            "fingerprintless.json", [{"RuleID": "generic-api-key"}]
        )
        self.assertEqual(
            self.evaluate_paths(dependency_path, fingerprintless, exceptions_path)[0], 1
        )

    # -- AC4 -------------------------------------------------------------

    def test_exception_scope_and_expiry(self):
        # The exact active exception accepts the finding; the same exception
        # on its expiry date, a different package version, a blank reason
        # and a duplicate ID all reject it.
        finding = dependency_report(vulnerability(severity="HIGH"))
        clean_secret = []
        active = [exception_entry()]

        # Active strictly before the expiry date.
        self.assertEqual(
            self.evaluate(finding, clean_secret, active, today=datetime.date(2030, 1, 1))[0], 0
        )
        # Rejected on the expiry date itself and after it.
        self.assertEqual(
            self.evaluate(finding, clean_secret, active, today=datetime.date(2030, 1, 2))[0], 1
        )
        self.assertEqual(
            self.evaluate(finding, clean_secret, active, today=datetime.date(2030, 6, 1))[0], 1
        )

        # A different installed version does not match the identity.
        other_version = [exception_entry(identifier="CVE-2099-0001:sample:2.0")]
        self.assertEqual(
            self.evaluate(finding, clean_secret, other_version, today=datetime.date(2030, 1, 1))[0],
            1,
        )

        # A different package does not match the identity.
        other_package = [exception_entry(identifier="CVE-2099-0001:other:1.0")]
        self.assertEqual(
            self.evaluate(finding, clean_secret, other_package, today=datetime.date(2030, 1, 1))[0],
            1,
        )

        # A blank reason rejects the entry.
        blank_reason = [exception_entry(reason="   ")]
        self.assertEqual(
            self.evaluate(finding, clean_secret, blank_reason, today=datetime.date(2030, 1, 1))[0],
            1,
        )

        # A duplicate ID rejects the list.
        duplicate = [exception_entry(), exception_entry(reason="Second entry, same ID")]
        status, _, stderr = self.evaluate(
            finding, clean_secret, duplicate, today=datetime.date(2030, 1, 1)
        )
        self.assertEqual(status, 1)
        self.assertIn("duplicate id", stderr)

        # Extra fields reject the entry; so does a non-calendar date.
        extra_field = [
            {
                "id": "CVE-2099-0001:sample:1.0",
                "reason": "Synthetic test fixture",
                "expires": "2030-01-02",
                "owner": "someone",
            }
        ]
        self.assertEqual(
            self.evaluate(finding, clean_secret, extra_field, today=datetime.date(2030, 1, 1))[0],
            1,
        )
        impossible_date = [exception_entry(expires="2030-02-30")]
        self.assertEqual(
            self.evaluate(finding, clean_secret, impossible_date, today=datetime.date(2030, 1, 1))[0],
            1,
        )
        unpadded_date = [exception_entry(expires="2030-1-2")]
        self.assertEqual(
            self.evaluate(finding, clean_secret, unpadded_date, today=datetime.date(2030, 1, 1))[0],
            1,
        )

        # A Gitleaks fingerprint exception works the same way: identified
        # by its fingerprint, active before expiry, rejected on it.
        secret_finding = [{"RuleID": "generic-api-key", "Fingerprint": "synthetic-fingerprint"}]
        fingerprint_exception = [exception_entry(identifier="synthetic-fingerprint")]
        self.assertEqual(
            self.evaluate(
                dependency_report(), secret_finding, fingerprint_exception,
                today=datetime.date(2030, 1, 1),
            )[0],
            0,
        )
        self.assertEqual(
            self.evaluate(
                dependency_report(), secret_finding, fingerprint_exception,
                today=datetime.date(2030, 1, 2),
            )[0],
            1,
        )

    # -- AC6 -------------------------------------------------------------

    def test_secret_diagnostics_are_redacted(self):
        # The synthetic secret marker and source line never reach the
        # captured checker output; only the sanitized fingerprint, severity
        # and disposition appear.
        marker = "SYNTHETIC-SECRET-MARKER-9f3k"
        source_line = f'api_key = "{marker}"'
        secret_finding = {
            "RuleID": "generic-api-key",
            "Fingerprint": "synthetic-fingerprint-7d2",
            "Description": f"Detected a secret containing {marker} in the source.",
            "Match": marker,
            "Secret": marker,
            "StartLine": 7,
            "EndLine": 7,
            "Line": source_line,
            "File": "backend/scripts/tests/never-published.txt",
        }
        dependency = dependency_report(
            vulnerability(vulnerability_id="CVE-2099-0009", severity="CRITICAL")
        )
        status, stdout, stderr = self.evaluate(
            dependency, [secret_finding], [], today=datetime.date(2030, 1, 1)
        )
        self.assertEqual(status, 1)
        captured = stdout + stderr
        self.assertNotIn(marker, captured)
        self.assertNotIn(source_line, captured)
        self.assertNotIn("Detected a secret", captured)
        self.assertNotIn("never-published", captured)
        self.assertIn(
            "secret synthetic-fingerprint-7d2 severity=SECRET disposition=BLOCKED",
            stdout,
        )
        self.assertIn(
            "dependency CVE-2099-0009:sample:1.0 severity=CRITICAL disposition=BLOCKED",
            stdout,
        )


if __name__ == "__main__":
    unittest.main()
