#!/usr/bin/env python3
"""Security results policy checker for the CI / Backend job (#174).

Reads the fresh Trivy dependency report and Gitleaks secret report produced
by the CI / Backend job, applies the committed exception list, and reports
sanitized dispositions. Standard library only.

Contract:
  check_results(dependency_report, secret_report, exceptions, today) -> int
    Returns 0 when both reports are valid and no blocking finding remains,
    and 1 for blocking findings or invalid required input. An exception is
    active only strictly before its expiry date; ``today`` is the UTC
    calendar date in production.
  main(argv) -> int
    argv[1], argv[2] and argv[3] are the dependency report path, the secret
    report path and the exception list path, in that order.

Sanitization: only finding identifiers, severities and dispositions are
printed. Source lines, matched secret values and the raw secret reports
never reach the log. Scanner execution errors are kept distinguishable from
report-validation errors: a scanner that fails to run fails its own CI step
before this checker sees anything, while this checker reports every invalid
or missing required input as an ``error:`` diagnostic and fails closed.
"""

from __future__ import annotations

import datetime
import json
import pathlib
import re
import sys

BLOCKING_SEVERITIES = frozenset({"HIGH", "CRITICAL"})
SECRET_SEVERITY = "SECRET"

_DISPOSITION_BLOCKED = "BLOCKED"
_DISPOSITION_EXEMPTED = "EXEMPTED"
_DISPOSITION_IGNORED = "IGNORED"

_EXCEPTION_FIELDS = frozenset({"id", "reason", "expires"})
_EXACT_CALENDAR_DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_VULNERABILITY_FIELDS = ("VulnerabilityID", "PkgName", "InstalledVersion", "Severity")

# Sentinel for "this input failed to parse and an error was recorded". It is
# distinct from every JSON value — including ``null`` — so a report whose
# whole content is ``null`` reaches the loaders' root type checks instead of
# being mistaken for a parse failure, and a null root fails closed as
# structurally incompatible rather than counting as a clean pass.
_PARSE_FAILED = object()


def _dependency_identity(vulnerability_id: str, package: str, version: str) -> str:
    """The committed exception ID for a dependency finding."""
    return f"{vulnerability_id}:{package}:{version}"


def _parse_expiry(value: str) -> datetime.date:
    if not _EXACT_CALENDAR_DATE.match(value):
        raise ValueError("expires is not an ISO calendar date (YYYY-MM-DD)")
    return datetime.date.fromisoformat(value)


def _read_json(path: pathlib.Path, label: str, errors: list[str]):
    """Parse one required JSON input, appending a sanitized error and
    returning ``_PARSE_FAILED`` when the input is missing, unreadable or
    malformed. A parsed value — including ``null`` — is returned as is."""
    try:
        text = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        errors.append(f"{label}: missing")
        return _PARSE_FAILED
    except OSError:
        errors.append(f"{label}: unreadable")
        return _PARSE_FAILED
    except UnicodeDecodeError:
        errors.append(f"{label}: malformed JSON")
        return _PARSE_FAILED
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        errors.append(f"{label}: malformed JSON")
        return _PARSE_FAILED


def load_exceptions(path: pathlib.Path, errors: list[str]):
    """Return {id: expiry date} for the committed exception list, or None
    when the list is missing, unreadable, malformed or contains an invalid
    or duplicate entry."""
    document = _read_json(path, "exception list", errors)
    if document is _PARSE_FAILED:
        return None
    if not isinstance(document, list):
        errors.append("exception list: incompatible report root (expected a list)")
        return None
    exceptions: dict[str, datetime.date] = {}
    for index, entry in enumerate(document):
        label = f"exception list entry {index}"
        if not isinstance(entry, dict):
            errors.append(f"{label}: expected an object")
            return None
        if set(entry) != _EXCEPTION_FIELDS:
            errors.append(f"{label}: expected exactly the fields id, reason and expires")
            return None
        identifier = entry["id"]
        reason = entry["reason"]
        expires = entry["expires"]
        if not isinstance(identifier, str) or not identifier.strip():
            errors.append(f"{label}: id must be a nonblank string")
            return None
        if not isinstance(reason, str) or not reason.strip():
            errors.append(f"{label}: reason must be a nonblank string")
            return None
        if not isinstance(expires, str):
            errors.append(f"{label}: expires must be an ISO calendar date string")
            return None
        try:
            expiry = _parse_expiry(expires)
        except ValueError as exc:
            errors.append(f"{label}: {exc}")
            return None
        if identifier in exceptions:
            errors.append(f"{label}: duplicate id {identifier}")
            return None
        exceptions[identifier] = expiry
    return exceptions


def load_dependency_findings(path: pathlib.Path, errors: list[str]):
    """Return [(identity, severity)] from a Trivy JSON report, or None when
    the report is missing, unreadable, malformed or structurally
    incompatible. A Results entry whose Vulnerabilities key is absent or
    null contributes no findings."""
    document = _read_json(path, "dependency report", errors)
    if document is _PARSE_FAILED:
        return None
    if not isinstance(document, dict):
        errors.append("dependency report: incompatible report root (expected an object)")
        return None
    results = document.get("Results")
    if not isinstance(results, list):
        errors.append("dependency report: missing or non-list Results")
        return None
    findings: list[tuple[str, str]] = []
    for result_index, result in enumerate(results):
        if not isinstance(result, dict):
            errors.append(f"dependency report: Results entry {result_index} is not an object")
            return None
        vulnerabilities = result.get("Vulnerabilities")
        if vulnerabilities is None:
            continue
        if not isinstance(vulnerabilities, list):
            errors.append(
                f"dependency report: Results entry {result_index} has a non-list Vulnerabilities"
            )
            return None
        for vulnerability_index, vulnerability in enumerate(vulnerabilities):
            label = (
                f"dependency report: Results[{result_index}]"
                f".Vulnerabilities[{vulnerability_index}]"
            )
            if not isinstance(vulnerability, dict):
                errors.append(f"{label}: expected an object")
                return None
            for field in _VULNERABILITY_FIELDS:
                value = vulnerability.get(field)
                if not isinstance(value, str) or not value:
                    errors.append(f"{label}: {field} must be a nonblank string")
                    return None
            findings.append(
                (
                    _dependency_identity(
                        vulnerability["VulnerabilityID"],
                        vulnerability["PkgName"],
                        vulnerability["InstalledVersion"],
                    ),
                    vulnerability["Severity"].strip().upper(),
                )
            )
    return findings


def load_secret_findings(path: pathlib.Path, errors: list[str]):
    """Return [fingerprint] from a Gitleaks JSON report, or None when the
    report is missing, unreadable, malformed or structurally incompatible.
    An empty list is a clean secret report."""
    document = _read_json(path, "secret report", errors)
    if document is _PARSE_FAILED:
        return None
    if not isinstance(document, list):
        errors.append("secret report: incompatible report root (expected a list)")
        return None
    fingerprints: list[str] = []
    for index, finding in enumerate(document):
        if not isinstance(finding, dict):
            errors.append(f"secret report: finding {index} is not an object")
            return None
        fingerprint = finding.get("Fingerprint")
        if not isinstance(fingerprint, str) or not fingerprint.strip():
            errors.append(f"secret report: finding {index} has no nonblank Fingerprint")
            return None
        fingerprints.append(fingerprint)
    return fingerprints


def check_results(
    dependency_report: pathlib.Path,
    secret_report: pathlib.Path,
    exceptions: pathlib.Path,
    today: datetime.date,
) -> int:
    """Evaluate one fresh scan pair against the exception list.

    Returns 0 when both reports are valid and no blocking finding remains,
    and 1 for blocking findings or invalid required input.
    """
    errors: list[str] = []
    exception_expiry = load_exceptions(exceptions, errors)
    dependency_findings = load_dependency_findings(dependency_report, errors)
    secret_findings = load_secret_findings(secret_report, errors)

    blocked = 0
    exempted = 0
    ignored = 0

    if dependency_findings is not None:
        for identity, severity in dependency_findings:
            expiry = (exception_expiry or {}).get(identity)
            if severity in BLOCKING_SEVERITIES:
                if expiry is not None and today < expiry:
                    disposition = _DISPOSITION_EXEMPTED
                    exempted += 1
                else:
                    disposition = _DISPOSITION_BLOCKED
                    blocked += 1
            else:
                disposition = _DISPOSITION_IGNORED
                ignored += 1
            print(f"dependency {identity} severity={severity} disposition={disposition}")

    if secret_findings is not None:
        for fingerprint in secret_findings:
            expiry = (exception_expiry or {}).get(fingerprint)
            if expiry is not None and today < expiry:
                disposition = _DISPOSITION_EXEMPTED
                exempted += 1
            else:
                disposition = _DISPOSITION_BLOCKED
                blocked += 1
            print(f"secret {fingerprint} severity={SECRET_SEVERITY} disposition={disposition}")

    for message in errors:
        print(f"error: {message}", file=sys.stderr)

    if errors or blocked:
        print(
            f"FAIL: {blocked} blocking, {exempted} exempted, "
            f"{ignored} ignored, {len(errors)} invalid input"
        )
        return 1
    print(f"PASS: {blocked} blocking, {exempted} exempted, {ignored} ignored")
    return 0


def main(argv: list[str]) -> int:
    if len(argv) != 4:
        print(
            "usage: check-security-results.py DEPENDENCY_REPORT SECRET_REPORT EXCEPTIONS",
            file=sys.stderr,
        )
        return 1
    today = datetime.datetime.now(datetime.timezone.utc).date()
    return check_results(
        pathlib.Path(argv[1]),
        pathlib.Path(argv[2]),
        pathlib.Path(argv[3]),
        today,
    )


if __name__ == "__main__":
    sys.exit(main(sys.argv))
