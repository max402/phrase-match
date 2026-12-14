#!/usr/bin/env python3
"""Unit tests for the pieces of `scripts/poc-smoke.py` that need no backend.

Run:

    python3 scripts/tests/test_poc_smoke.py

Three things get tested here, because all three decide a smoke verdict from data
that arrives in awkward shapes:

- **Incremental parsing.** §4 requires a client to cope with "arbitrary byte
  chunking", so the parser is driven with the shared `contract/fixtures/wire` streams
  cut at chunk boundaries that a real socket would produce — including one byte at a
  time, which is every boundary there is — and must produce the same events as the
  whole stream. CRLF, a bare CR, comments and field names this contract does not
  define all have to come out the same way.
- **Incomplete frames.** The difference between "the lookup is over" and "the
  transport broke" is a blank line, so `close()` has to report a frame that never
  dispatched, a line that never terminated, and a character cut in half by the end of
  the stream — and stay silent for a stream that really did end at a frame boundary.
- **Scenario evidence.** A scenario's exit status and the evidence line it prints are
  two independent claims about the same run. The audit refuses the cases where they
  disagree, where one is missing, or where the log after the claim contradicts it.
"""

from __future__ import annotations

import importlib.util
import pathlib
import sys
import unittest

# The script is named poc-smoke.py because poc-plan §7 pins that path, and a hyphen
# is not legal in a module name — so the module is loaded from its path rather than
# imported by name.
SMOKE_PATH = pathlib.Path(__file__).resolve().parent.parent / "poc-smoke.py"
_spec = importlib.util.spec_from_file_location("poc_smoke", SMOKE_PATH)
poc_smoke = importlib.util.module_from_spec(_spec)
sys.modules["poc_smoke"] = poc_smoke
_spec.loader.exec_module(poc_smoke)

WIRE_FIXTURES = poc_smoke.REPO_ROOT / "contract" / "fixtures" / "wire"
CHUNK_SIZES = (1, 2, 3, 5, 7, 11, 13, 17, 23, 29, 31, 64, 127, 9973)


def drive(chunks) -> tuple[list, object]:
    """Feed every chunk and close: the parser's whole life on one stream."""
    parser = poc_smoke.SseParser()
    events: list = []
    for chunk in chunks:
        events.extend(parser.feed(chunk))
    at_close, tail = parser.close()
    return events + at_close, tail


def as_pairs(events) -> list:
    return [(event.name, event.data) for event in events]


def chunked(payload: bytes, size: int):
    for offset in range(0, len(payload), size):
        yield payload[offset : offset + size]


def fixture(name: str) -> bytes:
    path = WIRE_FIXTURES / name
    if not path.is_file():
        raise AssertionError(f"the shared wire fixture {path} is missing")
    return path.read_bytes()


class IncrementalParsingTest(unittest.TestCase):
    """§4's frames arrive as bytes, not as lines."""

    def test_the_shared_wire_fixtures_parse_whole_and_chunked(self) -> None:
        expected_orders = {
            "stored.sse": ["accepted", "complete"],
            "generated.sse": ["accepted", "preview", "complete"],
            "error.sse": ["accepted", "lookup_error"],
        }
        for name, expected_names in expected_orders.items():
            with self.subTest(fixture=name):
                payload = fixture(name)
                whole, tail = drive([payload])
                self.assertEqual([event.name for event in whole], expected_names)
                self.assertIsNone(tail, "a fixture that ends on a dispatched frame must report no undelivered tail")

                for size in CHUNK_SIZES:
                    with self.subTest(chunk_size=size):
                        split, split_tail = drive(chunked(payload, size))
                        self.assertEqual(as_pairs(split), as_pairs(whole))
                        self.assertIsNone(split_tail)

    def test_the_stored_hit_card_is_the_shared_fixture_content(self) -> None:
        """The parser hands over the payload objects, so the smoke can compare them."""
        events, tail = drive([fixture("generated.sse")])
        complete = events[-1].data
        self.assertEqual(complete["servedFrom"], "generated")
        fixture_content = poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE)
        self.assertEqual(complete["card"]["content"], fixture_content)
        self.assertIsNone(tail)

    def test_line_endings_are_interchangeable_including_a_bare_carriage_return(self) -> None:
        lf = b"event: accepted\ndata: {\"requestId\":\"a\"}\n\nevent: complete\ndata: {\"card\":{},\"servedFrom\":\"stored\"}\n\n"
        crlf = lf.replace(b"\n", b"\r\n")
        lone_cr = lf.replace(b"\n", b"\r")
        mixed = b"event: accepted\rdata: {\"requestId\":\"a\"}\n\nevent: complete\r\ndata: {\"card\":{},\"servedFrom\":\"stored\"}\r\n\r\n"

        reference, reference_tail = drive([lf])
        for spelling in (crlf, lone_cr, mixed):
            with self.subTest(ending=repr(spelling[:24])):
                events, tail = drive([spelling])
                self.assertEqual(as_pairs(events), as_pairs(reference))
                self.assertIsNone(tail)

    def test_a_carriage_return_at_the_chunk_edge_is_not_treated_as_a_line_end(self) -> None:
        """Splitting between CR and LF must not dispatch a line one byte early."""
        frame = b"event: accepted\r\ndata: {\"requestId\":\"a\"}\r\n\r\n"
        split = frame.index(b"\r\n") + 1
        events, tail = drive([frame[:split], frame[split:]])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertIsNone(tail)

    def test_comments_and_unknown_fields_are_ignored_anywhere_in_a_frame(self) -> None:
        payload = (
            b": a comment before any frame\n"
            b"event: accepted\n"
            b": a comment inside a frame\n"
            b"id: 17\n"
            b"retry: 3000\n"
            b"something-the-contract-does-not-define: whatever\n"
            b"data: {\"requestId\":\"a\"}\n"
            b"\n"
            b": a comment between frames\n"
            b"event: complete\n"
            b"data: {\"card\":{\"id\":\"x\"},\"servedFrom\":\"stored\"}\n"
            b"\n"
        )
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted", "complete"])
        self.assertEqual(events[1].data["servedFrom"], "stored")
        self.assertIsNone(tail)

    def test_an_unknown_event_name_is_kept_for_the_caller_to_ignore(self) -> None:
        """Forward compatibility: an unknown event is dispatched, not swallowed."""
        payload = (
            b"event: accepted\ndata: {\"requestId\":\"a\"}\n\n"
            b"event: heartbeat\ndata: {\"queued\":1}\n\n"
            b"event: complete\ndata: {\"card\":{\"id\":\"x\"},\"servedFrom\":\"stored\"}\n\n"
        )
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted", "heartbeat", "complete"])
        self.assertIsNone(tail)

    def test_consecutive_data_lines_join_with_a_newline_before_the_frame_is_decoded(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\ndata: \"a\"}\n\n"
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertEqual(events[0].data, {"requestId": "a"})
        self.assertIsNone(tail)

    def test_a_multibyte_payload_split_at_every_byte_still_decodes_to_the_same_events(self) -> None:
        """Feeding one byte at a time crosses every split point there is."""
        text = (
            "event: preview\n"
            "data: {\"meaning\":\"Изображение: слон и муха — преувеличение.\","
            "\"language\":\"de\",\"variant\":{\"phrase\":\"aus einer Mücke einen Elefanten machen\","
            "\"register\":\"idiomatisch\",\"closenessNote\":\"genau — mit einem Bindestrich\","
            "\"example\":\"Ständig machen sie aus einer Mücke einen Elefanten.\"}}\n"
            "\n"
        ).encode("utf-8")
        whole, whole_tail = drive([text])
        self.assertEqual(len(whole), 1)
        self.assertIsNone(whole_tail)
        for size in (1, 2, 3, 5, 8, 13):
            with self.subTest(chunk_size=size):
                events, tail = drive(chunked(text, size))
                self.assertEqual(as_pairs(events), as_pairs(whole))
                self.assertIsNone(tail)
        self.assertEqual(whole[0].data["variant"]["example"], "Ständig machen sie aus einer Mücke einen Elefanten.")

    def test_a_payload_that_is_not_json_or_not_an_object_is_a_protocol_error(self) -> None:
        for frame in (b"event: accepted\ndata: not json\n\n", b"event: accepted\ndata: [1,2]\n\n", b"data: \n\n"):
            with self.subTest(frame=frame):
                with self.assertRaises(poc_smoke.SseProtocolError):
                    drive([frame])


class IncompleteFrameTest(unittest.TestCase):
    """§4's interrupted lookup is what the parser reports, not what it hides."""

    def test_a_frame_without_its_dispatching_blank_line_is_never_dispatched(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\"a\"}\n"
        events, tail = drive([payload])
        self.assertEqual(events, [])
        self.assertIsNotNone(tail)
        self.assertIn("never terminated", tail)

    def test_a_partial_line_is_reported_rather_than_dispatched_early(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\"a\"}\n\nevent: complete\ndata: {\"card\""
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertIsNotNone(tail)
        self.assertIn("partial line", tail)

    def test_a_character_cut_by_the_end_of_the_stream_is_reported(self) -> None:
        frame = "event: preview\ndata: {\"meaning\":\"слон\"}\n\n".encode("utf-8")
        # Stop after the first byte of the last "н": the stream ends inside a two-byte
        # character rather than at a line boundary.
        stops_inside_a_character = frame[: frame.index("н".encode("utf-8")) + 1]
        events, tail = drive([stops_inside_a_character])
        self.assertEqual(events, [])
        self.assertIsNotNone(tail)
        self.assertIn("truncated UTF-8", tail)

    def test_bytes_that_are_not_utf_8_are_a_protocol_error_not_a_replacement_character(self) -> None:
        parser = poc_smoke.SseParser()
        with self.assertRaises(poc_smoke.SseProtocolError):
            parser.feed(b"event: accepted\ndata: {\"requestId\":\"a\xffb\"}\n\n")

    def test_a_clean_stream_reports_nothing_undelivered(self) -> None:
        for name in ("stored.sse", "generated.sse", "error.sse"):
            with self.subTest(fixture=name):
                _, tail = drive([fixture(name)])
                self.assertIsNone(tail)

    def test_hanging_up_after_the_preview_leaves_no_terminal_event_to_mistake_for_an_end(self) -> None:
        """What the smoke's interrupted lookup sees: a preview, and no terminal frame.

        The client's hang-up cuts the stream at a frame boundary, so the bytes it did
        read are not truncated — the interruption is that the terminal frame is simply
        absent. A caller that requires one must therefore look at the events, not at the
        tail, which is exactly how `poc-smoke.py` decides the lookup was interrupted.
        """
        payload = fixture("generated.sse")
        preview_end = payload.index(b"\n\n", payload.index(b"event: preview")) + 2
        events, _ = drive([payload[:preview_end]])
        names = [event.name for event in events]
        self.assertEqual(names, ["accepted", "preview"])
        self.assertTrue(poc_smoke.TERMINAL_EVENTS.isdisjoint(names), names)


class ScenarioEvidenceTest(unittest.TestCase):
    """The exit status and the evidence line must say the same thing about the run."""

    @staticmethod
    def log(*records) -> str:
        lines = [f"scenario: check {name} outcome={outcome}" for name, outcome in records]
        lines.append(poc_smoke.format_evidence(records))
        return "\n".join(lines) + "\n"

    def test_all_passing_checks_and_exit_zero_agree(self) -> None:
        self.assertEqual(poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "pass")), 0), [])

    def test_a_failed_check_and_a_nonzero_exit_agree(self) -> None:
        self.assertEqual(poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "fail")), 1), [])

    def test_success_claimed_with_a_failed_check_is_a_mismatch(self) -> None:
        problems = poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "fail")), 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("check(s) reported fail", problems[0])
        self.assertIn("b", problems[0])

    def test_failure_claimed_with_only_passing_checks_is_a_mismatch(self) -> None:
        problems = poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "pass")), 3)
        self.assertEqual(len(problems), 1)
        self.assertIn("every check its evidence recorded passed", problems[0])

    def test_a_scenario_that_recorded_no_checks_proves_nothing(self) -> None:
        empty = poc_smoke.format_evidence([]) + "\n"
        for status in (0, 1):
            with self.subTest(status=status):
                problems = poc_smoke.check_scenario_evidence(empty, status)
                self.assertEqual(len(problems), 1)
                self.assertIn("recorded no checks", problems[0])

    def test_a_log_with_no_evidence_line_records_nothing(self) -> None:
        captured = "scenario: check a outcome=pass\nscenario: result=pass checks=1\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("no evidence line", problems[0])

    def test_an_evidence_line_printed_twice_is_a_mismatch(self) -> None:
        captured = self.log(("a", "pass")) + poc_smoke.format_evidence([("a", "pass")]) + "\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertIn("2 evidence lines", problems[0])

    def test_output_after_the_evidence_line_undermines_the_claim(self) -> None:
        captured = self.log(("a", "pass")) + "Traceback (most recent call last): ...\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("not the evidence line", problems[0])

    def test_blank_lines_and_diagnostic_output_around_the_evidence_are_fine(self) -> None:
        captured = "warming up\n\n\n" + self.log(("a", "pass")) + "\n\n"
        self.assertEqual(poc_smoke.check_scenario_evidence(captured, 0), [])

    def test_a_payload_that_is_not_the_documented_object_is_refused(self) -> None:
        cases = {
            "poc-smoke-evidence: nope\n": "not JSON",
            "poc-smoke-evidence: []\n": "not an object",
            "poc-smoke-evidence: {\"checks\": {}}\n": "not a list",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\"}]}\n": "expected exactly ['name', 'outcome']",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"ok\"}]}\n": "expected pass or fail",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"\", \"outcome\": \"pass\"}]}\n": "no usable name",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"pass\", \"extra\": 1}]}\n": "expected exactly ['name', 'outcome']",
        }
        for captured, expected_fragment in cases.items():
            with self.subTest(evidence=captured):
                problems = poc_smoke.check_scenario_evidence(captured, 0)
                self.assertTrue(problems, captured)
                self.assertTrue(
                    any(expected_fragment in problem for problem in problems),
                    f"{problems} does not mention {expected_fragment!r}",
                )

    def test_a_check_reported_twice_is_not_a_verdict(self) -> None:
        captured = poc_smoke.format_evidence([("a", "pass"), ("a", "fail")]) + "\n"
        problems = poc_smoke.check_scenario_evidence(captured, 1)
        self.assertTrue(any("reported twice" in problem for problem in problems), problems)

    def test_an_evidence_document_with_stray_top_level_keys_is_refused(self) -> None:
        captured = "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"pass\"}], \"ran\": true}\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertTrue(any("expected exactly ['checks']" in problem for problem in problems), problems)

    def test_the_formatter_and_the_audit_are_agreeing_halves_of_the_same_contract(self) -> None:
        for records in ((("a", "pass"), ("b", "pass")), (("a", "pass"), ("b", "fail")), (("a", "fail"),)):
            with self.subTest(records=records):
                status = 0 if all(outcome == "pass" for _, outcome in records) else 1
                self.assertEqual(poc_smoke.check_scenario_evidence(self.log(*records), status), [])


class ModuleContractTest(unittest.TestCase):
    """The harness invokes this file the way the modes are documented."""

    def test_a_positional_base_url_selects_scenario_mode(self) -> None:
        options = poc_smoke.parse_args(["http://127.0.0.1:18081"])
        self.assertEqual(options, {"mode": "scenario", "base_url": "http://127.0.0.1:18081"})

    def test_the_default_phases_need_their_base_url_and_state_file(self) -> None:
        options = poc_smoke.parse_args(["--phase", "one", "--base-url", "http://127.0.0.1:18081", "--state", "/tmp/s.json"])
        self.assertEqual(options["mode"], "phase")
        self.assertEqual(options["phase"], "one")
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--phase", "two", "--base-url", "http://127.0.0.1:18081"])
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--phase", "three", "--base-url", "http://127.0.0.1:18081", "--state", "/tmp/s.json"])

    def test_the_audit_needs_the_status_it_is_auditing_against(self) -> None:
        options = poc_smoke.parse_args(["--check-evidence", "/tmp/x.log", "--scenario-status", "1"])
        self.assertEqual(options["mode"], "audit")
        self.assertEqual(options["scenario_status"], 1)
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--check-evidence", "/tmp/x.log"])
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--check-evidence", "/tmp/x.log", "--scenario-status", "not-a-number"])

    def test_a_non_loopback_base_url_is_refused_before_any_request(self) -> None:
        for base_url in ("http://example.invalid:18081", "http://127.0.0.1", "https://127.0.0.1:18081", "http://127.0.0.1:18081/api"):
            with self.subTest(base_url=base_url):
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_smoke.BackendClient(base_url)

    def test_the_edit_expectation_differs_from_the_fixture_only_in_the_corrected_text(self) -> None:
        smoke = poc_smoke.Smoke("http://127.0.0.1:18081")
        edited = smoke.edited_content
        self.assertEqual(edited["meaning"], poc_smoke.EDITED_MEANING)
        for key in ("source", "targets", "usageNotes", "origin"):
            self.assertEqual(edited[key], smoke.fake_generated[key])
        poc_smoke.require_valid_content(edited, "the expected edit")

    def test_the_shape_helpers_accept_the_shared_fixtures_and_refuse_a_half_card(self) -> None:
        for path in (poc_smoke.SEED_TIGHTEN_FIXTURE, poc_smoke.SEED_DIRTY_LAUNDRY_FIXTURE, poc_smoke.FAKE_GENERATED_FIXTURE):
            with self.subTest(fixture=path.name):
                poc_smoke.require_valid_content(poc_smoke.load_fixture(path), "the curated fixture")

        half = poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE)
        half["targets"][0]["variants"][0]["example"] = ""
        with self.assertRaises(poc_smoke.SmokeFailure):
            poc_smoke.require_valid_content(half, "a half-written card")

        envelope = {
            "id": "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
            "revision": 1,
            "updatedAt": "2026-12-11T10:05:00.412377Z",
            "provenance": {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"},
            "content": poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE),
        }
        self.assertEqual(poc_smoke.require_valid_card(envelope, "the shared fixture card"), envelope)
        for bad_timestamp in ("2026-12-11T10:05:00+01:00", "2026-12-11T10:05:00.1234567890Z", "2026-12-11 10:05:00Z"):
            with self.subTest(updatedAt=bad_timestamp):
                broken = dict(envelope, updatedAt=bad_timestamp)
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_smoke.require_valid_card(broken, "a card with a wrong timestamp")


if __name__ == "__main__":
    unittest.main(verbosity=2)
