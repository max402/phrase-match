#!/usr/bin/env python3
"""Unit tests for the pieces of `scripts/poc-latency.py` that need no backend.

Run:

    python3 -m unittest discover -s scripts/tests -p 'test_poc_latency.py'

Five things get tested here, because each one decides the 1,000 ms gate verdict
from data that a real run would only produce once:

- **The nearest-rank percentile.** §6's p50 and p95 use the one-based index
  `ceil(p*n)` of the sorted sample; the ticket's worked example (thirty
  samples ordered 1 to 30 ms give p50 15 ms and p95 29 ms) and the float noise
  the rank arithmetic has to survive are pinned here.
- **The gate boundary.** A first-useful p95 of exactly 1,000 ms passes and
  1,001 ms fails, and any sample error — measured, warm-up, or a failed reset —
  fails the gate even when the percentiles are fast.
- **The accepted-only sample.** A stream that ends after `accepted` carries no
  first-useful result and no terminal event, so it is a sample error and the
  gate fails; the other shapes that are not the cohort's expected order or
  `servedFrom` are errors too, in both directions (a stored hit answered from
  `generated`, a cold miss answered from `stored`, a cold miss without its
  preview, a stored hit carrying one).
- **The fixture reset's scope.** The delete names the disposable Compose
  project and the repository's compose file, and its SQL reaches only the
  designated generated fixture card — by its canonical key and `origin =
  'generated'` — and only the history linked to that card. The shared-log test
  proves the ordering the protocol depends on: every cold submission, warm-ups
  included, is preceded by a reset, and a failed reset is still followed by its
  submission.
- **The protocol counts and the evidence.** A full run over canned streams
  records five warm-ups and thirty measured submissions per cohort, reports
  separate p50 and p95 for first useful and completion in each cohort, and the
  checks it assembles pass the same evidence audit the harness runs against a
  captured scenario log.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import os
import pathlib
import subprocess
import sys
import unittest

LATENCY_PATH = pathlib.Path(__file__).resolve().parent.parent / "poc-latency.py"
_spec = importlib.util.spec_from_file_location("poc_latency", LATENCY_PATH)
poc_latency = importlib.util.module_from_spec(_spec)
sys.modules["poc_latency"] = poc_latency
_spec.loader.exec_module(poc_latency)

poc_smoke = poc_latency.poc_smoke

SEED_TIGHTEN_CONTENT = poc_smoke.load_fixture(poc_smoke.SEED_TIGHTEN_FIXTURE)
SEED_DIRTY_CONTENT = poc_smoke.load_fixture(poc_smoke.SEED_DIRTY_LAUNDRY_FIXTURE)
FAKE_CONTENT = poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE)

CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
BASE_URL = "http://127.0.0.1:18081"


# --------------------------------------------------------------------------------------
# Canned streams and clients
# --------------------------------------------------------------------------------------


def frames(*pairs) -> bytes:
    """§4's frames for canned (event name, payload) pairs, in the form the client parses."""
    return b"".join(
        b"event: " + name.encode("ascii")
        + b"\ndata: " + json.dumps(data, ensure_ascii=False).encode("utf-8")
        + b"\n\n"
        for name, data in pairs
    )


def drive(chunks) -> tuple[list, object]:
    parser = poc_smoke.SseParser()
    events: list = []
    for chunk in chunks:
        events.extend(parser.feed(chunk))
    at_close, tail = parser.close()
    return events + at_close, tail


def card(content: dict, *, origin: str = "seed") -> dict:
    provenance = (
        {"origin": "seed"}
        if origin == "seed"
        else {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"}
    )
    return {
        "id": CARD_ID,
        "revision": 1,
        "updatedAt": "2026-12-19T10:00:00Z",
        "provenance": provenance,
        "content": content,
    }


def preview_of(content: dict) -> dict:
    """§4's preview: the meaning and one ranked target variant with its example."""
    return {"meaning": content["meaning"], "language": "de", "variant": content["targets"][0]["variants"][0]}


def stored_pairs(content: dict) -> list:
    return [("accepted", {"requestId": "r"}), ("complete", {"card": card(content), "servedFrom": "stored"})]


def cold_pairs(content: dict) -> list:
    return [
        ("accepted", {"requestId": "r"}),
        ("preview", preview_of(content)),
        ("complete", {"card": card(content, origin="generated"), "servedFrom": "generated"}),
    ]


def timed(pairs: list, ms_by_event: dict, submitted_at: float = 1000.0) -> "poc_latency.TimedReading":
    """One canned stream with a deterministic parse timestamp per event name."""
    events, tail = drive([frames(*pairs)])
    marks = {name: submitted_at + ms_by_event.get(name, 0.0) / 1000.0 for name, _ in pairs}
    return poc_latency.TimedReading(events, tail, "eof", submitted_at, marks)


class ScriptedClient:
    """`lookup_timed` answering from a script of (phrase, reading) pairs.

    With `log`, every submission appends `("submit", phrase)` to it — the shared
    log the reset-ordering assertions read, so a reset and the submission it
    precedes land in one sequence.
    """

    def __init__(self, script, log=None) -> None:
        self.script = list(script)
        self.log = log

    def lookup_timed(self, phrase: str) -> "poc_latency.TimedReading":
        if not self.script:
            raise AssertionError(f"the script ran out before {phrase!r} was answered")
        expected, reading = self.script.pop(0)
        if phrase != expected:
            raise AssertionError(f"the scenario submitted {phrase!r} where the script expected {expected!r}")
        if self.log is not None:
            self.log.append(("submit", phrase))
        return reading


class RecordingResetRunner:
    """The reset as a stand-in for the docker call, appended to the shared log."""

    def __init__(self, log=None, fail_before=None) -> None:
        self.calls: list = []
        self.log = log
        self.fail_before = fail_before

    def __call__(self, project: str, key: str) -> None:
        self.calls.append((project, key))
        if self.log is not None:
            self.log.append(("reset", key))
        if self.fail_before is not None and len(self.calls) == self.fail_before:
            raise poc_smoke.SmokeFailure("psql: error: connection to server failed")


def full_script(
    *,
    stored_ms=5.0,
    cold_preview_ms=20.0,
    cold_complete_ms=40.0,
    stored_readings=None,
    cold_readings=None,
):
    """The 35+35 canned readings of one whole run, in submission order.

    `stored_readings`/`cold_readings` override the per-submission readings one
    index at a time (a list the same length replaces every reading; a dict maps a
    submission index to a replacement), so a single misbehaving sample can be
    scripted without rebuilding the run.
    """
    total = poc_latency.WARM_UP_SUBMISSIONS + poc_latency.MEASURED_SUBMISSIONS
    script = []
    for index in range(total):
        phrase, content = (
            (poc_smoke.PHRASE_SEED_TIGHTEN, SEED_TIGHTEN_CONTENT)
            if index % 2 == 0
            else (poc_smoke.PHRASE_SEED_DIRTY_LAUNDRY, SEED_DIRTY_CONTENT)
        )
        reading = (
            stored_readings[index]
            if isinstance(stored_readings, list)
            else (stored_readings or {}).get(index, timed(stored_pairs(content), {"complete": stored_ms + index}))
        )
        script.append((phrase, reading))
    for index in range(total):
        reading = (
            cold_readings[index]
            if isinstance(cold_readings, list)
            else (cold_readings or {}).get(index, timed(cold_pairs(FAKE_CONTENT), {"preview": cold_preview_ms + index, "complete": cold_complete_ms + index}))
        )
        script.append((poc_smoke.PHRASE_FAKE_GENERATED, reading))
    return script


def canned_run(*, log=None, reset_log=None, fail_reset_before=None, stored_readings=None, cold_readings=None):
    client = ScriptedClient(full_script(stored_readings=stored_readings, cold_readings=cold_readings), log=log)
    runner = RecordingResetRunner(log=reset_log, fail_before=fail_reset_before)
    run = poc_latency.LatencyRun(BASE_URL, client=client, reset_runner=runner)
    run.project = "gh39-test-project"
    return run


def render_checks(checks) -> str:
    """What the scenario's captured log looks like: every check, then the evidence line."""
    recorder = poc_smoke.EvidenceRecorder(poc_latency.MODE)
    for name, ok, detail in checks:
        recorder.record(name, "pass" if ok else "fail", detail)
    buffer = io.StringIO()
    with contextlib.redirect_stdout(buffer):
        recorder.emit(all(ok for _, ok, _ in checks))
    return buffer.getvalue()


# --------------------------------------------------------------------------------------
# The nearest-rank percentile
# --------------------------------------------------------------------------------------


class NearestRankPercentileTest(unittest.TestCase):
    """§6's percentiles: the one-based index `ceil(p*n)` of the sorted sample."""

    def test_the_ticket_example_thirty_samples_from_one_to_thirty_ms(self) -> None:
        values = [float(ms) for ms in range(1, 31)]
        self.assertEqual(poc_latency.nearest_rank_percentile(values, 0.50), 15.0)
        self.assertEqual(poc_latency.nearest_rank_percentile(values, 0.95), 29.0)

    def test_the_rank_is_ceil_of_p_times_n_for_every_shape(self) -> None:
        cases = (
            (10, 0.50, 5),   # ceil(5) — the exact middle
            (10, 0.95, 10),  # ceil(9.5) — the last sample
            (7, 0.50, 4),    # ceil(3.5) — never a lower neighbour
            (30, 0.50, 15),
            (30, 0.95, 29),  # ceil(28.5)
            (1, 0.95, 1),
        )
        for count, percentile, expected_index in cases:
            with self.subTest(count=count, percentile=percentile):
                values = [float(index) for index in range(1, count + 1)]
                self.assertEqual(
                    poc_latency.nearest_rank_percentile(values, percentile),
                    float(expected_index),
                )

    def test_the_input_is_sorted_before_the_rank_is_taken(self) -> None:
        ordered = [float(ms) for ms in range(1, 31)]
        shuffled = ordered[::-1]
        self.assertEqual(
            poc_latency.nearest_rank_percentile(shuffled, 0.95),
            poc_latency.nearest_rank_percentile(ordered, 0.95),
        )

    def test_a_nearest_rank_above_an_exact_integer_rank_is_not_pushed_by_float_noise(self) -> None:
        """0.07*100 computes to 7.000000000000001; the rank is 7, not 8."""
        values = [float(ms) for ms in range(1, 101)]
        self.assertEqual(poc_latency.nearest_rank_percentile(values, 0.07), 7.0)
        self.assertEqual(poc_latency.nearest_rank_percentile(values, 0.50), 50.0)
        self.assertEqual(poc_latency.nearest_rank_percentile(values, 0.95), 95.0)

    def test_an_empty_sample_or_a_bad_percentile_is_an_error_not_a_number(self) -> None:
        with self.assertRaises(ValueError):
            poc_latency.nearest_rank_percentile([], 0.5)
        for bad in (0.0, -0.5, 1.5):
            with self.subTest(percentile=bad):
                with self.assertRaises(ValueError):
                    poc_latency.nearest_rank_percentile([1.0], bad)


# --------------------------------------------------------------------------------------
# The gate boundary and sample errors
# --------------------------------------------------------------------------------------


def measured_record(first_useful_ms, complete_ms=None, error=None) -> "poc_latency.SampleRecord":
    record = poc_latency.SampleRecord("stored", "measured", 1, "phrase")
    record.first_useful_ms = first_useful_ms
    record.complete_ms = complete_ms if complete_ms is not None else first_useful_ms
    record.error = error
    return record


def filled_report(name: str, values, *, warm_up_errors=0, measured_errors=0, reset_errors=0):
    report = poc_latency.CohortReport(name)
    for index, value in enumerate(values):
        report.measured.append(measured_record(value, error="storage_failure: the card could not be saved" if index < measured_errors else None))
    for index in range(warm_up_errors):
        record = poc_latency.SampleRecord(name, "warm-up", index + 1, "phrase")
        record.error = "busy: the lookup slot is held"
        report.warm_up.append(record)
    report.reset_errors = [f"reset before measured {index + 1}: psql exited 1" for index in range(reset_errors)]
    return report


class GateBoundaryTest(unittest.TestCase):
    """§6: the gate fails on errors or a first-useful p95 above 1,000 ms — and not above it."""

    def test_a_first_useful_p95_of_exactly_one_thousand_milliseconds_passes(self) -> None:
        report = filled_report("stored", [1000.0] * 30)
        self.assertEqual(poc_latency.cohort_gate_problems(report), [])

    def test_a_first_useful_p95_of_one_thousand_and_one_milliseconds_fails(self) -> None:
        report = filled_report("stored", [1001.0] * 30)
        problems = poc_latency.cohort_gate_problems(report)
        self.assertEqual(len(problems), 1)
        self.assertIn("above the 1000 ms gate", problems[0])

    def test_the_rank_decides_the_boundary_not_the_average(self) -> None:
        """The mean of mostly-fast samples is fast; rank 29 of 30 is not.

        Two slow samples among thirty put rank 29 above the gate, and the gate
        follows the rank — the same cohort's p50 still passes.
        """
        values = [1.0] * 28 + [2000.0] * 2
        report = filled_report("cold", values)
        problems = poc_latency.cohort_gate_problems(report)
        self.assertEqual(len(problems), 1)
        self.assertIn("2000.0 ms", problems[0])
        # One rank lower, the median is inside the gate: the gate follows the rank.
        self.assertEqual(report.percentile("first_useful_ms", 0.50), 1.0)

    def test_a_measured_sample_error_fails_the_gate_even_when_every_p95_is_fast(self) -> None:
        report = filled_report("stored", [5.0] * 30, measured_errors=1)
        problems = poc_latency.cohort_gate_problems(report)
        self.assertTrue(any("storage_failure" in problem for problem in problems), problems)
        self.assertFalse(any("above the" in problem for problem in problems), problems)

    def test_a_warm_up_error_and_a_failed_reset_also_fail_their_cohort(self) -> None:
        report = filled_report("cold", [5.0] * 30, warm_up_errors=1, reset_errors=1)
        problems = poc_latency.cohort_gate_problems(report)
        self.assertTrue(any("busy" in problem for problem in problems), problems)
        self.assertTrue(any("psql exited 1" in problem for problem in problems), problems)

    def test_each_cohort_is_judged_on_its_own_samples(self) -> None:
        stored = filled_report("stored", [10.0] * 30)
        cold = filled_report("cold", [1500.0] * 30)
        self.assertEqual(poc_latency.cohort_gate_problems(stored), [])
        cold_problems = poc_latency.cohort_gate_problems(cold)
        self.assertEqual(len(cold_problems), 1)
        self.assertIn("cold", cold_problems[0])


# --------------------------------------------------------------------------------------
# Sample shapes: the accepted-only input and the wrong shapes
# --------------------------------------------------------------------------------------


class SampleShapeTest(unittest.TestCase):
    """§6's per-trial assertions, decided from canned streams."""

    def submit(self, reading, cohort):
        """One sample through `LatencyRun.submit`, on the phrase its cohort expects."""
        phrase = (
            poc_smoke.PHRASE_FAKE_GENERATED if cohort == "cold" else poc_smoke.PHRASE_SEED_TIGHTEN
        )
        run = poc_latency.LatencyRun(
            BASE_URL, client=ScriptedClient([(phrase, reading)]), reset_runner=RecordingResetRunner()
        )
        run.project = "gh39-test-project"
        return run.submit(phrase, cohort, "measured", 1)

    def reading(self, pairs, ms=None):
        return timed(pairs, ms if ms is not None else {"accepted": 0.5, "preview": 3.0, "complete": 8.0})

    def test_an_accepted_only_stream_followed_by_eof_has_no_useful_result_and_fails_the_gate(self) -> None:
        """The ticket's example: no preview, no complete — the gate must not see a number."""
        events, tail = drive([frames(("accepted", {"requestId": "r"}))])
        self.assertIsNone(tail, "a clean end after `accepted` is not an incomplete tail")
        reading = poc_latency.TimedReading(events, tail, "eof", 1000.0, {"accepted": 1000.001})
        record = self.submit(reading, "cold")
        self.assertIsNone(record.first_useful_ms)
        self.assertIsNone(record.complete_ms)
        self.assertIsNotNone(record.error)
        self.assertIn("expected ['accepted', 'preview', 'complete']", record.error)

        report = poc_latency.CohortReport("cold")
        report.measured.append(record)
        problems = poc_latency.cohort_gate_problems(report)
        self.assertTrue(problems)
        self.assertTrue(any("no usable first-useful samples" in problem for problem in problems), problems)

    def test_an_accepted_then_lookup_error_stream_is_a_sample_error(self) -> None:
        error = {"code": "busy", "message": "the slot is held", "retryable": True}
        events, tail = drive([frames(("accepted", {"requestId": "r"}), ("lookup_error", error))])
        reading = poc_latency.TimedReading(events, tail, "eof", 1000.0, {"accepted": 1000.001, "lookup_error": 1000.002})
        record = self.submit(reading, "stored")
        self.assertIsNotNone(record.error)
        self.assertIn("['accepted', 'complete']", record.error)
        self.assertIsNone(record.first_useful_ms)

    def test_a_stream_that_ends_incomplete_is_a_sample_error(self) -> None:
        events, tail = drive([frames(*cold_pairs(FAKE_CONTENT))[:-1]])
        self.assertIsNotNone(tail, "cutting the last byte leaves an undispatched frame")
        reading = poc_latency.TimedReading(events, tail, "eof", 1000.0, {"accepted": 1000.001, "preview": 1000.003})
        record = self.submit(reading, "cold")
        self.assertIn("ended incomplete", record.error)

    def test_a_stored_sample_answered_from_generated_is_a_sample_error(self) -> None:
        pairs = stored_pairs(FAKE_CONTENT)
        pairs[-1] = ("complete", {"card": card(FAKE_CONTENT, origin="generated"), "servedFrom": "generated"})
        record = self.submit(self.reading(pairs), "stored")
        self.assertIn("expected 'stored'", record.error)

    def test_a_cold_sample_answered_from_stored_is_a_sample_error(self) -> None:
        """The reset leaked: the phrase was still stored, so this trial was not cold."""
        pairs = cold_pairs(FAKE_CONTENT)
        pairs[-1] = ("complete", {"card": card(FAKE_CONTENT, origin="generated"), "servedFrom": "stored"})
        record = self.submit(self.reading(pairs), "cold")
        self.assertIn("expected 'generated'", record.error)

    def test_a_cold_sample_without_its_preview_is_a_sample_error(self) -> None:
        pairs = [(name, payload) for name, payload in cold_pairs(FAKE_CONTENT) if name != "preview"]
        record = self.submit(self.reading(pairs), "cold")
        self.assertIn("expected ['accepted', 'preview', 'complete']", record.error)

    def test_a_stored_sample_carrying_a_preview_is_a_sample_error(self) -> None:
        pairs = stored_pairs(FAKE_CONTENT)
        pairs.insert(1, ("preview", preview_of(FAKE_CONTENT)))
        record = self.submit(self.reading(pairs), "stored")
        self.assertIn("expected ['accepted', 'complete']", record.error)

    def test_a_preview_without_its_example_is_not_a_useful_result(self) -> None:
        pairs = cold_pairs(FAKE_CONTENT)
        preview = dict(pairs[1][1], variant=dict(preview_of(FAKE_CONTENT)["variant"], example=""))
        pairs[1] = ("preview", preview)
        record = self.submit(self.reading(pairs), "cold")
        self.assertIsNotNone(record.error)
        self.assertIn("example", record.error)

    def test_a_stored_sample_serving_the_wrong_fixture_is_a_sample_error(self) -> None:
        record = self.submit(self.reading(stored_pairs(SEED_DIRTY_CONTENT)), "stored")
        self.assertIsNotNone(record.error)
        self.assertIn("not the expected fixture content", record.error)

    def test_a_valid_stored_sample_times_to_its_complete_card(self) -> None:
        record = self.submit(
            poc_latency.TimedReading(
                *drive([frames(*stored_pairs(SEED_TIGHTEN_CONTENT))]),
                "eof",
                1000.0,
                {"accepted": 1000.0005, "complete": 1000.0123},
            ),
            "stored",
        )
        self.assertIsNone(record.error)
        self.assertAlmostEqual(record.first_useful_ms, 12.3, places=6)
        self.assertAlmostEqual(record.complete_ms, 12.3, places=6)

    def test_a_valid_cold_sample_times_to_its_preview_and_its_complete_separately(self) -> None:
        record = self.submit(
            poc_latency.TimedReading(
                *drive([frames(*cold_pairs(FAKE_CONTENT))]),
                "eof",
                1000.0,
                {"accepted": 1000.0005, "preview": 1000.0234, "complete": 1000.0567},
            ),
            "cold",
        )
        self.assertIsNone(record.error)
        self.assertAlmostEqual(record.first_useful_ms, 23.4, places=6)
        self.assertAlmostEqual(record.complete_ms, 56.7, places=6)

    def test_the_shared_wire_fixtures_pass_their_cohorts_sample_check(self) -> None:
        """The real contract fixtures answer the shape checks, not just the canned ones."""
        wire = poc_smoke.REPO_ROOT / "contract" / "fixtures" / "wire"
        generated_events, generated_tail = drive([(wire / "generated.sse").read_bytes()])
        self.assertIsNone(generated_tail)
        generated_marks = {name: 1000.0 for name in ("accepted", "preview", "complete")}
        generated_marks["preview"] += 0.003
        generated_marks["complete"] += 0.008
        poc_latency.check_sample(
            poc_latency.TimedReading(generated_events, generated_tail, "eof", 1000.0, generated_marks),
            "cold",
            FAKE_CONTENT,
            "the shared generated wire fixture",
        )


# --------------------------------------------------------------------------------------
# The fixture reset's scope and its ordering
# --------------------------------------------------------------------------------------


class FixtureResetScopeTest(unittest.TestCase):
    """§6's reset: what it deletes, where it may delete it, and when it runs."""

    def test_the_reset_command_names_the_claimed_project_and_the_repo_compose_file(self) -> None:
        argv = poc_latency.fixture_reset_command("gh39-latency-project")
        self.assertEqual(
            argv[:6],
            ["docker", "compose", "-p", "gh39-latency-project", "-f", str(poc_smoke.COMPOSE_FILE)],
        )
        self.assertEqual(argv[6:10], ["exec", "-T", "db", "psql"])
        self.assertIn("ON_ERROR_STOP=1", argv)
        # The project names the database; no host port or JDBC URL appears, because
        # either one could point the delete at a stack this run did not create.
        self.assertFalse([part for part in argv if "jdbc" in part or "55433" in part or "18081" in part], argv)

    def test_the_sql_scopes_the_delete_to_the_fixture_key_and_generated_origin(self) -> None:
        sql = poc_latency.fixture_reset_sql()
        key = poc_latency.FIXTURE_KEY
        self.assertEqual(sql.count("DELETE FROM"), 2)
        # The history rows go first, and only the rows linked to the designated card.
        self.assertTrue(sql.startswith(f"DELETE FROM lookup_history WHERE card_id IN (SELECT id FROM card_documents WHERE source_language = 'ru' AND normalized_phrase = '{key}' AND origin = 'generated')"), sql)
        # The card itself, by key and provenance — never by an unscoped id and never by phrase text.
        self.assertTrue(sql.endswith(f"DELETE FROM card_documents WHERE source_language = 'ru' AND normalized_phrase = '{key}' AND origin = 'generated'"), sql)
        self.assertNotIn("TRUNCATE", sql.upper())
        self.assertNotIn(poc_smoke.PHRASE_SEED_TIGHTEN, sql)
        self.assertNotIn(poc_smoke.PHRASE_SEED_DIRTY_LAUNDRY, sql)

    def test_a_key_that_is_not_canonical_or_not_sql_safe_is_refused(self) -> None:
        for bad in (
            "делать  из  мухи слона",          # a whitespace run the backend would collapse
            "ДЕЛАТЬ ИЗ МУХИ СЛОНА",            # not lowercased
            "o'brien",                          # a quote would end the SQL literal
            "",                                 # nothing to scope to
            "делать из слона\u0000мухи",       # a control character
        ):
            with self.subTest(key=bad):
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_latency.fixture_reset_sql(bad)

    def test_the_fixture_key_is_the_canonical_form_of_the_generatable_phrase(self) -> None:
        self.assertEqual(poc_latency.FIXTURE_KEY, poc_smoke.PHRASE_FAKE_GENERATED)
        padded = "  " + poc_smoke.PHRASE_FAKE_GENERATED.upper().replace(" ", " ") + " "
        self.assertEqual(poc_latency.canonical_key(padded), poc_smoke.PHRASE_FAKE_GENERATED)

    def test_the_reset_reports_a_refused_statement_as_one_line(self) -> None:
        saved = poc_latency.subprocess

        class FakeSubprocess:
            TimeoutExpired = subprocess.TimeoutExpired

            def __init__(self, outcome) -> None:
                self.outcome = outcome

            def run(self, argv, **kwargs):
                if isinstance(self.outcome, BaseException):
                    raise self.outcome
                return self.outcome

        refused = FakeSubprocess(
            subprocess.CompletedProcess(
                args=["docker"], returncode=3, stdout="", stderr="psql: error: ERROR:  deadlock detected\n",
            )
        )
        poc_latency.subprocess = refused
        try:
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_latency.run_fixture_reset("gh39-latency-project")
            self.assertIn("exited 3", str(caught.exception))
            self.assertNotIn("\n", str(caught.exception))

            timed_out = FakeSubprocess(subprocess.TimeoutExpired(cmd=["docker"], timeout=30.0))
            poc_latency.subprocess = timed_out
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_latency.run_fixture_reset("gh39-latency-project")
            self.assertIn("did not answer within", str(caught.exception))

            missing_docker = FakeSubprocess(FileNotFoundError("docker: not found"))
            poc_latency.subprocess = missing_docker
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_latency.run_fixture_reset("gh39-latency-project")
            self.assertIn("could not run docker", str(caught.exception))
        finally:
            poc_latency.subprocess = saved

    def test_every_cold_submission_is_preceded_by_a_reset_on_one_shared_log(self) -> None:
        """The ordering the protocol depends on, as one sequence of events.

        Both halves append to the same log, so the assertion is about the
        interleaving: reset, submit, reset, submit — thirty-five times, warm-ups
        included, and the last thirty (the measured samples) among them.
        """
        log: list = []
        client = ScriptedClient(
            [(poc_smoke.PHRASE_FAKE_GENERATED, timed(cold_pairs(FAKE_CONTENT), {"preview": 3.0, "complete": 6.0}))] * 35,
            log=log,
        )
        run = poc_latency.LatencyRun(BASE_URL, client=client, reset_runner=RecordingResetRunner(log=log))
        run.project = "gh39-latency-project"
        run.run_cold()

        expected = [("reset", poc_latency.FIXTURE_KEY), ("submit", poc_smoke.PHRASE_FAKE_GENERATED)] * 35
        self.assertEqual(log, expected)
        self.assertEqual(run.cold.reset_count, 35)
        self.assertEqual(run.cold.reset_errors, [])
        # The warm-ups are the first five pairs; every measured sample from the
        # sixth pair on is still preceded by its own reset.
        total = poc_latency.WARM_UP_SUBMISSIONS + poc_latency.MEASURED_SUBMISSIONS
        for index in range(poc_latency.WARM_UP_SUBMISSIONS, total):
            self.assertEqual(log[2 * index], ("reset", poc_latency.FIXTURE_KEY))
            self.assertEqual(log[2 * index + 1], ("submit", poc_smoke.PHRASE_FAKE_GENERATED))

    def test_a_failed_reset_is_recorded_and_its_submission_still_runs(self) -> None:
        log: list = []
        client = ScriptedClient(
            [(poc_smoke.PHRASE_FAKE_GENERATED, timed(cold_pairs(FAKE_CONTENT), {"preview": 3.0, "complete": 6.0}))] * 35,
            log=log,
        )
        run = poc_latency.LatencyRun(
            BASE_URL, client=client, reset_runner=RecordingResetRunner(log=log, fail_before=2)
        )
        run.project = "gh39-latency-project"
        run.run_cold()
        self.assertEqual(run.cold.reset_count, 34)
        self.assertEqual(len(run.cold.reset_errors), 1)
        self.assertIn("reset before warm-up 2", run.cold.reset_errors[0])
        # The failed reset is still followed by its submission: the servedFrom
        # check on that sample is what says what the failed reset left behind.
        self.assertEqual(
            log,
            [("reset", poc_latency.FIXTURE_KEY), ("submit", poc_smoke.PHRASE_FAKE_GENERATED)] * 35,
        )
        problems = poc_latency.cohort_gate_problems(run.cold)
        self.assertTrue(any("psql" in problem for problem in problems), problems)


# --------------------------------------------------------------------------------------
# The protocol counts, the report, and the evidence
# --------------------------------------------------------------------------------------


class ProtocolCountsAndEvidenceTest(unittest.TestCase):
    """What the run records and claims, from one whole canned pass."""

    def test_a_full_run_records_five_warm_ups_and_thirty_measured_submissions_per_cohort(self) -> None:
        run = canned_run()
        notes: list = []
        checks = poc_latency.execute(BASE_URL, run.project, make_run=lambda url: run, note=notes.append)

        self.assertEqual(len(run.stored.warm_up), poc_latency.WARM_UP_SUBMISSIONS)
        self.assertEqual(len(run.stored.measured), poc_latency.MEASURED_SUBMISSIONS)
        self.assertEqual(len(run.cold.warm_up), poc_latency.WARM_UP_SUBMISSIONS)
        self.assertEqual(len(run.cold.measured), poc_latency.MEASURED_SUBMISSIONS)
        self.assertEqual(run.cold.reset_count, poc_latency.WARM_UP_SUBMISSIONS + poc_latency.MEASURED_SUBMISSIONS)
        all_phrases = [record.phrase for record in run.stored.warm_up + run.stored.measured]
        self.assertEqual(
            all_phrases[:6],
            [poc_smoke.PHRASE_SEED_TIGHTEN, poc_smoke.PHRASE_SEED_DIRTY_LAUNDRY] * 3,
            "the stored cohort alternates the two curated seeds",
        )
        self.assertEqual(set(all_phrases), {poc_smoke.PHRASE_SEED_TIGHTEN, poc_smoke.PHRASE_SEED_DIRTY_LAUNDRY})

        # AC1: the report lists the warm-ups and the measured submissions, per cohort.
        joined = "\n".join(notes)
        self.assertIn("stored cohort: 5 warm-up submissions and 30 measured submissions", joined)
        self.assertIn("cold cohort: 5 warm-up submissions and 30 measured submissions", joined)
        self.assertEqual(joined.count("warm-up: "), 10)
        self.assertEqual(joined.count("measured: "), 60)
        self.assertIn("hardware:", joined)

        # AC2: both cohorts report separate p50 and p95 for first useful and completion.
        # The scripted stored samples answer at 5+index ms and the cold ones at
        # 20+index (preview) / 40+index (complete); the measured indices are 5..34.
        self.assertAlmostEqual(run.stored.percentile("first_useful_ms", 0.50), 24.0, places=6)
        self.assertAlmostEqual(run.stored.percentile("first_useful_ms", 0.95), 38.0, places=6)
        self.assertAlmostEqual(run.stored.percentile("complete_ms", 0.95), 38.0, places=6)
        self.assertAlmostEqual(run.cold.percentile("first_useful_ms", 0.50), 39.0, places=6)
        self.assertAlmostEqual(run.cold.percentile("first_useful_ms", 0.95), 53.0, places=6)
        self.assertAlmostEqual(run.cold.percentile("complete_ms", 0.50), 59.0, places=6)
        self.assertAlmostEqual(run.cold.percentile("complete_ms", 0.95), 73.0, places=6)
        self.assertIn("stored first useful: p50 24.0 ms, p95 38.0 ms over 30 measured samples", joined)
        self.assertIn("stored complete: p50 24.0 ms, p95 38.0 ms over 30 measured samples", joined)
        self.assertIn("cold first useful: p50 39.0 ms, p95 53.0 ms over 30 measured samples", joined)
        self.assertIn("cold complete: p50 59.0 ms, p95 73.0 ms over 30 measured samples", joined)
        self.assertIn("stored gate: pass", joined)
        self.assertIn("cold gate: pass", joined)

        # The evidence checks agree with the run and pass the harness's audit.
        names = [name for name, _, _ in checks]
        self.assertEqual(
            names,
            [
                "compose-project-env",
                "stored-warm-up",
                "stored-measured-samples",
                "stored-first-useful-p95-gate",
                "cold-warm-up",
                "cold-reset",
                "cold-measured-samples",
                "cold-first-useful-p95-gate",
            ],
        )
        self.assertTrue(all(ok for _, ok, _ in checks))
        self.assertEqual(poc_smoke.check_scenario_evidence(render_checks(checks), 0), [])

    def test_one_slow_cold_sample_fails_the_gate_check_and_the_audit_agrees(self) -> None:
        """The two slowest of thirty measured samples put rank 29 above the gate."""
        slow = timed(cold_pairs(FAKE_CONTENT), {"preview": 1500.0, "complete": 2000.0})
        run = canned_run(cold_readings={33: slow, 34: slow})
        notes: list = []
        checks = poc_latency.execute(BASE_URL, run.project, make_run=lambda url: run, note=notes.append)
        outcomes = {name: ok for name, ok, _ in checks}
        self.assertTrue(outcomes["stored-first-useful-p95-gate"])
        self.assertFalse(outcomes["cold-first-useful-p95-gate"])
        self.assertTrue(outcomes["cold-measured-samples"], "the sample itself parsed; only the gate failed")
        self.assertIn("cold gate: FAIL", "\n".join(notes))
        self.assertEqual(poc_smoke.check_scenario_evidence(render_checks(checks), 1), [])

    def test_an_accepted_only_cold_sample_fails_the_run(self) -> None:
        events, tail = drive([frames(("accepted", {"requestId": "r"}))])
        accepted_only = poc_latency.TimedReading(events, tail, "eof", 1000.0, {"accepted": 1000.001})
        run = canned_run(cold_readings={0: accepted_only})
        notes: list = []
        checks = poc_latency.execute(BASE_URL, run.project, make_run=lambda url: run, note=notes.append)
        outcomes = {name: ok for name, ok, _ in checks}
        # The sample error fails its cohort's check, and with it the whole run;
        # the percentiles of the remaining samples stay under the gate.
        self.assertFalse(outcomes["cold-warm-up"])
        self.assertTrue(outcomes["cold-measured-samples"])
        self.assertTrue(outcomes["cold-first-useful-p95-gate"])
        self.assertFalse(all(ok for _, ok, _ in checks))
        self.assertEqual(poc_smoke.check_scenario_evidence(render_checks(checks), 1), [])

    def test_main_runs_the_scenario_and_prints_one_evidence_line(self) -> None:
        run = canned_run()
        saved_factory = poc_latency.LatencyRun
        saved_project = os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        buffer = io.StringIO()
        try:
            poc_latency.LatencyRun = lambda base_url: run
            os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = run.project
            with contextlib.redirect_stdout(buffer):
                status = poc_latency.main([BASE_URL])
        finally:
            poc_latency.LatencyRun = saved_factory
            os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
            if saved_project is not None:
                os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = saved_project
        self.assertEqual(status, 0)
        captured = buffer.getvalue()
        self.assertEqual(poc_smoke.check_scenario_evidence(captured, 0), [])
        self.assertIn("cold gate: pass", captured)

    def test_main_without_the_project_variable_fails_before_any_submission(self) -> None:
        saved_project = os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        buffer = io.StringIO()
        try:
            with contextlib.redirect_stdout(buffer):
                status = poc_latency.main([BASE_URL])
        finally:
            if saved_project is not None:
                os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = saved_project
        self.assertEqual(status, 1)
        captured = buffer.getvalue()
        self.assertEqual(poc_smoke.check_scenario_evidence(captured, 1), [])
        self.assertIn("does not name the disposable Compose project", captured)

    def test_main_with_a_bad_base_url_still_prints_one_evidence_line(self) -> None:
        saved_project = os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        buffer = io.StringIO()
        try:
            # The project variable is set so the run reaches the client
            # constructor, which refuses a base URL that is not loopback.
            os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = "gh39-test-project"
            with contextlib.redirect_stdout(buffer):
                status = poc_latency.main(["http://example.invalid:18081"])
        finally:
            os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
            if saved_project is not None:
                os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = saved_project
        self.assertEqual(status, 1)
        captured = buffer.getvalue()
        self.assertEqual(poc_smoke.check_scenario_evidence(captured, 1), [])

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            status = poc_latency.main([])
        self.assertEqual(status, 1)
        self.assertIn("usage", buffer.getvalue())


if __name__ == "__main__":
    unittest.main(verbosity=2)
