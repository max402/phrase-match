#!/usr/bin/env python3
"""Contract tests for `scripts/live/evaluate.py` (GH-41).

    python3 scripts/live/test_evaluate.py

Every test drives the runner through its fake subprocess seam — `main`'s
`runner`, `holdouts_path`, `environ` and `clock` parameters — so the whole
suite makes zero model calls and never spawns `java` (AC4). What is proved
here is the ticket's contract, clause by clause:

- **CLI contract and opt-in (AC2).** Missing `--allow-live` or any other
  required flag, a non-positive `--max-calls`, a missing jar, a relative or
  in-checkout queue directory, and a queue directory that overlaps the owner's
  production queue — equal to it, nested under it, or containing it — are all
  usage failures with zero child attempts. The path checks compare filesystem
  identity, not spelling, so they are also proved with a differently
  capitalized spelling of the same directories. The cap example is pinned:
  three holdouts and `--max-calls 2` produce two child attempts, up to two
  pending files and one unattempted case.
- **Exact child arguments and input (AC3).** Each admitted case spawns exactly
  `java -jar <jar> draft generate --allow-model` with a stdin object of only
  the three LookupRequest fields; the expected meaning, alternatives and
  literal traps never appear in the child input.
- **Typed exits.** Exit 0 completes only when the pending artifact the child
  named satisfies #118's version 1 envelope for that same draftId; an empty
  object, a foreign schema version or another draft's artifact is
  `invalid-output` that keeps its raw text. Exit 4's `unsupported_phrase`,
  `output_limit`, `timeout` and `invalid_output` codes map to their outcome
  labels, everything else — including malformed exit-0 success output — is
  classified without raising, and failures count against the cap with no
  automatic retry.
- **Redaction and storage (AC5).** The raw draft text and the raw child
  response stay in the case artifacts inside the evaluation queue; the
  aggregate summary and the runner's stdout carry outcome and elapsed data
  only. Terminal elapsed comes from the injected monotonic clock.
- **A private queue.** Under the permissive umask `022` the evaluator still
  creates every queue directory mode `0700` and every report file mode `0600`,
  and it refuses an existing managed directory that another account owns or
  that grants group or other access — with zero children and nothing written.
"""

from __future__ import annotations

import importlib.util
import io
import json
import contextlib
import os
import pathlib
import stat
import sys
import tempfile
import unittest

EVALUATE_PATH = pathlib.Path(__file__).resolve().with_name("evaluate.py")
_spec = importlib.util.spec_from_file_location("evaluate", EVALUATE_PATH)
evaluate = importlib.util.module_from_spec(_spec)
sys.modules["evaluate"] = evaluate
_spec.loader.exec_module(evaluate)

# The seed corpus phrases in normalized form, for holdout fixtures that must
# not accidentally collide with them.
FAKE_SEED_PHRASES = {"закручивание гаек", "копаться в грязном белье"}

DRAFT_ID = "3f9c1c6e-8a2b-4d10-9c4d-7e5a1b2c3d4e"
DECOY_DRAFT_ID = "0b8a7d6c-5e4f-4a3b-8c2d-1e0f9a8b7c6d"


def make_record(case_id: str = "h-01", phrase: str = "бить баклуши") -> dict:
    """A syntactically valid holdout with sentinel answer fields, so a leak
    into the child input or the summary is greppable."""
    return {
        "id": case_id,
        "phrase": phrase,
        "expectedMeaning": f"MEANING-OF-{case_id.upper()}",
        "alternatives": [f"ALT-ONE-{case_id.upper()}", "ALT-TWO"],
        "literalTraps": [f"TRAP-TEXT-{case_id.upper()}"],
    }


def alternate_spelling(path: pathlib.Path) -> pathlib.Path:
    """The same path with the capitalization of every component flipped. On a
    case-insensitive filesystem this is the very same directory, while
    `resolve()` keeps the spelling it was handed — which is how a queue below
    an alternate spelling of the checkout or of the production queue used to
    slip past a lexical comparison."""
    return pathlib.Path(*[part.swapcase() for part in path.parts])


def filesystem_is_case_insensitive() -> bool:
    """Whether a differently capitalized name reaches an existing directory.
    The alternate-spelling checks mean nothing where it does not."""
    with tempfile.TemporaryDirectory(prefix="evaluate-case-") as probe:
        probe_dir = pathlib.Path(probe)
        (probe_dir / "case-probe").mkdir()
        return (probe_dir / "CASE-PROBE").is_dir()


def success_line(draft_id: str = DRAFT_ID) -> str:
    return json.dumps({"draftId": draft_id, "status": "pending"}) + "\n"


def artifact_document(draft_id: str = DRAFT_ID) -> dict:
    """The #118 version 1 pending artifact the completing fake child writes."""
    return {
        "schemaVersion": 1,
        "draftId": draft_id,
        "createdAt": "2026-12-14T00:00:00Z",
        "request": {"phrase": "бить баклуши", "sourceLanguage": "ru", "targetLanguages": ["de", "en"]},
        "card": {"variants": [{"language": "de", "text": f"RAW-DRAFT-TEXT-FOR-{draft_id[:4]}"}]},
        "provenance": {"runtime": "mac-studio", "model": "flash-next", "promptVersion": "v-test"},
    }


def contract_artifact(**overrides) -> str:
    """The contract artifact with the named fields replaced, so a wrong-envelope
    test changes exactly one clause of #118's shape at a time. A key mapped to
    `None` is dropped from the artifact."""
    document = artifact_document()
    for key, value in overrides.items():
        if value is None:
            document.pop(key, None)
        else:
            document[key] = value
    return json.dumps(document, ensure_ascii=False)


def artifact_text(draft_id: str = DRAFT_ID) -> str:
    return json.dumps(artifact_document(draft_id), ensure_ascii=False)


class ChildCall:
    """One recorded spawn of the fake child."""

    def __init__(self, argv, stdin_bytes, env, pending_before):
        self.argv = argv
        self.stdin = stdin_bytes
        self.env = env
        self.pending_before = pending_before


class FakeChild:
    """The subprocess seam: records every spawn and answers from a responder
    `fn(index, phrase, queue_dir) -> ChildResult`. The responder may write
    pending artifacts into the queue, exactly as a real child would."""

    def __init__(self, responder):
        self.responder = responder
        self.calls: list[ChildCall] = []

    def __call__(self, argv, stdin_bytes, env):
        queue_dir = pathlib.Path(env[evaluate.QUEUE_DIR_ENV])
        pending = queue_dir / "pending"
        pending_before = sorted(path.name for path in pending.iterdir()) if pending.is_dir() else []
        self.calls.append(ChildCall(argv, stdin_bytes, env, pending_before))
        phrase = json.loads(stdin_bytes.decode("utf-8"))["phrase"]
        return self.responder(len(self.calls) - 1, phrase, queue_dir)


def uuid_for_index(index: int) -> str:
    """A deterministic canonical lowercase UUID per call index."""
    return f"{index:08d}-0000-4000-8000-{index:012d}"


def completing_child() -> FakeChild:
    """A child that completes every case: it writes the pending artifact the
    success line names before answering, exactly as the real CLI does."""

    def respond(index, phrase, queue_dir):
        draft_id = uuid_for_index(index)
        (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
        (queue_dir / "pending" / f"{draft_id}.json").write_text(artifact_text(draft_id), encoding="utf-8")
        return evaluate.ChildResult(exit_code=0, stdout=success_line(draft_id), stderr="")

    return FakeChild(respond)


class SteppedClock:
    """A deterministic monotonic clock: every reading pops the next value."""

    def __init__(self, readings):
        self.readings = list(readings)

    def __call__(self) -> float:
        return self.readings.pop(0)


class EvaluateTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="evaluate-test-")
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)
        self.queue_dir = self.tmp / "eval-queue"
        self.jar = self.tmp / "app.jar"
        self.jar.write_bytes(b"fake boot jar")
        self.jar_real = os.path.realpath(str(self.jar))

        # Every test must reach the fake child seam: if any code path forgot
        # the seam and called the real subprocess.run, this patch fails the
        # test instead of spawning java (AC4).
        def explode(*args, **kwargs):
            raise AssertionError("the test suite must never reach subprocess.run")

        original_run = evaluate.subprocess.run
        evaluate.subprocess.run = explode
        self.addCleanup(setattr, evaluate.subprocess, "run", original_run)

    def mkdir_private(self, path: pathlib.Path) -> None:
        """Create a directory with mode `0700`, the mode the evaluator demands
        of every managed queue directory: a pre-existing `0755` directory is a
        usage failure on purpose, so a test that wants the run to be admitted
        has to create the directory as privately as the runner would."""
        path.mkdir()
        os.chmod(path, 0o700)

    def set_umask(self, mask: int) -> None:
        """Pin the mode bits a fresh file or directory would otherwise get, so
        a privacy test proves the evaluator's explicit mode and not whatever
        umask the shell happened to start the suite with."""
        previous = os.umask(mask)
        self.addCleanup(os.umask, previous)

    def mode_of(self, path: pathlib.Path) -> int:
        return stat.S_IMODE(path.stat().st_mode)

    def write_holdouts(self, records) -> pathlib.Path:
        path = self.tmp / "holdouts.json"
        path.write_text(json.dumps(records, ensure_ascii=False), encoding="utf-8")
        return path

    def base_argv(self, *, max_calls: int = 20, allow_live: bool = True, queue_dir=None, jar=None):
        argv = []
        if allow_live:
            argv.append("--allow-live")
        argv += ["--jar", jar if jar is not None else str(self.jar)]
        argv += ["--queue-dir", str(queue_dir if queue_dir is not None else self.queue_dir)]
        argv += ["--max-calls", str(max_calls)]
        return argv

    def run_main(self, argv, runner=None, holdouts_path=None, environ=None, clock=None):
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            code = evaluate.main(
                argv,
                runner=runner,
                holdouts_path=holdouts_path,
                environ=environ if environ is not None else {},
                clock=clock,
            )
        return code, stdout.getvalue()

    def require_case_insensitive_filesystem(self) -> None:
        """Where capitalization is significant an alternate spelling really is
        a second, empty directory, and the mixed-case checks prove nothing."""
        if not filesystem_is_case_insensitive():
            self.skipTest("this filesystem distinguishes capitalization")

    def assertUsageFailure(self, argv, runner, **kwargs):
        code, stdout = self.run_main(argv, runner=runner, **kwargs)
        self.assertEqual(code, evaluate.USAGE_EXIT)
        self.assertEqual(runner.calls, [], "a usage failure must spawn nothing")
        return code


# ---------------------------------------------------------------------------
# AC1: the shipped corpus.


class ShippedHoldoutsTests(EvaluateTest):
    def test_twenty_distinct_records_with_the_exact_record_shape(self):
        holdouts = evaluate.load_holdouts(evaluate.DEFAULT_HOLDOUTS_PATH, FAKE_SEED_PHRASES)
        self.assertEqual(len(holdouts), 20)
        ids = set()
        phrases = set()
        for record in holdouts:
            self.assertEqual(set(record), evaluate.HOLDOUT_KEYS)
            self.assertRegex(record["id"], r"^[a-z0-9-]+$")
            self.assertNotIn(record["id"], ids)
            ids.add(record["id"])
            normalized = evaluate.normalize_phrase(record["phrase"])
            self.assertTrue(normalized)
            self.assertNotIn(normalized, phrases)
            phrases.add(normalized)
            self.assertTrue(record["expectedMeaning"].strip())
            self.assertTrue(record["alternatives"])
            self.assertTrue(record["literalTraps"])

    def test_corpus_is_russian_and_excluded_from_the_real_seed_fixtures(self):
        seeds = evaluate.load_seed_phrases()
        self.assertEqual(seeds, FAKE_SEED_PHRASES)
        holdouts = evaluate.load_holdouts(evaluate.DEFAULT_HOLDOUTS_PATH, seeds)
        for record in holdouts:
            self.assertNotIn(evaluate.normalize_phrase(record["phrase"]), seeds)
        # The real corpus loads through the real loader against the real seeds.
        self.assertEqual(len(holdouts), evaluate.HOLDOUT_COUNT)


class HoldoutValidationTests(EvaluateTest):
    def test_a_seed_phrase_in_the_corpus_is_a_usage_failure(self):
        records = [make_record(f"h-{i:02d}", phrase=phrase) for i, phrase in enumerate(
            ["бить баклуши", "Закручивание гаек"] + [f"идиома-{i}" for i in range(18)], start=0)]
        path = self.write_holdouts(records)
        with self.assertRaises(evaluate.UsageError):
            evaluate.load_holdouts(path, FAKE_SEED_PHRASES)

    def test_duplicate_phrases_are_rejected(self):
        records = [make_record(f"h-{i:02d}", phrase="бить баклуши" if i < 2 else f"идиома-{i}") for i in range(20)]
        path = self.write_holdouts(records)
        with self.assertRaises(evaluate.UsageError):
            evaluate.load_holdouts(path, FAKE_SEED_PHRASES)

    def test_a_wrong_record_count_is_rejected_when_the_size_is_pinned(self):
        records = [make_record(f"h-{i:02d}", phrase=f"идиома-{i}") for i in range(19)]
        path = self.write_holdouts(records)
        with self.assertRaises(evaluate.UsageError):
            evaluate.load_holdouts(path, FAKE_SEED_PHRASES, required_count=20)
        # Without a pinned size the same corpus is admissible — the runner
        # serves the ticket's three-holdout cap examples.
        self.assertEqual(len(evaluate.load_holdouts(path, FAKE_SEED_PHRASES)), 19)

    def test_malformed_holdout_json_is_a_usage_failure_with_zero_children(self):
        # A routine corpus edit that breaks the JSON is a usage failure
        # (exit 2), not a traceback with exit 1.
        path = self.tmp / "holdouts.json"
        path.write_text('[{"id": "h-01", oops}', encoding="utf-8")
        runner = completing_child()
        self.assertUsageFailure(self.base_argv(), runner, holdouts_path=path)

    def test_invalid_utf8_holdout_file_is_a_usage_failure_with_zero_children(self):
        path = self.tmp / "holdouts-utf8.json"
        path.write_bytes(b'[{"id": "h-01", "phrase": "\xd0"}]')  # lone lead byte: not valid UTF-8
        runner = completing_child()
        self.assertUsageFailure(self.base_argv(), runner, holdouts_path=path)

    def test_expected_answers_must_not_sneak_into_the_lookup_fields(self):
        # A record that stuffs its expected meaning into extra keys fails the
        # exact-shape rule, which is what keeps the stdin redaction honest.
        record = make_record()
        record["expectedAnswer"] = "MEANING"
        path = self.write_holdouts([record] + [make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(1, 20)])
        with self.assertRaises(evaluate.UsageError):
            evaluate.load_holdouts(path, FAKE_SEED_PHRASES)


# ---------------------------------------------------------------------------
# AC2: the CLI contract, the opt-in and the explicit call limit.


class CliContractTests(EvaluateTest):
    def test_missing_allow_live_is_a_usage_failure_with_zero_children(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        argv = self.base_argv(allow_live=False)
        self.assertUsageFailure(argv, runner, holdouts_path=holdouts)
        self.assertUsageFailure(["--allow-liv", *argv], runner, holdouts_path=holdouts)

    def test_each_required_flag_is_enforced(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        full = self.base_argv()
        for flag in ("--jar", "--queue-dir", "--max-calls"):
            # Drop the flag and the value that follows it.
            argv = []
            index = 0
            while index < len(full):
                if full[index] == flag:
                    index += 2
                    continue
                argv.append(full[index])
                index += 1
            self.assertUsageFailure(argv, runner, holdouts_path=holdouts)

    def test_max_calls_must_be_a_positive_integer(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        for value in ("0", "-3", "abc", "2.5"):
            self.assertUsageFailure(self.base_argv(max_calls=value), runner, holdouts_path=holdouts)

    def test_jar_must_be_an_existing_file(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        self.assertUsageFailure(self.base_argv(jar=str(self.tmp / "missing.jar")), runner, holdouts_path=holdouts)

    def test_queue_dir_must_be_absolute(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        self.assertUsageFailure(self.base_argv(queue_dir="relative/queue"), runner, holdouts_path=holdouts)

    def test_queue_dir_must_be_outside_the_checkout(self):
        for queue_dir in (evaluate.REPO_ROOT, evaluate.REPO_ROOT / "coordination" / "eval-queue"):
            with self.subTest(queue_dir=str(queue_dir)):
                with self.assertRaisesRegex(evaluate.UsageError, "must be outside the checkout"):
                    evaluate.load_config(self.base_argv(queue_dir=queue_dir), {})

    def test_an_alternate_spelling_of_the_checkout_is_still_the_checkout(self):
        # The checkout exclusion compares filesystem identity: a queue spelled
        # below a differently capitalized checkout is the same directory, and
        # `resolve()` preserves the spelling it was given, so a lexical
        # comparison would admit it and drop the raw artifacts into the checkout.
        self.require_case_insensitive_filesystem()
        for queue_dir in (
            alternate_spelling(evaluate.REPO_ROOT),
            alternate_spelling(evaluate.REPO_ROOT / "coordination" / "eval-queue"),
            alternate_spelling(evaluate.REPO_ROOT / "scripts" / "live" / "eval-queue"),
        ):
            with self.subTest(queue_dir=str(queue_dir)):
                with self.assertRaisesRegex(evaluate.UsageError, "must be outside the checkout"):
                    evaluate.load_config(self.base_argv(queue_dir=queue_dir), {})
        # A genuine sibling — an alternate spelling of the checkout's parent,
        # then a name the checkout does not use — stays admissible, and the
        # guard must not turn into "nothing near the checkout".
        config = evaluate.load_config(
            self.base_argv(queue_dir=alternate_spelling(evaluate.REPO_ROOT.parent) / "eval-queue"),
            {},
        )
        self.assertEqual(
            config.resolved_queue_dir,
            (alternate_spelling(evaluate.REPO_ROOT.parent) / "eval-queue").resolve(),
        )

    def test_queue_dir_must_be_separate_from_the_production_queue(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        production = str(self.queue_dir)
        # Equality is not separation.
        self.assertUsageFailure(
            self.base_argv(),
            runner,
            holdouts_path=holdouts,
            environ={evaluate.QUEUE_DIR_ENV: production},
        )
        # An evaluation queue nested *under* the production queue overlaps it.
        self.assertUsageFailure(
            self.base_argv(queue_dir=self.queue_dir / "evals"),
            runner,
            holdouts_path=holdouts,
            environ={evaluate.QUEUE_DIR_ENV: str(self.queue_dir)},
        )
        # So does an evaluation root that *contains* the production queue.
        self.assertUsageFailure(
            self.base_argv(),
            runner,
            holdouts_path=holdouts,
            environ={evaluate.QUEUE_DIR_ENV: str(self.queue_dir / "production")},
        )
        # A different production queue is fine.
        code, _ = self.run_main(
            self.base_argv(),
            runner=runner,
            holdouts_path=holdouts,
            environ={evaluate.QUEUE_DIR_ENV: str(self.tmp / "production")},
            clock=SteppedClock([float(i) for i in range(200)]),
        )
        self.assertEqual(code, 0)

    def test_the_production_queue_guard_ignores_capitalization(self):
        # Separation is decided by filesystem identity in both directions, so
        # the same overlap spelled differently is still the same overlap — and
        # the sibling that is not an overlap stays a sibling.
        self.require_case_insensitive_filesystem()
        # Created privately: the evaluator refuses a group-readable queue
        # directory, and this test is about the production-queue overlap.
        self.mkdir_private(self.queue_dir)
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        for queue_dir, production in (
            # The same queue under two spellings.
            (self.queue_dir, alternate_spelling(self.queue_dir)),
            # A production queue nested under the evaluation root.
            (self.queue_dir, alternate_spelling(self.queue_dir) / "production"),
            # An evaluation queue nested under the production queue.
            (alternate_spelling(self.queue_dir) / "evals", self.queue_dir),
            (alternate_spelling(self.queue_dir) / "evals", alternate_spelling(self.queue_dir)),
        ):
            with self.subTest(queue_dir=str(queue_dir), production=str(production)):
                self.assertUsageFailure(
                    self.base_argv(queue_dir=queue_dir),
                    runner,
                    holdouts_path=holdouts,
                    environ={evaluate.QUEUE_DIR_ENV: str(production)},
                )
        # A differently spelled sibling production queue is separate.
        code, _ = self.run_main(
            self.base_argv(),
            runner=runner,
            holdouts_path=holdouts,
            environ={evaluate.QUEUE_DIR_ENV: str(alternate_spelling(self.tmp) / "production")},
            clock=SteppedClock([float(i) for i in range(200)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 20)

    def test_two_of_three_holdouts_attempted_is_the_pinned_cap_example(self):
        records = [make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)]
        holdouts = self.write_holdouts(records)
        runner = completing_child()
        code, out = self.run_main(
            self.base_argv(max_calls=2),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(10)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 2, "exactly two child attempts")
        summary = self.load_summary()
        self.assertEqual(summary["attempts"], 2)
        self.assertEqual(summary["unattemptedCaseIds"], ["h-02"])
        pending = sorted(path.name for path in (self.queue_dir / "pending").iterdir())
        self.assertLessEqual(len(pending), 2, "at most two pending files")
        self.assertEqual(summary["outcomes"]["unattempted"], 1)

    def load_summary(self) -> dict:
        evaluations = self.queue_dir / "evaluations"
        runs = sorted(evaluations.iterdir())
        self.assertEqual(len(runs), 1)
        return json.loads((runs[0] / "summary.json").read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# Startup and the exact child contract (AC3).


class StartupTests(EvaluateTest):
    def test_startup_creates_the_queue_layout_before_any_child_runs(self):
        def respond(index, phrase, queue_dir):
            # The child validates the queue it was pointed at (#90/#118): both
            # directories must already exist at the first spawn.
            self.assertTrue((queue_dir / "pending").is_dir())
            self.assertTrue((queue_dir / "approved").is_dir())
            return evaluate.ChildResult(exit_code=4, stdout="", stderr="timeout\n")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        code, _ = self.run_main(
            self.base_argv(), runner=runner, holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(100)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 20)

    def test_symlinked_queue_directories_are_usage_failures_with_zero_children(self):
        # A symlinked queue root, `pending`, `approved` or `evaluations`
        # directory could redirect the raw case data (rawDraftText, AC5)
        # outside the queue, so any such layout is rejected before the layout
        # is created or a child is spawned.
        for name in ("", "pending", "approved", "evaluations"):
            label = name or "root"
            with self.subTest(name=label):
                queue = self.tmp / f"queue-{label}"
                outside = self.tmp / f"outside-{label}"
                self.mkdir_private(outside)
                if name:
                    self.mkdir_private(queue)
                    (queue / name).symlink_to(outside, target_is_directory=True)
                else:
                    queue.symlink_to(outside, target_is_directory=True)
                runner = completing_child()
                holdouts = self.write_holdouts(
                    [make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)]
                )
                code, _ = self.run_main(
                    self.base_argv(queue_dir=queue), runner=runner, holdouts_path=holdouts
                )
                self.assertEqual(code, evaluate.USAGE_EXIT)
                self.assertEqual(runner.calls, [], "a symlinked layout spawns nothing")
                self.assertEqual(
                    sorted(path.name for path in outside.iterdir()), [],
                    "nothing was written through the symlink",
                )
                self.assertEqual(self.mode_of(outside), 0o700, "the symlink target kept its own mode")

    def test_child_environment_points_at_the_evaluation_queue(self):
        runner = completing_child()
        holdouts = self.write_holdouts(
            [make_record(f"h-{i:02d}", "бить баклуши" if i == 0 else f"идиома-{i}") for i in range(20)]
        )
        code, _ = self.run_main(
            self.base_argv(max_calls=1),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([0.0, 1.0]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 1)
        self.assertEqual(runner.calls[0].env[evaluate.QUEUE_DIR_ENV], str(self.queue_dir))

    def test_exact_child_arguments_and_lookup_request_input(self):
        runner = completing_child()
        records = [make_record(f"h-{i:02d}", "делать из мухи слона" if i == 0 else f"идиома-{i}") for i in range(20)]
        holdouts = self.write_holdouts(records)
        code, _ = self.run_main(
            self.base_argv(max_calls=1),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([0.0, 1.0]),
        )
        self.assertEqual(code, 0)
        call = runner.calls[0]
        self.assertEqual(call.argv, ["java", "-jar", self.jar_real, "draft", "generate", "--allow-model"])
        self.assertEqual(
            json.loads(call.stdin.decode("utf-8")),
            {"phrase": "делать из мухи слона", "sourceLanguage": "ru", "targetLanguages": ["de", "en"]},
        )
        self.assertEqual(set(json.loads(call.stdin.decode("utf-8"))), {"phrase", "sourceLanguage", "targetLanguages"})

    def test_expected_answers_never_appear_in_the_child_input(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        code, _ = self.run_main(
            self.base_argv(max_calls=20),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(100)]),
        )
        self.assertEqual(code, 0)
        for index, call in enumerate(runner.calls):
            stdin = call.stdin.decode("utf-8")
            case_id = f"h-{index:02d}"
            self.assertNotIn(f"MEANING-OF-{case_id.upper()}", stdin)
            self.assertNotIn(f"TRAP-TEXT-{case_id.upper()}", stdin)
            self.assertNotIn(f"ALT-ONE-{case_id.upper()}", stdin)
            for answer_field in ("expectedMeaning", "alternatives", "literalTraps", "id"):
                self.assertNotIn(f'"{answer_field}"', stdin)


# ---------------------------------------------------------------------------
# A private evaluation queue (AC5): the captured draft text never becomes
# readable by another local account, and never lands in a directory one owns.


class QueuePrivacyTests(EvaluateTest):
    def test_queue_directories_and_report_files_stay_private_under_a_permissive_umask(self):
        # umask 022 is what would leave the queue 0755 and the case files 0644:
        # the evaluator sets its own modes instead, whatever the ambient umask.
        self.set_umask(0o022)
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        run_directory = sorted((self.queue_dir / "evaluations").iterdir())[0]
        for directory in (
            self.queue_dir,
            self.queue_dir / "pending",
            self.queue_dir / "approved",
            self.queue_dir / "evaluations",
            run_directory,
        ):
            with self.subTest(directory=str(directory.relative_to(self.tmp))):
                self.assertEqual(self.mode_of(directory), 0o700)
        for name in ("h-00.json", "summary.json"):
            with self.subTest(name=name):
                self.assertEqual(self.mode_of(run_directory / name), 0o600)

    def test_the_ancestors_of_a_deep_queue_that_the_run_creates_are_private_too(self):
        self.set_umask(0o022)
        queue_dir = self.tmp / "parents" / "below" / "eval-queue"
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(queue_dir=queue_dir, max_calls=1),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([0.0, 1.0]),
        )
        self.assertEqual(code, 0)
        for directory in (self.tmp / "parents", self.tmp / "parents" / "below", queue_dir):
            with self.subTest(directory=str(directory.relative_to(self.tmp))):
                self.assertEqual(self.mode_of(directory), 0o700)

    def test_a_managed_directory_that_grants_group_or_other_access_is_a_usage_failure(self):
        self.set_umask(0o022)
        for name in ("", "pending", "approved", "evaluations"):
            label = name or "root"
            for mode in (0o755, 0o750):
                with self.subTest(name=label, mode=f"{mode:04o}"):
                    queue = self.tmp / f"leaky-{label}-{mode:04o}"
                    self.mkdir_private(queue)
                    if name:
                        (queue / name).mkdir()
                        os.chmod(queue / name, mode)
                    else:
                        os.chmod(queue, mode)
                    runner = completing_child()
                    holdouts = self.write_holdouts(
                        [make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)]
                    )
                    code, _ = self.run_main(
                        self.base_argv(queue_dir=queue), runner=runner, holdouts_path=holdouts
                    )
                    self.assertEqual(code, evaluate.USAGE_EXIT)
                    self.assertEqual(runner.calls, [], "a leaky queue spawns nothing")
                    self.assertEqual(
                        sorted(path.name for path in queue.rglob("*")),
                        [name] if name else [],
                        "the run created no queue layout inside a leaky queue",
                    )

    def test_a_managed_directory_of_another_account_is_a_usage_failure_with_zero_children(self):
        if not hasattr(os, "getuid"):
            self.skipTest("this platform has no per-account uids")
        self.set_umask(0o022)
        queue = self.tmp / "foreign-queue"
        # Private, so the owning account is the only reason for the rejection.
        self.mkdir_private(queue)
        original_getuid = evaluate.os.getuid
        evaluate.os.getuid = lambda: original_getuid() + 1
        self.addCleanup(setattr, evaluate.os, "getuid", original_getuid)
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(self.base_argv(queue_dir=queue), runner=runner, holdouts_path=holdouts)
        self.assertEqual(code, evaluate.USAGE_EXIT)
        self.assertEqual(runner.calls, [], "a queue another account owns spawns nothing")
        self.assertEqual(list(queue.rglob("*")), [], "the run created nothing in a foreign queue")

    def test_a_pre_existing_private_queue_is_still_admissible_for_a_rerun(self):
        # The guard is about leaking the draft text, not about refusing a queue
        # the evaluator itself made during an earlier run.
        self.set_umask(0o022)
        argv = self.base_argv(max_calls=1)
        for directory in evaluate.managed_directories(evaluate.load_config(argv, {})):
            self.mkdir_private(directory)
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            argv,
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([0.0, 1.0]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 1)


# ---------------------------------------------------------------------------
# Typed exits and the cap semantics.


class TypedExitTests(EvaluateTest):
    def run_one(self, result_factory, max_calls=1):
        runner = FakeChild(lambda index, phrase, queue_dir: result_factory(index, phrase, queue_dir))
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, out = self.run_main(
            self.base_argv(max_calls=max_calls),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(100)]),
        )
        return code, out, self.load_summary_via(runner)

    def load_summary_via(self, runner):
        return json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "summary.json").read_text(encoding="utf-8")
        )

    def outcomes_of(self, summary):
        return {entry["caseId"]: entry["outcome"] for entry in summary["elapsedSeconds"]["cases"]}

    def attempted_outcomes(self, summary):
        # `unattempted` is the ceiling's doing, not the child's; the outcome
        # mapping under test covers the cases that actually ran.
        return {name: count for name, count in summary["outcomes"].items() if name != "unattempted"}

    def test_exit_four_adapter_codes_map_to_their_outcome_labels(self):
        cases = [
            ("unsupported_phrase\n", "unsupported"),
            ("output_limit\n", "output-limit"),
            ("timeout\n", "timeout"),
            ("invalid_output\n", "invalid-output"),
        ]
        for stderr_code, expected in cases:
            with self.subTest(stderr_code=stderr_code):
                self.queue_dir = self.tmp / f"queue-{stderr_code.strip()}"
                code, _, summary = self.run_one(
                    lambda index, phrase, queue_dir, code=stderr_code: evaluate.ChildResult(4, "", code)
                )
                self.assertEqual(code, 0)
                self.assertEqual(self.attempted_outcomes(summary), {expected: 1})
                case_artifact = json.loads(
                    (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
                )
                self.assertEqual(case_artifact["childExitCode"], 4)
                self.assertEqual(case_artifact["childStderrCode"], stderr_code.strip())

    def test_unknown_adapter_code_and_other_exits_are_other(self):
        for result in (
            evaluate.ChildResult(4, "", "rate_limited\n"),
            evaluate.ChildResult(2, "", "invalid_input\n"),
            evaluate.ChildResult(2, "", "invalid_usage\n"),
            evaluate.ChildResult(3, "", "invalid_configuration\n"),
            evaluate.ChildResult(5, "", "queue_error\n"),
            evaluate.ChildResult(9, "", ""),
        ):
            with self.subTest(exit_code=result.exit_code, stderr=result.stderr):
                self.queue_dir = self.tmp / f"queue-{result.exit_code}-{abs(hash(result.stderr))}"
                _, _, summary = self.run_one(lambda index, phrase, queue_dir, result=result: result)
                self.assertEqual(self.attempted_outcomes(summary), {"other": 1})

    def test_completed_case_reads_only_the_artifact_the_child_named(self):
        # A decoy pending artifact must never be read: only the file the
        # success line identifies.
        def respond(index, phrase, queue_dir):
            (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
            (queue_dir / "pending" / f"{DECOY_DRAFT_ID}.json").write_text(
                artifact_text(DECOY_DRAFT_ID), encoding="utf-8"
            )
            (queue_dir / "pending" / f"{DRAFT_ID}.json").write_text(artifact_text(DRAFT_ID), encoding="utf-8")
            return evaluate.ChildResult(0, success_line(DRAFT_ID), "")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        case_artifact = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
        )
        self.assertEqual(case_artifact["outcome"], "completed")
        self.assertEqual(case_artifact["rawResponse"], success_line(DRAFT_ID))
        self.assertEqual(case_artifact["rawDraftText"], artifact_text(DRAFT_ID))
        self.assertNotIn(DECOY_DRAFT_ID, case_artifact["rawDraftText"])

    def test_cap_failure_example_exit_four_output_limit_counts_as_one_attempt(self):
        runner = FakeChild(lambda index, phrase, queue_dir: evaluate.ChildResult(4, "", "output_limit\n"))
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        summary = self.load_summary_via(runner)
        self.assertEqual(summary["attempts"], 1)
        self.assertEqual(self.attempted_outcomes(summary), {"output-limit": 1})

    def test_failures_count_against_the_cap_and_no_case_is_retried(self):
        # Every case fails; with a ceiling of two, the third case is never
        # attempted and no case is spawned twice.
        runner = FakeChild(lambda index, phrase, queue_dir: evaluate.ChildResult(4, "", "timeout\n"))
        records = [make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)]
        holdouts = self.write_holdouts(records)
        code, _ = self.run_main(
            self.base_argv(max_calls=2), runner=runner, holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(10)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 2, "failures count against the cap; zero retries")
        phrases = [json.loads(call.stdin.decode("utf-8"))["phrase"] for call in runner.calls]
        self.assertEqual(phrases, ["идиома-0", "идиома-1"], "each case attempted exactly once, in order")
        summary = self.load_summary_via(runner)
        self.assertEqual(summary["attempts"], 2)
        self.assertEqual(summary["outcomes"], {"timeout": 2, "unattempted": 1})


class MalformedSuccessTests(EvaluateTest):
    def run_success_variant(self, stdout: str, *, write_artifact: bool = True, artifact: str | None = None):
        def respond(index, phrase, queue_dir):
            if write_artifact:
                (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
                (queue_dir / "pending" / f"{DRAFT_ID}.json").write_text(
                    artifact if artifact is not None else artifact_text(), encoding="utf-8"
                )
            return evaluate.ChildResult(0, stdout, "")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        summary = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "summary.json").read_text(encoding="utf-8")
        )
        return summary

    def test_malformed_exit_zero_output_is_invalid_output(self):
        variants = [
            "not json at all\n",
            success_line() + success_line(),  # two lines
            "\n",  # empty
            json.dumps({"draftId": DRAFT_ID}) + "\n",  # missing status
            json.dumps({"draftId": DRAFT_ID, "status": "approved"}) + "\n",  # generate must pending
            json.dumps({"draftId": DRAFT_ID.upper(), "status": "pending"}) + "\n",  # not lowercase
            json.dumps({"draftId": "../etc/passwd", "status": "pending"}) + "\n",  # not a UUID at all
            json.dumps({"draftId": 7, "status": "pending"}) + "\n",  # wrong type
        ]
        for stdout in variants:
            with self.subTest(stdout=stdout[:40]):
                self.queue_dir = self.tmp / f"mq-{abs(hash(stdout))}"
                summary = self.run_success_variant(stdout)
                self.assertEqual(
            {k: v for k, v in summary["outcomes"].items() if k != "unattempted"}, {"invalid-output": 1}
        )

    def test_missing_pending_artifact_is_invalid_output(self):
        summary = self.run_success_variant(success_line(), write_artifact=False)
        self.assertEqual(
            {k: v for k, v in summary["outcomes"].items() if k != "unattempted"}, {"invalid-output": 1}
        )

    def test_unparsable_pending_artifact_is_invalid_output_but_keeps_the_raw_text(self):
        self.queue_dir = self.tmp / "mq-artifact"
        runner = FakeChild(lambda index, phrase, queue_dir: None)  # replaced below

        def respond(index, phrase, queue_dir):
            (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
            (queue_dir / "pending" / f"{DRAFT_ID}.json").write_text("{broken json", encoding="utf-8")
            return evaluate.ChildResult(0, success_line(), "")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        case_artifact = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
        )
        self.assertEqual(case_artifact["outcome"], "invalid-output")
        self.assertEqual(case_artifact["rawDraftText"], "{broken json")

    def test_an_envelope_that_fails_the_artifact_contract_is_invalid_output(self):
        # Every variant is parseable JSON at the path the success line names, so
        # only the #118 envelope check tells a completed draft from a wrong
        # artifact — and the run must not count the wrong one as completed.
        variants = [
            ("empty object", "{}"),
            ("not an object", "[1,2,3]"),
            ("schemaVersion 2", contract_artifact(schemaVersion=2)),
            ("schemaVersion true", contract_artifact(schemaVersion=True)),
            ("schemaVersion 1.0", contract_artifact(schemaVersion=1.0)),
            ("draftId differs from the success line", contract_artifact(draftId=DECOY_DRAFT_ID)),
            ("draftId is not a UUID", contract_artifact(draftId="draft-1")),
            ("createdAt is not canonical UTC", contract_artifact(createdAt="2026-12-14 00:00:00")),
            ("request is not a LookupRequest", contract_artifact(request={"phrase": "бить баклуши"})),
            ("card is not an object", contract_artifact(card="RAW-DRAFT-TEXT")),
            ("provenance is missing", contract_artifact(provenance=None)),
        ]
        for index, (label, artifact) in enumerate(variants):
            with self.subTest(label=label):
                self.queue_dir = self.tmp / f"envelope-{index}"
                summary = self.run_success_variant(success_line(), artifact=artifact)
                self.assertEqual(
                    {k: v for k, v in summary["outcomes"].items() if k != "unattempted"},
                    {"invalid-output": 1},
                )
                case_artifact = json.loads(
                    (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
                )
                self.assertEqual(case_artifact["outcome"], "invalid-output")
                self.assertEqual(
                    case_artifact["rawDraftText"], artifact,
                    "the wrong artifact keeps its raw text in the private case record",
                )

    def test_a_non_utf8_pending_artifact_is_invalid_output_and_later_cases_still_run(self):
        # UnicodeDecodeError is a ValueError, not an OSError: an invalid UTF-8
        # pending file must classify that case invalid-output and leave the
        # rest of the run going, instead of aborting with a traceback.
        bad_bytes = b"\xff\xfe not utf-8"

        def respond(index, phrase, queue_dir):
            draft_id = uuid_for_index(index)
            (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
            artifact = queue_dir / "pending" / f"{draft_id}.json"
            if index == 0:
                artifact.write_bytes(bad_bytes)
            else:
                artifact.write_text(artifact_text(draft_id), encoding="utf-8")
            return evaluate.ChildResult(0, success_line(draft_id), "")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=2),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(10)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 2, "the bad artifact must not abort the run")
        run_directory = sorted((self.queue_dir / "evaluations").iterdir())[0]
        first = json.loads((run_directory / "h-00.json").read_text(encoding="utf-8"))
        second = json.loads((run_directory / "h-01.json").read_text(encoding="utf-8"))
        self.assertEqual(first["outcome"], "invalid-output")
        self.assertEqual(first["rawDraftText"], bad_bytes.decode("latin-1"))
        self.assertEqual(second["outcome"], "completed")
        summary = json.loads((run_directory / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["outcomes"], {"invalid-output": 1, "completed": 1, "unattempted": 1})

    def test_a_symlinked_pending_artifact_is_invalid_output_and_is_not_followed(self):
        # A leftover pending/<uuid>.json symlink must not be read through: the
        # named path has to be a regular file inside pending/.
        target = self.tmp / "outside-artifact.json"
        target.write_text(artifact_text(DRAFT_ID), encoding="utf-8")

        def respond(index, phrase, queue_dir):
            (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
            (queue_dir / "pending" / f"{DRAFT_ID}.json").symlink_to(target)
            return evaluate.ChildResult(0, success_line(DRAFT_ID), "")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([0.0, 1.0]),
        )
        self.assertEqual(code, 0)
        case_artifact = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
        )
        self.assertEqual(case_artifact["outcome"], "invalid-output")
        self.assertIsNone(case_artifact["rawDraftText"])
        self.assertEqual(target.read_text(encoding="utf-8"), artifact_text(DRAFT_ID))

    def test_the_matching_contract_artifact_is_the_only_way_to_complete(self):
        # The positive half of the same rule: the artifact #118 writes for the
        # id the child named still completes, and its raw text is what lands in
        # the case record.
        self.queue_dir = self.tmp / "envelope-matching"
        summary = self.run_success_variant(success_line(), artifact=artifact_text(DRAFT_ID))
        self.assertEqual(
            {k: v for k, v in summary["outcomes"].items() if k != "unattempted"}, {"completed": 1}
        )
        case_artifact = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "h-00.json").read_text(encoding="utf-8")
        )
        self.assertEqual(case_artifact["rawDraftText"], artifact_text(DRAFT_ID))


# ---------------------------------------------------------------------------
# Elapsed, aggregation, redaction (AC5) and the zero-model-call guarantee.


class ReportTests(EvaluateTest):
    def test_terminal_elapsed_uses_the_monotonic_clock_and_aggregates(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        # Two readings per case: before the spawn and after the classification.
        code, out = self.run_main(
            self.base_argv(max_calls=2),
            runner=runner,
            holdouts_path=holdouts,
            clock=SteppedClock([10.0, 42.5, 20.0, 20.25]),
        )
        self.assertEqual(code, 0)
        summary = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "summary.json").read_text(encoding="utf-8")
        )
        self.assertEqual(summary["attempts"], 2)
        cases = summary["elapsedSeconds"]["cases"]
        self.assertEqual(cases[0]["elapsedSeconds"], 32.5)
        self.assertEqual(cases[1]["elapsedSeconds"], 0.25)
        self.assertEqual(summary["elapsedSeconds"]["total"], 32.75)
        self.assertEqual(cases[2]["caseId"], "h-02")
        self.assertEqual(cases[2]["outcome"], "unattempted")
        self.assertIsNone(cases[2]["elapsedSeconds"])

    def test_summary_aggregates_outcomes_for_the_report(self):
        def respond(index, phrase, queue_dir):
            if index == 0:
                (queue_dir / "pending").mkdir(parents=True, exist_ok=True)
                (queue_dir / "pending" / f"{DRAFT_ID}.json").write_text(artifact_text(), encoding="utf-8")
                return evaluate.ChildResult(0, success_line(), "")
            if index == 1:
                return evaluate.ChildResult(4, "", "timeout\n")
            return evaluate.ChildResult(4, "", "output_limit\n")

        runner = FakeChild(respond)
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, _ = self.run_main(
            self.base_argv(max_calls=3), runner=runner, holdouts_path=holdouts,
            clock=SteppedClock([float(i) for i in range(20)]),
        )
        self.assertEqual(code, 0)
        summary = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "summary.json").read_text(encoding="utf-8")
        )
        self.assertEqual(summary["outcomes"], {"completed": 1, "timeout": 1, "output-limit": 1})
        self.assertEqual(summary["holdoutCount"], 3)
        self.assertEqual(summary["maxCalls"], 3)
        self.assertEqual(summary["attempts"], 3)
        self.assertEqual(summary["unattemptedCaseIds"], [])

    def test_raw_draft_text_stays_in_the_queue_and_out_of_summary_and_stdout(self):
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(3)])
        code, out = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        run_directory = sorted((self.queue_dir / "evaluations").iterdir())[0]
        summary_text = (run_directory / "summary.json").read_text(encoding="utf-8")
        self.assertNotIn("RAW-DRAFT-TEXT", summary_text, "the aggregate summary carries no raw draft text")
        self.assertNotIn("MEANING-OF", summary_text)
        self.assertNotIn("RAW-DRAFT-TEXT", out, "stdout carries outcome and elapsed data only")
        self.assertNotIn("MEANING-OF", out)
        # The case artifact inside the evaluation queue keeps the raw text.
        case_artifact = json.loads((run_directory / "h-00.json").read_text(encoding="utf-8"))
        self.assertIn("RAW-DRAFT-TEXT", case_artifact["rawDraftText"])
        self.assertEqual(case_artifact["rawResponse"], success_line(uuid_for_index(0)))

    def test_the_shipped_corpus_runs_end_to_end_through_the_fake_child(self):
        # AC4 at its strongest: the real 20-record corpus, the real seed
        # exclusion and the real CLI, with a fake child — zero model calls.
        runner = completing_child()
        code, out = self.run_main(
            self.base_argv(max_calls=20),
            runner=runner,
            clock=SteppedClock([float(i) for i in range(100)]),
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 20)
        summary = json.loads(
            (sorted((self.queue_dir / "evaluations").iterdir())[0] / "summary.json").read_text(encoding="utf-8")
        )
        self.assertEqual(summary["outcomes"], {"completed": 20})
        self.assertIn("evaluate: attempts=20", out)


class SeamTests(EvaluateTest):
    def test_a_full_run_reaches_the_fake_seam_and_never_the_real_subprocess(self):
        # EvaluateTest.setUp installs an exploding patch for
        # evaluate.subprocess.run around every test, so this complete run
        # proves the fake seam is the only spawn path (AC4).
        runner = completing_child()
        holdouts = self.write_holdouts([make_record(f"h-{i:02d}", f"идиома-{i}") for i in range(20)])
        code, _ = self.run_main(
            self.base_argv(max_calls=1), runner=runner, holdouts_path=holdouts, clock=SteppedClock([0.0, 1.0])
        )
        self.assertEqual(code, 0)
        self.assertEqual(len(runner.calls), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
