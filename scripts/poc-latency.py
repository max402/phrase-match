#!/usr/bin/env python3
"""The offline first-useful lookup latency baseline (poc-plan §6, T-017 / GH-39).

This file is a scenario of `./scripts/poc-smoke.sh`, run the way the harness runs
every custom scenario:

    ./scripts/poc-smoke.sh scripts/poc-latency.py

The harness supplies the backend's base URL as argv[1] and exports
`PHRASEMATCH_SMOKE_COMPOSE_PROJECT` naming the disposable Compose project it
claimed, because the cold cohort's fixture reset may only delete inside that
project's database. The scenario measures the 1,000 ms first-useful gate of
poc-plan §6 on the warmed local stack, in two cohorts measured separately:

- **stored** — fixture hits on the two curated seeds, alternated. Every
  submission of a seed is a stored hit (`accepted → complete`,
  `servedFrom: "stored"`), and the complete stored card *is* the useful result
  for the sample.
- **cold** — the one generatable phrase, a fake miss. Before *every* cold
  submission, warm-ups included, only the designated generated fixture card and
  its linked history are deleted inside the harness's Compose project, outside
  the timed interval. A cold sample must carry the generated sequence
  (`accepted → preview → complete`) with `servedFrom: "generated"`, and its
  useful result is the preview.

Each cohort runs five warm-up submissions followed by thirty serial measured
submissions. One monotonic clock starts at request submission and stops when
the useful event (the preview for a cold sample, the complete card for a stored
sample) and the terminal `complete` have been *parsed* — header arrival and
`accepted` do not count (§6). Every sample is checked for its expected event
order, `servedFrom` value and terminal event; any sample error, or a
nearest-rank p95 for first-useful content above 1,000 ms in either cohort,
fails the gate. p50 and p95 are reported in milliseconds for both first useful
and completion, per cohort, together with the counts, the failures and the
hardware the numbers were measured on.

Like every scenario, this file ends by printing one evidence line —
`poc-smoke-evidence: {"checks": ...}` — as its last line, so the harness can
audit the captured output against the exit status. The measurement pieces that
need no backend (the nearest-rank percentile, the gate boundary, the
accepted-only sample, the reset scoping) are unit-tested in
`scripts/tests/test_poc_latency.py`.
"""

from __future__ import annotations

import importlib.util
import json
import math
import os
import platform
import re
import socket
import subprocess
import sys
import time
import unicodedata
from pathlib import Path
from typing import Any, Callable, Optional, Sequence

SCRIPT_DIR = Path(__file__).resolve().parent


def _load_poc_smoke():
    """Load the T-016 harness's Python half from its path — a hyphen is not a module name."""
    spec = importlib.util.spec_from_file_location("poc_smoke", SCRIPT_DIR / "poc-smoke.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules["poc_smoke"] = module
    spec.loader.exec_module(module)
    return module


poc_smoke = _load_poc_smoke()

MODE = "poc-latency"

# poc-plan §6's protocol counts, and the gate this run decides.
WARM_UP_SUBMISSIONS = 5
MEASURED_SUBMISSIONS = 30
FIRST_USEFUL_GATE_MS = 1000.0

# The two cohorts and what each sample of one must carry (§4's frame table, §6's
# protocol). The useful event is what the 1,000 ms gate measures to: the preview
# on a cold miss, the complete stored card on a hit.
COHORT_SPEC = {
    "stored": {"events": ("accepted", "complete"), "useful_event": "complete", "served_from": "stored"},
    "cold": {"events": ("accepted", "preview", "complete"), "useful_event": "preview", "served_from": "generated"},
}

# The stored cohort alternates the two curated seeds; both are fixture hits.
STORED_PHRASES = (
    (poc_smoke.PHRASE_SEED_TIGHTEN, poc_smoke.SEED_TIGHTEN_FIXTURE),
    (poc_smoke.PHRASE_SEED_DIRTY_LAUNDRY, poc_smoke.SEED_DIRTY_LAUNDRY_FIXTURE),
)


class SmokeFailure(poc_smoke.SmokeFailure):
    """This scenario's verdicts: what the stack did disagrees with §6's protocol."""


# --------------------------------------------------------------------------------------
# §3's canonical key, and the fixture reset it scopes
# --------------------------------------------------------------------------------------

# Java's `White_Space` class, as `PhraseNormalization` documents it: not `\s`, not
# `Character.isWhitespace`. ASCII space is in the class too — a run of two spaces
# collapses to one, as the contract tests pin for `\p{White_Space}` — while NBSP and
# NEL collapse and ZWSP and BOM do not.
UNICODE_WHITESPACE_RUN = re.compile(
    "[\\u0009-\\u000d\\u0020\\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000]+"
)


def canonical_key(value: str) -> str:
    """§3's normalization as the backend's `PhraseNormalization.normalize` defines it:
    NFC, collapse every Unicode whitespace run to one space, trim, lowercase, NFC."""
    collapsed = UNICODE_WHITESPACE_RUN.sub(" ", unicodedata.normalize("NFC", value))
    return unicodedata.normalize("NFC", collapsed.strip(" ").lower())


def fixture_key() -> str:
    """The stored key of the designated generated fixture card.

    The reset scopes its delete to this key and to `origin = 'generated'`, so the
    key must be exactly what the backend stores for the submitted phrase — the
    constant only qualifies if it is already in canonical form — and must not
    carry a quote or a control character into the SQL literal it is embedded in.
    """
    phrase = poc_smoke.PHRASE_FAKE_GENERATED
    key = canonical_key(phrase)
    if key != phrase:
        raise SmokeFailure(f"the generatable phrase {phrase!r} is not in canonical form ({key!r}); the reset key must be the stored key")
    if "'" in key or any(ord(character) < 32 for character in key):
        raise SmokeFailure(f"the reset key {key!r} cannot be embedded in a SQL string literal")
    return key


FIXTURE_KEY = fixture_key()


def fixture_reset_sql(key: str = FIXTURE_KEY) -> str:
    """The reset as SQL: the designated generated fixture card, and only its history.

    The unique `(source_language, normalized_phrase)` key admits at most one card,
    so the key selects the designated fixture card and nothing else; the history
    delete reaches exactly the rows linked to that card, and the `origin` guard
    keeps even the key from removing an authored card if one ever shared it. The
    history rows go first so the delete does not depend on the schema's cascade —
    "and its linked history" is part of §6's protocol, not a detail of it.
    """
    if not key or key != canonical_key(key) or "'" in key or any(ord(character) < 32 for character in key):
        raise SmokeFailure(f"the reset key {key!r} is not a canonical phrase safe for a SQL literal")
    select = f"SELECT id FROM card_documents WHERE source_language = 'ru' AND normalized_phrase = '{key}' AND origin = 'generated'"
    return (
        f"DELETE FROM lookup_history WHERE card_id IN ({select}); "
        f"DELETE FROM card_documents WHERE source_language = 'ru' AND normalized_phrase = '{key}' AND origin = 'generated'"
    )


def fixture_reset_command(project: str, key: str = FIXTURE_KEY) -> list[str]:
    """psql inside the disposable project the harness claimed — never through a host port.

    Same shape as the T-016 reset: `exec -p <project>` reaches the container of
    the project named on this command line, which is the only database this run
    may write to, and `ON_ERROR_STOP` turns a refused statement into a nonzero
    exit instead of a warning psql shrugs off.
    """
    return [
        "docker", "compose", "-p", project, "-f", str(poc_smoke.COMPOSE_FILE),
        "exec", "-T", poc_smoke.COMPOSE_DB_SERVICE,
        "psql", "-v", "ON_ERROR_STOP=1", "-q", "-U", poc_smoke.DATABASE_USER, "-d", poc_smoke.DATABASE_NAME,
        "-c", fixture_reset_sql(key),
    ]


def run_fixture_reset(project: str, key: str = FIXTURE_KEY) -> None:
    """Run the reset, and report whatever docker or the database answered badly."""
    try:
        completed = subprocess.run(
            fixture_reset_command(project, key), capture_output=True, text=True, timeout=poc_smoke.RESET_TIMEOUT_SECONDS
        )
    except FileNotFoundError as failure:
        raise SmokeFailure(f"the fixture-only reset could not run docker: {failure}") from failure
    except subprocess.TimeoutExpired:
        raise SmokeFailure(f"the fixture-only reset for {key!r} did not answer within {poc_smoke.RESET_TIMEOUT_SECONDS}s")
    if completed.returncode != 0:
        # One line, because the verdict this failure becomes is one line of the
        # scenario's captured evidence.
        detail = poc_smoke.clip(" ".join((completed.stderr or completed.stdout).split()))
        raise SmokeFailure(f"the fixture-only reset for {key!r} exited {completed.returncode}: {detail}")


# --------------------------------------------------------------------------------------
# One timed lookup
# --------------------------------------------------------------------------------------


class TimedReading:
    """One lookup stream read to its end, with a monotonic mark for every event.

    `submitted_at` is the monotonic instant the request was handed to the socket;
    `marks` maps each event name that was dispatched to the monotonic instant its
    frame had been parsed (§6: measure to *parsed* content, ignoring header
    arrival and `accepted`). The first occurrence of a name wins.
    """

    __slots__ = ("events", "tail", "stopped_on", "submitted_at", "marks")

    def __init__(self, events, tail, stopped_on, submitted_at, marks) -> None:
        self.events = events
        self.tail = tail
        self.stopped_on = stopped_on
        self.submitted_at = submitted_at
        self.marks = marks

    def names(self) -> list[str]:
        return [event.name for event in self.events]

    def payload(self, name: str) -> dict[str, Any]:
        for event in self.events:
            if event.name == name:
                return event.data
        raise SmokeFailure(f"the stream carried no {name} event, only {self.names()}")


class TimedBackendClient(poc_smoke.BackendClient):
    """The §4 lookup client with per-event timestamps, on the same framing code.

    The read loop is `BackendClient.lookup`'s minus the interruption and plus the
    marks: every frame the parser dispatches is stamped the instant `feed` (or the
    end-of-stream flush) has parsed it, which is the event §6's metric stops at.
    """

    def lookup_timed(self, phrase: str) -> TimedReading:
        body = json.dumps(
            {"phrase": phrase, "sourceLanguage": "ru", "targetLanguages": ["de", "en"]},
            ensure_ascii=False,
        ).encode("utf-8")
        headers = {
            "Accept": "text/event-stream",
            "Content-Type": "application/json",
            "Content-Length": str(len(body)),
        }
        deadline = time.monotonic() + poc_smoke.STREAM_DEADLINE_SECONDS
        submitted_at = time.monotonic()
        connection, response = self._request(
            "POST", "/api/v1/lookups", body=body, headers=headers, timeout=poc_smoke.STREAM_DEADLINE_SECONDS
        )
        try:
            self._require_event_stream(response, phrase)
            parser = poc_smoke.SseParser()
            events: list = []
            marks: dict[str, float] = {}
            stopped_on = "eof"
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    stopped_on = "deadline"
                    break
                if connection.sock is not None:
                    connection.sock.settimeout(remaining)
                try:
                    chunk = response.read1(poc_smoke.READ_CHUNK_BYTES)
                except (TimeoutError, socket.timeout):
                    stopped_on = "deadline"
                    break
                if not chunk:
                    break
                fresh = parser.feed(chunk)
                events.extend(fresh)
                if fresh:
                    now = time.monotonic()
                    for event in fresh:
                        marks.setdefault(event.name, now)
            at_end, tail = parser.close()
            events.extend(at_end)
            if at_end:
                now = time.monotonic()
                for event in at_end:
                    marks.setdefault(event.name, now)
            return TimedReading(events, tail, stopped_on, submitted_at, marks)
        finally:
            connection.close()


def check_sample(reading: TimedReading, cohort: str, expected_content: dict[str, Any], label: str) -> None:
    """§6's per-trial assertions: expected event order, `servedFrom` and terminal event.

    A sample that disagrees is a sample error — the gate fails on those, so this
    raises rather than records. The stored sample's useful result is its complete
    card; the cold sample additionally requires its useful preview.
    """
    spec = COHORT_SPEC[cohort]
    if reading.tail is not None:
        raise SmokeFailure(f"{label}: the stream ended incomplete: {reading.tail} (stopped on {reading.stopped_on})")
    names = reading.names()
    expected = list(spec["events"])
    if names != expected:
        raise SmokeFailure(
            f"{label}: the stream carried {names}, expected {expected} — the {cohort} cohort's expected event order "
            f"ends on its terminal event {expected[-1]!r}"
        )
    terminals = [name for name in names if name in poc_smoke.TERMINAL_EVENTS]
    if terminals != ["complete"]:
        raise SmokeFailure(f"{label}: the terminal events are {terminals}, expected exactly ['complete']")
    complete = reading.payload("complete")
    if not isinstance(complete, dict) or set(complete) != {"card", "servedFrom"}:
        raise SmokeFailure(f"{label}: the complete payload fields are {sorted(complete) if isinstance(complete, dict) else complete!r}")
    if complete["servedFrom"] != spec["served_from"]:
        raise SmokeFailure(
            f"{label}: the sample was served from {complete['servedFrom']!r}, expected {spec['served_from']!r} "
            f"for the {cohort} cohort"
        )
    if cohort == "cold":
        poc_smoke.require_valid_preview(reading.payload("preview"))
    card = poc_smoke.require_valid_card(complete["card"], label)
    if card["content"] != expected_content:
        raise SmokeFailure(f"{label}: the served card is not the expected fixture content")


class SampleRecord:
    """One submission's outcome: its timings when it parsed, or its error."""

    __slots__ = ("cohort", "phase", "number", "phrase", "first_useful_ms", "complete_ms", "event_names", "error")

    def __init__(self, cohort: str, phase: str, number: int, phrase: str) -> None:
        self.cohort = cohort
        self.phase = phase
        self.number = number
        self.phrase = phrase
        self.first_useful_ms: Optional[float] = None
        self.complete_ms: Optional[float] = None
        self.event_names: list[str] = []
        self.error: Optional[str] = None

    def describe(self) -> str:
        where = f"{self.cohort} {self.phase} {self.number}"
        if self.error is not None:
            return f"{where} {self.phrase!r}: {self.error}"
        return (
            f"{where} {self.phrase!r}: first-useful {self.first_useful_ms:.1f} ms, "
            f"complete {self.complete_ms:.1f} ms"
        )


class CohortReport:
    """One cohort's warm-ups, measured samples, and reset outcomes."""

    def __init__(self, name: str) -> None:
        self.name = name
        self.warm_up: list[SampleRecord] = []
        self.measured: list[SampleRecord] = []
        self.reset_errors: list[str] = []
        self.reset_count = 0

    def add(self, record: SampleRecord) -> None:
        (self.warm_up if record.phase == "warm-up" else self.measured).append(record)

    def sample_errors(self) -> list[str]:
        return [record.describe() for record in (*self.warm_up, *self.measured) if record.error is not None]

    def all_errors(self) -> list[str]:
        return [*self.reset_errors, *self.sample_errors()]

    def usable(self, field: str) -> list[float]:
        """The measured samples' millisecond values for one field, errors excluded."""
        return [
            getattr(record, field)
            for record in self.measured
            if record.error is None and getattr(record, field) is not None
        ]

    def percentile(self, field: str, p: float) -> Optional[float]:
        values = self.usable(field)
        return nearest_rank_percentile(values, p) if values else None


# --------------------------------------------------------------------------------------
# The statistics the gate is decided on
# --------------------------------------------------------------------------------------


def nearest_rank_percentile(values: Sequence[float], percentile: float) -> float:
    """The nearest-rank percentile: the one-based index `ceil(p*n)` of the sorted sample.

    The epsilon absorbs binary floating-point noise in `p*n` so that a mathematically
    exact integer rank is not pushed to the next sample by a product like
    0.07*100 = 7.000000000000001; it is far below any millisecond resolution that
    matters here.
    """
    if not 0.0 < percentile <= 1.0:
        raise ValueError(f"the percentile must be in (0, 1], got {percentile!r}")
    ordered = sorted(values)
    count = len(ordered)
    if count == 0:
        raise ValueError("the nearest-rank percentile needs at least one sample")
    index = math.ceil(percentile * count - 1e-9)
    return ordered[index - 1]


def cohort_gate_problems(report: CohortReport) -> list[str]:
    """§6's gate for one cohort: any sample error, or a first-useful p95 above 1,000 ms."""
    problems = [f"{report.name}: {error}" for error in report.all_errors()]
    values = report.usable("first_useful_ms")
    if not values:
        problems.append(f"{report.name}: no usable first-useful samples for the p95 gate")
        return problems
    p95 = nearest_rank_percentile(values, 0.95)
    if p95 > FIRST_USEFUL_GATE_MS:
        problems.append(
            f"{report.name}: first-useful p95 {p95:.1f} ms is above the {FIRST_USEFUL_GATE_MS:.0f} ms gate"
        )
    return problems


def hardware_description() -> str:
    return (
        f"{platform.platform()} on {platform.machine()}, {os.cpu_count() or '?'} CPUs, "
        f"Python {platform.python_version()}"
    )


# --------------------------------------------------------------------------------------
# Running the protocol
# --------------------------------------------------------------------------------------


class LatencyRun:
    """The two cohorts, run serially against one warmed stack.

    The client and the reset runner are attributes rather than hardcoded calls so
    the unit tests drive the whole protocol with canned streams and a recording
    reset, including the one the ordering assertions need: both halves append to a
    single log, so a test can prove the reset precedes every cold submission.
    """

    def __init__(self, base_url: str, *, client=None, reset_runner=None) -> None:
        self.client = client if client is not None else TimedBackendClient(base_url)
        self.reset_runner = reset_runner if reset_runner is not None else run_fixture_reset
        self.project = ""
        self.expected_content: dict[str, dict[str, Any]] = {
            phrase: poc_smoke.load_fixture(fixture) for phrase, fixture in STORED_PHRASES
        }
        self.expected_content[poc_smoke.PHRASE_FAKE_GENERATED] = poc_smoke.load_fixture(
            poc_smoke.FAKE_GENERATED_FIXTURE
        )
        self.stored = CohortReport("stored")
        self.cold = CohortReport("cold")

    def submit(self, phrase: str, cohort: str, phase: str, number: int) -> SampleRecord:
        """One submission: timed from request submission to parsed useful content and completion."""
        label = f"{cohort} {phase} {number}"
        record = SampleRecord(cohort, phase, number, phrase)
        try:
            reading = self.client.lookup_timed(phrase)
        except Exception as failure:  # a transport failure is a sample error, not a crash
            record.error = f"{type(failure).__name__}: {failure}"
            return record
        record.event_names = reading.names()
        spec = COHORT_SPEC[cohort]
        try:
            check_sample(reading, cohort, self.expected_content[phrase], label)
            useful_mark = reading.marks.get(spec["useful_event"])
            complete_mark = reading.marks.get("complete")
            if useful_mark is None or complete_mark is None:
                missing = spec["useful_event"] if useful_mark is None else "complete"
                raise SmokeFailure(f"{label}: no parse timestamp was recorded for {missing!r}")
            record.first_useful_ms = (useful_mark - reading.submitted_at) * 1000.0
            record.complete_ms = (complete_mark - reading.submitted_at) * 1000.0
        except poc_smoke.SmokeFailure as failure:
            # The contract checkers raise their own SmokeFailure; both spellings
            # carry the verdict as the message.
            record.error = str(failure)
        except Exception as failure:
            record.error = f"{type(failure).__name__}: {failure}"
        return record

    def _phases(self) -> list[tuple[str, int]]:
        return [
            *[(("warm-up"), index + 1) for index in range(WARM_UP_SUBMISSIONS)],
            *[("measured", index + 1) for index in range(MEASURED_SUBMISSIONS)],
        ]

    def run_stored(self) -> None:
        for index, (phase, number) in enumerate(self._phases()):
            phrase = STORED_PHRASES[index % len(STORED_PHRASES)][0]
            self.stored.add(self.submit(phrase, "stored", phase, number))

    def run_cold(self) -> None:
        for phase, number in self._phases():
            # The reset is outside the timed interval: it runs before the request
            # is submitted, and a failed reset is recorded and still followed by
            # the submission, whose servedFrom check then says what the reset left.
            try:
                self.reset_runner(self.project, FIXTURE_KEY)
                self.cold.reset_count += 1
            except Exception as failure:
                self.cold.reset_errors.append(f"reset before {phase} {number}: {failure}")
            self.cold.add(self.submit(poc_smoke.PHRASE_FAKE_GENERATED, "cold", phase, number))


def report_checks(project: str, stored: CohortReport, cold: CohortReport) -> list[tuple[str, bool, str]]:
    """The evidence checks, assembled from the two cohort reports."""
    checks: list[tuple[str, bool, str]] = [
        (
            "compose-project-env",
            project != "",
            project or f"{poc_smoke.COMPOSE_PROJECT_ENV} does not name the disposable Compose project",
        )
    ]
    for report in (stored, cold):
        total = WARM_UP_SUBMISSIONS + MEASURED_SUBMISSIONS
        warm_errors = [record for record in report.warm_up if record.error is not None]
        checks.append(
            (
                f"{report.name}-warm-up",
                len(report.warm_up) == WARM_UP_SUBMISSIONS and not warm_errors,
                f"{len(report.warm_up)}/{WARM_UP_SUBMISSIONS} warm-up submissions, {len(warm_errors)} errors",
            )
        )
        if report.name == "cold":
            checks.append(
                (
                    "cold-reset",
                    report.reset_count == total and not report.reset_errors,
                    f"{report.reset_count}/{total} fixture resets, each before one cold submission "
                    f"and outside its timed interval; {len(report.reset_errors)} errors",
                )
            )
        measured_errors = [record for record in report.measured if record.error is not None]
        checks.append(
            (
                f"{report.name}-measured-samples",
                len(report.measured) == MEASURED_SUBMISSIONS and not measured_errors,
                f"{len(report.measured)}/{MEASURED_SUBMISSIONS} measured submissions, each checked for its "
                f"expected event order, servedFrom and terminal event; {len(measured_errors)} errors",
            )
        )
        values = report.usable("first_useful_ms")
        if not values:
            checks.append((f"{report.name}-first-useful-p95-gate", False, "no usable first-useful samples"))
            continue
        p95 = nearest_rank_percentile(values, 0.95)
        checks.append(
            (
                f"{report.name}-first-useful-p95-gate",
                p95 <= FIRST_USEFUL_GATE_MS,
                f"first-useful p95 {p95:.1f} ms against the {FIRST_USEFUL_GATE_MS:.0f} ms gate",
            )
        )
    return checks


def note_cohort(say: Callable[[str], None], report: CohortReport) -> None:
    """The record §6 asks for: counts, every submission's durations, and the percentiles."""
    say(
        f"{report.name} cohort: {len(report.warm_up)} warm-up submissions and "
        f"{len(report.measured)} measured submissions"
    )
    for record in report.warm_up:
        say(f"warm-up: {record.describe()}")
    for record in report.measured:
        say(f"measured: {record.describe()}")
    for error in report.reset_errors:
        say(f"reset: {error}")
    for metric in ("first_useful_ms", "complete_ms"):
        p50 = report.percentile(metric, 0.50)
        p95 = report.percentile(metric, 0.95)
        rendered = (
            f"p50 {p50:.1f} ms, p95 {p95:.1f} ms"
            if p50 is not None
            else "no usable samples"
        )
        say(f"{report.name} {metric.replace('_ms', '').replace('_', ' ')}: {rendered} over {len(report.usable(metric))} measured samples")
    problems = cohort_gate_problems(report)
    say(f"{report.name} gate: {'pass' if not problems else 'FAIL'}" + ("" if not problems else f" — {'; '.join(problems)}"))


def execute(
    base_url: str,
    project: str,
    *,
    make_run: Optional[Callable[[str], LatencyRun]] = None,
    note: Optional[Callable[[str], None]] = None,
) -> list[tuple[str, bool, str]]:
    """Run the whole protocol against one backend and return the evidence checks."""
    say = note if note is not None else (lambda text: print(f"{MODE}: note {text}", flush=True))
    say(f"hardware: {hardware_description()}")
    if not project:
        say(
            f"{poc_smoke.COMPOSE_PROJECT_ENV} does not name the disposable Compose project; "
            f"./scripts/poc-smoke.sh scripts/poc-latency.py exports it"
        )
        return report_checks("", CohortReport("stored"), CohortReport("cold"))
    say(
        "protocol: per cohort, "
        f"{WARM_UP_SUBMISSIONS} warm-up submissions then {MEASURED_SUBMISSIONS} serial measured submissions; "
        "the stored cohort alternates the two curated seed fixtures; every cold submission is preceded, "
        "outside the timed interval, by a reset of the designated generated fixture card and its linked "
        "history inside the claimed Compose project"
    )
    run = (make_run if make_run is not None else LatencyRun)(base_url)
    run.project = project
    say("running the stored cohort (fixture hits on the two curated seeds)")
    run.run_stored()
    note_cohort(say, run.stored)
    say("running the cold cohort (the generated fixture phrase, reset before every submission)")
    run.run_cold()
    note_cohort(say, run.cold)
    return report_checks(project, run.stored, run.cold)


def main(argv: Sequence[str]) -> int:
    recorder = poc_smoke.EvidenceRecorder(MODE)
    if len(argv) != 1 or not argv[0].startswith("http://"):
        recorder.record(
            "usage",
            "fail",
            f"usage: {Path(__file__).name} <http-base-url>; ./scripts/poc-smoke.sh scripts/poc-latency.py supplies argv[1]",
        )
        recorder.emit(False)
        return 1
    try:
        checks = execute(argv[0], os.environ.get(poc_smoke.COMPOSE_PROJECT_ENV, "").strip())
    except Exception as failure:  # setup or a crash before any check: still one evidence line
        checks = [("scenario", False, f"{type(failure).__name__}: {failure}")]
    for name, ok, detail in checks:
        recorder.record(name, "pass" if ok else "fail", detail)
    ok = all(outcome for _, outcome, _ in checks)
    recorder.emit(ok)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
