#!/usr/bin/env python3
"""Report the individual results of a fresh iOS result bundle (#208).

Usage (repository root):

    python3 .github/scripts/report-ios-tests.py ios/.build/TestResults/all.xcresult \\
        PhraseMatchTests PhraseMatchUITests

The names after the bundle are the test targets that must have run; without
any, only PhraseMatchTests is reported.

Reads the result bundle through Xcode's xcresulttool ``test-results tests``
JSON interface, walks its test hierarchy, and prints one XCTest-format
outcome line per executed case of those targets, carrying the source suite
and method identifiers rather than a Swift Testing display label:

    Test Case '-[PhraseMatchTests.SQLiteCardStoreTests reopeningPreservesCachedCardAndSubmissionOrder]' passed (0.044 seconds).

The native xcodebuild output for Swift Testing names only display labels
("✔ Test "LookupRequest encodes …" passed"), so these lines are the single
canonical result per case: no case is printed twice in two formats.

Exit status: 0 when every named target has at least one executed case and none
failed; 1 for a failed case, a target with zero executed cases, or any
extraction error (missing or unreadable bundle, xcresulttool failure,
undecodable JSON). Suite nodes and skipped cases are never counted as
executed; cases of a target that was not named are neither reported nor
counted.
"""

import json
import pathlib
import subprocess
import sys

DEFAULT_TARGETS = ("PhraseMatchTests",)
_BUNDLE_TYPES = ("Unit test bundle", "UI test bundle")

# xcresulttool result words mapped to the XCTest outcome words, in the
# order the mapping is consulted. Anything not Passed or Skipped (Failed,
# Expected Failure, an unknown future word) is reported as failed.
_OUTCOME_BY_RESULT = {"Passed": "passed", "Skipped": "skipped"}


def _outcome_of(node: dict) -> str:
    return _OUTCOME_BY_RESULT.get(str(node.get("result")), "failed")


def _source_identifiers(node: dict, ancestors: list) -> tuple:
    """The source (suite, method) pair for one Test Case node.

    ``nodeIdentifier`` carries it for Swift Testing cases
    ("SQLiteCardStoreTests/reopeningPreservesCachedCardAndSubmissionOrder()"),
    and a bare ``nodeIdentifier`` may carry only the method identifier. The
    case's ``nodeIdentifierURL`` ("test://…/SQLiteCardStoreTests/
    reopeningPreservesCachedCardAndSubmissionOrder()") names both in turn,
    and without any identifier on the case, the nearest ancestor that carries
    an identifier — a suite's ``nodeIdentifierURL`` names its source type —
    provides the suite. The case's display ``name`` is never used as the
    method: a missing source method identifier is reported by ``report_tests``.
    """
    identifier = node.get("nodeIdentifier")
    if isinstance(identifier, str) and "/" in identifier:
        suite, _, method = identifier.rpartition("/")
        return suite, method.removesuffix("()")
    method = identifier if isinstance(identifier, str) else ""
    suite = ""
    url = node.get("nodeIdentifierURL")
    if isinstance(url, str) and url.startswith("test://"):
        components = url[len("test://"):].rstrip("/").split("/")
        if len(components) >= 2:
            suite = components[-2]
            method = components[-1]
    if not suite:
        for ancestor in ancestors:
            ancestor_url = ancestor.get("nodeIdentifierURL")
            if isinstance(ancestor_url, str) and ancestor_url.startswith("test://"):
                suite = ancestor_url.rstrip("/").rpartition("/")[2]
    return suite, method.removesuffix("()")


def _iter_cases(nodes, bundle_name, ancestors, targets):
    """Walk the hierarchy, yielding (case node, bundle name, ancestors) for
    Test Case leaves that belong to one of the target bundles.

    Suite nodes ("Test Plan", "Unit test bundle", "Test Suite") are containers,
    never cases: they are walked, not yielded. A bundle node that is not a
    target drops its whole subtree from the report.
    """
    for node in nodes or []:
        if not isinstance(node, dict):
            continue
        node_type = node.get("nodeType")
        if node_type in _BUNDLE_TYPES:
            yield from _iter_cases(node.get("children"), node.get("name"), ancestors + [node], targets)
        elif bundle_name in targets and node_type == "Test Case":
            yield node, bundle_name, ancestors + [node]
            yield from _iter_cases(node.get("children"), bundle_name, ancestors + [node], targets)
        else:
            yield from _iter_cases(node.get("children"), bundle_name, ancestors + [node], targets)


def _format_line(bundle_name: str, suite: str, method: str, outcome: str, node: dict) -> str:
    line = "Test Case '-[%s.%s %s]' %s" % (bundle_name, suite, method, outcome)
    duration = node.get("durationInSeconds")
    if isinstance(duration, (int, float)) and not isinstance(duration, bool):
        line += " (%.3f seconds)" % duration
    return line + "."


def report_tests(document: dict, targets=DEFAULT_TARGETS) -> int:
    """Report every executed case of ``targets`` in ``document``.

    Returns 0 when every target executed at least one case with no failures, 1
    for a failed case or a target without results.
    """
    nodes = document.get("testNodes") if isinstance(document, dict) else None
    if not isinstance(nodes, list):
        print("error: the extracted document carries no testNodes list", file=sys.stderr)
        return 1

    counts = {target: {"passed": 0, "failed": 0, "skipped": 0} for target in targets}
    for case, bundle_name, ancestors in _iter_cases(nodes, None, [], targets):
        outcome = _outcome_of(case)
        suite, method = _source_identifiers(case, ancestors)
        if not method or method == "<unnamed>" or " " in method:
            print("error: case %r has no source method identifier" % (case.get("name"),),
                  file=sys.stderr)
            return 1
        print(_format_line(bundle_name, suite, method, outcome, case))
        counts[bundle_name][outcome] += 1

    status = 0
    for target, count in counts.items():
        executed = count["passed"] + count["failed"]
        print("Executed %d %s cases: %d passed, %d failed, %d skipped"
              % (executed, target, count["passed"], count["failed"], count["skipped"]))
        if executed == 0:
            print("error: the result bundle holds no executed %s case" % target, file=sys.stderr)
        if executed == 0 or count["failed"]:
            status = 1
    return status


# Both spellings of the same interface across Xcode releases: the direct
# ``test-results tests`` form and the ``get test-results tests`` form. The
# first one that yields decodable JSON wins.
_EXTRACT_FORMS = (
    ("test-results", "tests", "--result-bundle-path"),
    ("get", "test-results", "tests", "--path"),
)


def _extract(bundle: pathlib.Path):
    """Run xcresulttool's tests JSON interface against the bundle.

    Returns the decoded document, or None after reporting every failed form.
    """
    if not bundle.exists():
        print("error: result bundle %s does not exist" % bundle, file=sys.stderr)
        return None
    problems = []
    for form in _EXTRACT_FORMS:
        command = ["xcrun", "xcresulttool", *form, str(bundle), "--format", "json"]
        try:
            completed = subprocess.run(command, capture_output=True, text=True)
        except OSError as error:
            problems.append("could not run xcresulttool: %s" % error)
            continue
        if completed.returncode != 0:
            problems.append(
                "xcresulttool %s exited %d: %s"
                % (" ".join(form), completed.returncode, completed.stderr.strip() or "<no stderr>")
            )
            continue
        try:
            return json.loads(completed.stdout)
        except ValueError as error:
            problems.append("xcresulttool %s output is not JSON: %s" % (" ".join(form), error))
    print("error: could not extract the tests JSON from %s: %s" % (bundle, "; ".join(problems)),
          file=sys.stderr)
    return None


def main(argv) -> int:
    if len(argv) < 2:
        print("usage: %s <result bundle path (.xcresult)> [test target ...]" % pathlib.Path(argv[0]).name,
              file=sys.stderr)
        return 1
    document = _extract(pathlib.Path(argv[1]))
    if document is None:
        return 1
    return report_tests(document, tuple(argv[2:]) or DEFAULT_TARGETS)


if __name__ == "__main__":
    sys.exit(main(sys.argv))
