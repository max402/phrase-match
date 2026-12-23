#!/usr/bin/env python3
"""Run the Android acceptance case against the disposable PoC backend (GH-157).

This is a scenario of `./scripts/poc-smoke.sh`: the harness owns the disposable
stack (its own PostgreSQL volume, the Boot JAR, the backend process, the listener
checks and the teardown) and hands this file the backend's base URL as `argv[1]`,
in place of the default two phases. What this scenario adds is the device half:
it routes the *emulator's* loopback to that backend, runs the one instrumentation
case that needs a real backend, and reads the fresh Gradle XML to decide whether
that case really ran.

Run it through the harness, with an emulator already booted and its serial named:

    ANDROID_SERIAL=emulator-5554 ./scripts/poc-smoke.sh scripts/android-backend-acceptance.py

Prerequisites are the harness's plus two:

* `ANDROID_SERIAL` set to an emulator serial (`emulator-5554`). The scenario never
  picks a device and never accepts a physical-device serial; `adb` comes from
  `$ANDROID_HOME/platform-tools/adb` (bare `adb` from `PATH` when `ANDROID_HOME`
  is unset) and every call is scoped to that serial with `-s`.
* A booted API 36 emulator on that serial, and a JDK 21 on the environment Gradle
  inherits — the same prerequisites `android/scripts/test.sh` checks. The scenario
  starts no emulator and stops none: CI owns the emulator's lifetime by launch
  token (see `android/README.md`).

What it does, in order:

1. validate the arguments — a serial of the form `emulator-<port>`, and `argv[1]`
   as an `http://` URL on the IPv4 loopback with a decimal port in 1…65535. A bad
   serial or a host the reverse route cannot serve is refused before anything is
   sent to adb, so a rejected run has changed nothing on the device;
2. `adb reverse --no-rebind tcp:<port> tcp:<port>` — the emulator's loopback port
   is mapped to the same port on the host, so the device reaches the disposable
   backend at exactly the URL the harness printed. `--no-rebind` is what makes a
   port somebody else already mapped an event rather than an overwrite: the
   mapping is *recorded as owned* only after adb actually created it, and the
   `finally` removes exactly that mapping — a run that lost the race removes
   nothing and leaves the other mapping in place;
3. delete the previous connected-test result directory, run `:app:connectedDebugAndroidTest`
   restricted to `BackendAcceptanceTest#healthStoredAndGeneratedAgainstBackend`
   with the backend URL passed as the `phraseMatchBackendUrl` instrumentation
   argument, and require the fresh XML to carry that one class and method with no
   skipped, failure or error child. A nonzero Gradle exit stays a failure even
   when the XML looks green;
4. print exactly one `poc-smoke-evidence:` line — the checks array the harness's
   `--check-evidence` audit reads — naming `android-backend-acceptance` (the case)
   and `android-reverse-cleanup` (the mapping this run created), and exit nonzero
   when either failed.

`argv[1]` is the host base URL and, because the mapping carries the same port on
both sides, the device URL too: the instrumentation argument is the URL the
harness printed, unchanged.
"""

from __future__ import annotations

import importlib.util
import os
import pathlib
import re
import shutil
import subprocess
import sys
import urllib.parse
import xml.etree.ElementTree as ET
from typing import Sequence

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent

# The harness's own evidence half lives at scripts/poc-smoke.py. A hyphen is not
# legal in a module name, so it is loaded from its path — the same way
# scripts/tests/test_poc_smoke.py loads it — rather than duplicating the marker,
# the checks array and the loopback host set here.
POC_SMOKE_PATH = REPO_ROOT / "scripts" / "poc-smoke.py"
_spec = importlib.util.spec_from_file_location("poc_smoke", POC_SMOKE_PATH)
poc_smoke = importlib.util.module_from_spec(_spec)
sys.modules["poc_smoke"] = poc_smoke
_spec.loader.exec_module(poc_smoke)

# The evidence recorder and the check names are poc-smoke.py's: `report-smoke.py`
# and `poc-smoke.py --check-evidence` read this scenario's log exactly as they read
# the default phases'.
MODE = "android-backend-acceptance"
CHECK_ACCEPTANCE = "android-backend-acceptance"
CHECK_CLEANUP = "android-reverse-cleanup"

# The instrumentation argument the acceptance case reads, and the one case this
# scenario is allowed to run.
BACKEND_URL_ARGUMENT = "phraseMatchBackendUrl"
TEST_CLASS = "dev.phrasematch.android.lookup.BackendAcceptanceTest"
TEST_METHOD = "healthStoredAndGeneratedAgainstBackend"

ANDROID_DIR = REPO_ROOT / "android"
GRADLEW = ANDROID_DIR / "gradlew"
# The connected-test report directory `android/scripts/test.sh` refreshes and
# `.github/scripts/report-android-tests.py` reads. AGP writes per-device XML files
# underneath it, so the whole directory is cleared and searched.
CONNECTED_RESULTS_DIR = ANDROID_DIR / "app" / "build" / "outputs" / "androidTest-results" / "connected"

# `emulator-5554` and its port spelled as digits: an adb serial that is not this
# shape is a physical device (or a network adb host), and automated runs never
# touch one.
EMULATOR_SERIAL_PATTERN = re.compile(r"emulator-[0-9]+")
# What adb says when `--no-rebind` refused because the port was mapped already. adb is
# silent when it creates a mapping, and the exact refusal wording has changed between
# releases — `adb: error: cannot rebind existing socket` is what a real adb on an
# emulator-5554 with tcp:18081 already mapped printed, and older builds say "cannot
# bind" / "Address already in use" — so a refusal is matched on several spellings and a
# nonzero exit is refused whatever the wording.
COLLISION_PATTERN = re.compile(
    r"cannot bind|cannot rebind|already in use|address already|existing socket|EADDRINUSE",
    re.IGNORECASE,
)
ADB_CALL_TIMEOUT_SECONDS = 120.0

# The hosts the reverse route can actually serve. Narrower on purpose than
# `poc-smoke.py`'s `LOOPBACK_HOSTS`: `adb reverse` listens on the emulator's IPv4
# loopback and forwards to the adb host's IPv4 loopback, so the app must be pointed at
# `127.0.0.1` (or `localhost`, which resolves there on an emulator). The app's own
# endpoint parser does accept `http://[::1]:…`, and a run aimed at it would reach
# nothing behind the mapping — so it is refused here, with the reason, instead of
# timing out on a health probe nobody answers.
REVERSE_ROUTE_HOSTS = frozenset({"127.0.0.1", "localhost"})


class AcceptanceFailure(Exception):
    """A verdict this scenario cannot earn: what the device, adb or Gradle reported
    is not what the ticket requires."""


def adb_command() -> str:
    """The adb the project uses: `$ANDROID_HOME/platform-tools/adb`, falling back to
    bare `adb` from `PATH` only when `ANDROID_HOME` is unset."""
    home = os.environ.get("ANDROID_HOME", "").strip()
    return str(pathlib.Path(home) / "platform-tools" / "adb") if home else "adb"


def run_adb(adb: str, serial: str, *arguments: str) -> subprocess.CompletedProcess:
    """One adb call, scoped to [serial] with `-s` and capped, returning adb's own
    status and output instead of raising on a nonzero exit."""
    return subprocess.run(
        [adb, "-s", serial, *arguments],
        capture_output=True,
        text=True,
        timeout=ADB_CALL_TIMEOUT_SECONDS,
    )


def selected_serial() -> str:
    """The one emulator this run may touch, read from `ANDROID_SERIAL`.

    Missing and physical-device serials are refused here — before any adb call —
    so a rejected run has changed nothing on any device.
    """
    raw = os.environ.get("ANDROID_SERIAL", "").strip()
    if raw == "":
        raise AcceptanceFailure(
            "ANDROID_SERIAL is not set: this scenario runs on one explicitly selected emulator "
            "serial (ANDROID_SERIAL=emulator-5554) and never picks a device for itself")
    if not EMULATOR_SERIAL_PATTERN.fullmatch(raw):
        raise AcceptanceFailure(
            f"ANDROID_SERIAL={raw!r} is not an emulator serial of the form emulator-<port>: "
            "automated runs never touch a physical device")
    return raw


def selected_backend_url(raw: str) -> tuple[str, int]:
    """Validate the disposable backend's base URL and return it with its port.

    It has to be plain `http` against the loopback the reverse mapping serves, with an
    explicit decimal port in 1…65535: it is the URL the device reaches through that
    mapping, so it doubles as the `phraseMatchBackendUrl` instrumentation argument, and
    `BackendEndpoint.parse` in the app refuses any other shape anyway.
    """
    if raw.strip() == "":
        raise AcceptanceFailure(
            "the disposable backend's base URL is required as argv[1] "
            "(./scripts/poc-smoke.sh passes it; the scenario is not run alone)")
    try:
        parts = urllib.parse.urlsplit(raw)
        port = parts.port
    except ValueError as malformed:
        raise AcceptanceFailure(f"argv[1]={raw!r} is not a usable HTTP URL: {malformed}") from malformed
    if parts.scheme.lower() != "http":
        raise AcceptanceFailure(
            f"argv[1]={raw!r} uses scheme {parts.scheme!r}; the disposable backend is reached over plain http")
    if parts.username is not None or parts.password is not None:
        raise AcceptanceFailure(f"argv[1]={raw!r} carries credentials; the disposable backend's URL does not take any")
    host = parts.hostname or ""
    if host not in REVERSE_ROUTE_HOSTS:
        raise AcceptanceFailure(
            f"argv[1]={raw!r} names host {host!r}; the reverse route serves only the IPv4 loopback "
            f"({', '.join(sorted(REVERSE_ROUTE_HOSTS))}), so the device could not reach anything behind it")
    if port is None:
        raise AcceptanceFailure(
            f"argv[1]={raw!r} names no port; the reverse mapping needs the disposable backend's exact port")
    if not 1 <= port <= 65535:
        raise AcceptanceFailure(
            f"argv[1]={raw!r} names port {port}, which is not a TCP port in 1…65535")
    return raw, port


def create_reverse_mapping(adb: str, serial: str, port: int) -> int:
    """Map the emulator's loopback [port] to the same host port, without rebinding.

    Returns the port whose mapping adb reports as created by this call, which is
    the only thing [remove_reverse_mapping] may then remove. A `--no-rebind`
    refusal — a mapping somebody else made for that port — is a setup failure
    here, and the caller's cleanup removes nothing.
    """
    outcome = run_adb(adb, serial, "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}")
    reported = (outcome.stdout + outcome.stderr).strip()
    if outcome.returncode == 0 and not COLLISION_PATTERN.search(reported):
        return port
    raise AcceptanceFailure(
        f"adb reverse --no-rebind tcp:{port} tcp:{port} on {serial} did not create this run's mapping "
        f"(exit {outcome.returncode}{': ' + poc_smoke.clip(reported) if reported else ''}); "
        f"a mapping this run did not create is left in place")


def remove_reverse_mapping(adb: str, serial: str, port: int) -> tuple[bool, str]:
    """Remove the mapping this run created, and report whether adb agreed."""
    outcome = run_adb(adb, serial, "reverse", "--remove", f"tcp:{port}")
    reported = (outcome.stdout + outcome.stderr).strip()
    if outcome.returncode != 0:
        return False, (
            f"adb reverse --remove tcp:{port} on {serial} exited {outcome.returncode}"
            f"{': ' + poc_smoke.clip(reported) if reported else ''}")
    return True, f"tcp:{port} removed from {serial}"


def clear_previous_results(results_dir: pathlib.Path) -> None:
    """Delete the previous connected-test reports, so what follows is read from a run
    that started empty and not from a pass left behind by an earlier one. A directory
    that was never there — a first run on a fresh checkout — is not a failure."""
    try:
        shutil.rmtree(results_dir)
    except FileNotFoundError:
        return


def run_selected_instrumentation(base_url: str) -> int:
    """Run only the acceptance case, against [base_url], and return Gradle's status.

    `ANDROID_SERIAL` is inherited by Gradle, and AGP restricts the connected test
    and install tasks to it, so the run stays on the serial this scenario validated.
    Gradle's own output goes to this scenario's output, which the harness captures.
    """
    command = [
        str(GRADLEW),
        "--no-daemon",
        ":app:connectedDebugAndroidTest",
        f"-Pandroid.testInstrumentationRunnerArguments.class={TEST_CLASS}#{TEST_METHOD}",
        f"-Pandroid.testInstrumentationRunnerArguments.{BACKEND_URL_ARGUMENT}={base_url}",
    ]
    return subprocess.run(command, cwd=str(ANDROID_DIR)).returncode


def require_passing_case(results_dir: pathlib.Path, class_name: str, method_name: str) -> None:
    """Require the fresh Gradle XML to report [class_name]#[method_name] as one passing case.

    Raises [AcceptanceFailure] when the report directory is missing, when any XML in
    it is malformed, when no `<testcase>` carries this class *and* this method, when
    more than one does, or when the case carries a `<skipped>`, `<failure>` or
    `<error>` child. A suite header's `tests=` count is never consulted: it also
    counts skipped cases and can claim a test no `<testcase>` supports.
    """
    if not results_dir.is_dir():
        raise AcceptanceFailure(f"no Gradle report directory at {results_dir} — the connected test never wrote one")
    reports = sorted(path for path in results_dir.rglob("*.xml") if path.is_file())
    if not reports:
        raise AcceptanceFailure(f"no Gradle XML report under {results_dir}")

    matches: list[tuple[pathlib.Path, ET.Element]] = []
    other_classes: list[str] = []
    for report in reports:
        try:
            root = ET.parse(report).getroot()
        except (ET.ParseError, ValueError) as malformed:
            raise AcceptanceFailure(f"malformed JUnit XML in {report}: {malformed}") from malformed
        for case in root.iter("testcase"):
            if case.get("name") != method_name:
                continue
            classname = case.get("classname") or ""
            if classname != class_name:
                other_classes.append(classname or "<no classname>")
                continue
            matches.append((report, case))

    if not matches:
        appeared = (
            f" — the method appeared only under {', '.join(sorted(set(other_classes)))}"
            if other_classes else "")
        raise AcceptanceFailure(
            f"no <testcase classname={class_name!r} name={method_name!r}> in the fresh Gradle XML under "
            f"{results_dir}{appeared}")
    if len(matches) > 1:
        where = ", ".join(report.name for report, _case in matches)
        raise AcceptanceFailure(
            f"{len(matches)} <testcase> elements report {class_name}#{method_name}, expected exactly one ({where})")

    report, case = matches[0]
    for tag, label in (("failure", "failed"), ("error", "errored")):
        child = case.find(tag)
        if child is not None:
            detail = (child.get("message") or child.text or "").strip()
            raise AcceptanceFailure(
                f"{class_name}#{method_name} {label} in {report.name}"
                f"{': ' + poc_smoke.clip(detail) if detail else ''}")
    skipped = case.find("skipped")
    if skipped is not None:
        detail = (skipped.get("message") or skipped.text or "").strip()
        raise AcceptanceFailure(
            f"{class_name}#{method_name} was skipped in {report.name}"
            f"{': ' + poc_smoke.clip(detail) if detail else ''} — a skipped case is not this scenario's evidence")


def run_acceptance(base_url: str, recorder: poc_smoke.EvidenceRecorder) -> None:
    """Clear the old reports, run the one selected case and require it to have passed.

    Raises [AcceptanceFailure] with everything that went wrong at once — Gradle's
    exit and what the fresh XML did or did not report — because both are part of the
    same verdict. The reverse mapping is removed by the caller, which is what keeps
    the cleanup outcome a check of its own.
    """
    clear_previous_results(CONNECTED_RESULTS_DIR)
    recorder.note(f"cleared the previous connected-test reports under {CONNECTED_RESULTS_DIR}")

    status = run_selected_instrumentation(base_url)
    recorder.note(f"connected test exited {status}")
    problems: list[str] = []
    try:
        require_passing_case(CONNECTED_RESULTS_DIR, TEST_CLASS, TEST_METHOD)
    except AcceptanceFailure as report_problem:
        problems.append(str(report_problem))
    if status != 0:
        # A nonzero Gradle exit is a failure whatever the XML says: the report can
        # look complete because the run stopped before the case it names, or because
        # a task other than the test failed after it.
        problems.append(f"the Gradle connected test exited {status}")
    if problems:
        raise AcceptanceFailure("; ".join(problems))
    # The harness's log audit and the CI reviewer read named case results, not check
    # names: without this line the only result naming this class in the CI / Android log
    # is the ordinary suite's `skipped`, and AC1-AC3 have no passing result to point at.
    # The format is `report-android-tests.py`'s, so this case looks like every other one.
    print(f"Test Case '-[{TEST_CLASS} {TEST_METHOD}]' passed.", flush=True)


def main(argv: Sequence[str]) -> int:
    recorder = poc_smoke.EvidenceRecorder(MODE)
    base_url_argument = argv[1] if len(argv) > 1 else ""

    acceptance_ok = False
    acceptance_detail = ""
    cleanup_ok = True
    cleanup_detail = "no reverse mapping was created by this run, so there was nothing to remove"
    adb = ""
    serial = ""
    mapped_port: int | None = None

    try:
        serial = selected_serial()
        base_url, port = selected_backend_url(base_url_argument)
        recorder.note(f"emulator serial {serial}")
        recorder.note(f"backend base URL {base_url}")
        recorder.note(f"selected case {TEST_CLASS}#{TEST_METHOD}")
        adb = adb_command()
        mapped_port = create_reverse_mapping(adb, serial, port)
        recorder.note(f"reverse mapping created: {serial} tcp:{port} -> host tcp:{port}")
        run_acceptance(base_url, recorder)
        acceptance_ok = True
    except Exception as failure:  # a scenario reports what it saw instead of dying by it
        acceptance_detail = f"{type(failure).__name__}: {failure}"
    finally:
        # Exactly the mapping this run created, and only when it created one: a
        # `--no-rebind` refusal leaves somebody else's mapping on the device and this
        # run's cleanup with nothing to remove. A removal adb will not confirm is a
        # failed check, never an exception that would skip the evidence line.
        if mapped_port is not None:
            try:
                cleanup_ok, cleanup_detail = remove_reverse_mapping(adb, serial, mapped_port)
            except Exception as failure:
                cleanup_ok, cleanup_detail = False, f"{type(failure).__name__}: {failure}"

    recorder.record(CHECK_ACCEPTANCE, "pass" if acceptance_ok else "fail", acceptance_detail)
    recorder.record(CHECK_CLEANUP, "pass" if cleanup_ok else "fail", cleanup_detail)
    ok = acceptance_ok and cleanup_ok
    recorder.emit(ok)
    return 0 if ok else 1


if __name__ == "__main__":
    # The harness invokes a scenario as `python3 <scenario> <backend-url>`, and `main`
    # is documented against that full argv: the base URL sits at argv[1], the way it
    # sits in the process a caller actually started.
    sys.exit(main(sys.argv))
