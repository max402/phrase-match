#!/usr/bin/env python3
"""The repeatable holdout evaluator for the owner draft path (GH-41, poc-plan §11).

One invocation measures the actual owner draft path on a blind corpus: for every
admitted holdout it spawns exactly one

    java -jar <boot-jar> draft generate --allow-model

child by argv, feeds it a single strict UTF-8 `LookupRequest` JSON object on
stdin — `{phrase, sourceLanguage:"ru", targetLanguages:["de","en"]}` and nothing
else, so the expected answers never reach the child (AC3) — and records what
comes back. There are no automatic retries and no aggregate usage cap of its
own beyond the explicit `--max-calls` ceiling: a failed attempt is one attempt,
counted against the cap exactly like a successful one.

Invocation (poc-plan §11 makes every model attempt explicit):

    python3 scripts/live/evaluate.py --allow-live --jar <boot-jar> \\
        --queue-dir <absolute-path> --max-calls <positive-int>

All four are required. `--allow-live` is the opt-in: without it the runner is a
usage failure and zero children are spawned. The queue directory is the
*evaluation* queue — an absolute path outside the checkout, separate from the
owner's production queue (`PHRASEMATCH_DRAFT_QUEUE_DIR` if set) — and it is
passed to every child as that environment variable, so the pending artifacts
(#118: `pending/<uuid>.json`) land in the evaluation queue, never in the
production one.

Exit codes of the runner itself: `0` the run completed and its artifacts were
written (individual cases may still have failed — the report carries that),
`2` usage failure (bad or missing flag, unusable jar or queue directory,
unusable holdouts), `3` runtime failure (the queue could not be written).

Classification. The child (#90) exits `0` printing exactly one JSON line
`{draftId, status}`; `2` `invalid_usage`/`invalid_input`; `3`
`invalid_configuration`; `4` a lowercase adapter code; `5` `queue_error` — one
fixed code on stderr with empty stdout. The runner maps:

- exit 0 with a well-formed `pending` success line **and** a readable pending
  artifact that satisfies #118's version 1 envelope and carries the same
  `draftId` the success line named → `completed`;
- exit 4 with `unsupported_phrase` → `unsupported`;
- exit 4 with `output_limit` → `output-limit`;
- exit 4 with `timeout` → `timeout`;
- exit 4 with `invalid_output`, a malformed exit-0 success line, or a pending
  artifact that is missing, unreadable or fails the artifact contract (a bare
  `{}`, another `draftId`, another schema version, a non-object `card`) →
  `invalid-output`;
- everything else → `other` (the child's exit code and stderr code are kept in
  the case artifact so the report stays readable).

Merely parsing at the reported path is not completion: a JSON document that is
not the #118 artifact is an output failure of the draft path, and its raw text
still lands in the private case record.

Storage. For every case — attempted or not — the run writes case-level
artifacts under `<queue-dir>/evaluations/<run-id>/`, and one aggregate summary
beside them. Each attempted case's artifact keeps the raw child stdout, the raw
stderr and, for a completed case, the raw pending-artifact text: the raw draft
text stays in the evaluation queue (AC5) and never appears on stdout or in the
aggregate summary. What the run creates there stays private to the evaluator:
the queue directories are made mode `0700` and the report files mode `0600`
whatever the umask is, and an existing managed directory that is a symlink,
belongs to another account or grants group or other access is a usage failure
before the first child, so the captured draft text is never written where
another local account could read or replace it. Terminal elapsed per case is
measured with a monotonic timer from before the spawn to after the
classification, and the summary aggregates those elapsed values and the outcome
counts for the report.

The subprocess seam. `run_evaluation` takes the spawn function and the clock as
parameters, so the test suite (`test_evaluate.py`) drives the whole contract —
startup, cap, arguments, input, typed exits, malformed success output, the
artifact contract, the private queue modes and rejections, and redaction —
through a fake child with zero model calls (AC4).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import unicodedata
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_HOLDOUTS_PATH = Path(__file__).resolve().with_name("holdouts.json")
SEED_FIXTURE_GLOB = "contract/fixtures/seed/*.json"

# The runner's own exit codes: 2 is the usage failure of every precondition,
# 3 is a runtime failure after the run has been admitted.
USAGE_EXIT = 2
RUNTIME_EXIT = 3

# The child's stdin cap (#90): one strict UTF-8 LookupRequest object, 8 KiB.
CHILD_STDIN_CAP_BYTES = 8 * 1024

# The fixed child argv tail after `java -jar <jar>` (#90): the exact opted-in
# generate command, nothing more.
CHILD_ARGV_TAIL = ("draft", "generate", "--allow-model")

# The queue environment variable #90 reads to find the review queue.
QUEUE_DIR_ENV = "PHRASEMATCH_DRAFT_QUEUE_DIR"

# Outcome labels of the report. `unattempted` is not a child outcome: it marks
# a case the run never reached because the --max-calls ceiling was hit first.
COMPLETED = "completed"
UNSUPPORTED = "unsupported"
OUTPUT_LIMIT = "output-limit"
TIMEOUT = "timeout"
INVALID_OUTPUT = "invalid-output"
OTHER = "other"
UNATTEMPTED = "unattempted"

# The typed adapter codes of an exit-4 child (#40's DraftFailureCode, spelled
# the way #90 puts them on stderr). Any other lowercase code is `other`.
ADAPTER_CODE_OUTCOMES = {
    "unsupported_phrase": UNSUPPORTED,
    "output_limit": OUTPUT_LIMIT,
    "timeout": TIMEOUT,
    "invalid_output": INVALID_OUTPUT,
}

# A canonical lowercase UUID (#90's draftId). The child's stdout is untrusted
# input that becomes a path component, so anything else is malformed.
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

# A holdout id must be safe as one filename component under the run directory.
CASE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")

# The exact record shape of a holdout (the ticket's Interfaces section).
HOLDOUT_KEYS = {"id", "phrase", "expectedMeaning", "alternatives", "literalTraps"}
HOLDOUT_COUNT = 20

# The modes of everything the evaluator creates in the evaluation queue. The
# captured draft text and raw child output are private, so no group or other
# bit may be set on a queue directory or a report file; `os.mkdir` and
# `os.open` both mask their requested mode with the process umask, so the mode
# is set explicitly after the object exists.
PRIVATE_DIR_MODE = 0o700
PRIVATE_FILE_MODE = 0o600

# The version 1 pending-artifact envelope #118 writes, and the canonical UTC
# form of its `createdAt`. An exit-0 child only completes when the file its
# success line names carries exactly this shape for exactly that draftId.
ARTIFACT_KEYS = {"schemaVersion", "draftId", "createdAt", "request", "card", "provenance"}
ARTIFACT_REQUEST_KEYS = {"phrase", "sourceLanguage", "targetLanguages"}
CANONICAL_UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")


class UsageError(Exception):
    """A precondition of the run is false: report it and spawn nothing."""


@dataclass(frozen=True)
class EvaluationConfig:
    jar: str
    queue_dir: Path
    resolved_queue_dir: Path
    max_calls: int


@dataclass(frozen=True)
class ChildResult:
    """What one spawned child produced: its exit code and its two streams."""

    exit_code: int
    stdout: str
    stderr: str


def normalize_phrase(value: str) -> str:
    """The comparison form of a phrase, mirroring the backend's
    `PhraseNormalization`: NFC, collapse Unicode whitespace runs to one space,
    trim, lowercase, NFC again. Only used to exclude seed phrases from the
    holdouts — never to build the child input, which carries the phrase exactly
    as the holdout stores it."""
    collapsed = " ".join(value.split())
    return unicodedata.normalize("NFC", collapsed).casefold()


def load_seed_phrases(repo_root: Path = REPO_ROOT) -> set[str]:
    """The normalized phrases of the seed corpus, so the holdouts can be
    proved excluded from it at startup (AC1). A missing or unreadable corpus is
    a usage failure: the exclusion check cannot be skipped silently."""
    seeds = sorted((repo_root / "contract" / "fixtures" / "seed").glob("*.json"))
    if not seeds:
        raise UsageError(f"no seed fixtures found at {repo_root / SEED_FIXTURE_GLOB}")
    phrases: set[str] = set()
    for seed in seeds:
        try:
            document = json.loads(seed.read_text(encoding="utf-8"))
            phrase = document["source"]["phrase"]
        except (OSError, ValueError, KeyError, TypeError) as error:
            raise UsageError(f"seed fixture {seed.name} is unreadable: {error}") from error
        if not isinstance(phrase, str) or not phrase.strip():
            raise UsageError(f"seed fixture {seed.name} carries no source phrase")
        phrases.add(normalize_phrase(phrase))
    return phrases


def load_holdouts(path: Path, seed_phrases: set[str], required_count: int | None = None) -> list[dict]:
    """Load and validate the holdout corpus: distinct records, each exactly
    `{id,phrase,expectedMeaning,alternatives,literalTraps}`, none of them a
    seed phrase, and every child input within the 8 KiB cap the child
    enforces. `required_count` pins the corpus size — the shipped file must
    carry exactly `HOLDOUT_COUNT` records (AC1), while the runner itself also
    serves smaller corpora (the ticket's cap examples run three holdouts).
    Everything here decides before any child is spawned."""
    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        # ValueError covers malformed JSON and invalid UTF-8: a routine corpus
        # edit is a usage failure (exit 2), not a traceback.
        raise UsageError(f"holdout file {path} is unreadable: {error}") from error
    if not isinstance(document, list) or not document or (
        required_count is not None and len(document) != required_count
    ):
        count = len(document) if isinstance(document, list) else "not a list"
        expected = f" of {required_count} records" if required_count is not None else ""
        raise UsageError(f"holdout file must be a non-empty list{expected}, got {count}")

    holdouts: list[dict] = []
    seen_ids: set[str] = set()
    seen_phrases: dict[str, str] = {}
    for index, record in enumerate(document):
        label = f"holdout #{index}"
        if not isinstance(record, dict) or set(record) != HOLDOUT_KEYS:
            raise UsageError(f"{label} must have exactly the keys {sorted(HOLDOUT_KEYS)}")
        case_id = record["id"]
        phrase = record["phrase"]
        if not isinstance(case_id, str) or not CASE_ID_RE.match(case_id):
            raise UsageError(f"{label} has an unusable id {case_id!r}")
        if case_id in seen_ids:
            raise UsageError(f"duplicate holdout id {case_id!r}")
        if not isinstance(phrase, str) or not normalize_phrase(phrase):
            raise UsageError(f"{label} ({case_id}) has an empty phrase")
        if not isinstance(record["expectedMeaning"], str) or not record["expectedMeaning"].strip():
            raise UsageError(f"{label} ({case_id}) has no expected meaning")
        for field in ("alternatives", "literalTraps"):
            values = record[field]
            if (
                not isinstance(values, list)
                or not values
                or not all(isinstance(value, str) and value.strip() for value in values)
            ):
                raise UsageError(f"{label} ({case_id}) has no {field}")
        normalized = normalize_phrase(phrase)
        if normalized in seen_phrases:
            raise UsageError(
                f"holdout phrases are not distinct: {seen_phrases[normalized]!r} and "
                f"{case_id!r} normalize to {normalized!r}"
            )
        if normalized in seed_phrases:
            raise UsageError(f"holdout {case_id!r} is already a seed phrase: {phrase!r}")
        if len(encode_child_input(phrase)) > CHILD_STDIN_CAP_BYTES:
            raise UsageError(f"holdout {case_id!r} exceeds the {CHILD_STDIN_CAP_BYTES}-byte child input cap")
        seen_ids.add(case_id)
        seen_phrases[normalized] = case_id
        holdouts.append(record)
    return holdouts


def encode_child_input(phrase: str) -> bytes:
    """The child's stdin: exactly the submitted `LookupRequest` fields and
    nothing else (the ticket passes only the LookupRequest fields to the child,
    and the expected answers stay out — AC3)."""
    request = {
        "phrase": phrase,
        "sourceLanguage": "ru",
        "targetLanguages": ["de", "en"],
    }
    return json.dumps(request, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="evaluate.py",
        description="Run the blind holdout corpus through one explicit owner draft attempt per case.",
        allow_abbrev=False,
    )
    parser.add_argument(
        "--allow-live",
        action="store_true",
        help="opt in to live child attempts; without it nothing is spawned",
    )
    parser.add_argument("--jar", help="path to the Boot JAR that owns the draft command (#90)")
    parser.add_argument("--queue-dir", help="absolute path of the evaluation queue, outside the checkout")
    parser.add_argument("--max-calls", type=int, help="the explicit per-run child attempt ceiling, positive")
    return parser.parse_args(argv)


def _identity_chain(path: Path) -> list[tuple[int, int]]:
    """The `(device, inode)` identity of `path` and of every ancestor of it
    that exists, outermost first.

    Path *spelling* cannot answer a containment question here. On a
    case-insensitive filesystem `resolve()` keeps the capitalization the caller
    used, so `/Users/MAX/REPO` resolves to itself while naming the same
    directory as `/Users/max/repo`; and a path below a directory that does not
    exist yet keeps its unverified spelling all the way down, so two differently
    spelled paths can name the same future directory. Stat-ing every prefix
    answers both: an existing component has one identity whatever it is spelled
    like (and a symlinked ancestor is followed), and a chain that stops early
    marks exactly where the two paths stop being comparable on disk."""
    chain: list[tuple[int, int]] = []
    for index in range(len(path.parts)):
        try:
            stat_result = Path(*path.parts[: index + 1]).stat()
        except OSError:
            break
        chain.append((stat_result.st_dev, stat_result.st_ino))
    return chain


def _contains(outer: Path, inner: Path) -> bool:
    """Whether `outer` names `inner`'s directory or contains it, decided by
    filesystem identity rather than by path spelling.

    The two paths are compared for as long as the filesystem can verify them.
    Whatever lies below that point is not on disk yet, so it can only be
    compared by name, and that comparison is case-folded: the fold can only
    ever reject one more overlap than exists, never admit one. A missing path
    is not a reason to skip the check — the runner creates the evaluation queue
    itself, and the owner's production queue may belong to a run that has not
    happened yet."""
    outer_chain = _identity_chain(outer)
    inner_chain = _identity_chain(inner)
    verified = len(outer_chain)
    if len(inner_chain) < verified or inner_chain[:verified] != outer_chain:
        return False
    outer_tail = tuple(part.casefold() for part in outer.parts[verified:])
    inner_tail = tuple(part.casefold() for part in inner.parts[verified:])
    return inner_tail[: len(outer_tail)] == outer_tail


def _overlaps(left: Path, right: Path) -> bool:
    """Whether two directories overlap in either containment direction."""
    return _contains(left, right) or _contains(right, left)


def load_config(argv: list[str], environ: dict[str, str]) -> EvaluationConfig:
    """Enforce the whole CLI contract before anything is spawned: the opt-in,
    an existing Boot JAR, a positive ceiling, and an absolute evaluation queue
    that is outside the checkout and separate from the owner's production
    queue."""
    args = parse_args(argv)
    if not args.allow_live:
        raise UsageError("--allow-live is required: the evaluator spawns live children only when it is set")
    if not args.jar:
        raise UsageError("--jar is required: name the Boot JAR that owns the draft command")
    jar = os.path.realpath(os.path.expanduser(args.jar))
    if not os.path.isfile(jar):
        raise UsageError(f"--jar must be an existing file, got {args.jar!r}")
    if args.max_calls is None or args.max_calls <= 0:
        raise UsageError(f"--max-calls must be a positive integer, got {args.max_calls!r}")
    if not args.queue_dir:
        raise UsageError("--queue-dir is required: name the evaluation queue")
    queue_dir = Path(args.queue_dir)
    if not queue_dir.is_absolute():
        raise UsageError(f"--queue-dir must be an absolute path, got {args.queue_dir!r}")
    queue_root = REPO_ROOT.resolve()
    resolved_queue = queue_dir.resolve()
    # Both containment checks compare filesystem identity, not spelling: a
    # differently capitalized spelling of the checkout, or of a queue below it,
    # names the same directories on a case-insensitive filesystem.
    if _contains(queue_root, resolved_queue):
        raise UsageError(f"--queue-dir must be outside the checkout {queue_root}, got {queue_dir}")
    production_queue = environ.get(QUEUE_DIR_ENV)
    if production_queue:
        production_root = Path(production_queue).resolve()
        # Separate means no overlap in either direction: an evaluation queue
        # nested under the production queue, or a production queue nested under
        # the evaluation root, are not separate either.
        if _overlaps(resolved_queue, production_root):
            raise UsageError(
                f"--queue-dir must be separate from the owner's production queue "
                f"({QUEUE_DIR_ENV}={production_queue}), got {queue_dir}"
            )
    return EvaluationConfig(
        jar=jar, queue_dir=queue_dir, resolved_queue_dir=resolved_queue, max_calls=args.max_calls
    )


def managed_directories(config: EvaluationConfig) -> list[Path]:
    """The directories the evaluator owns inside the evaluation queue."""
    queue_root = config.queue_dir
    return [queue_root, queue_root / "pending", queue_root / "approved", queue_root / "evaluations"]


def _reject_privilege_leak(directory: Path) -> None:
    """Refuse an existing managed directory another account controls or that
    the run would leave readable to someone else.

    A directory is managed only when this evaluator writes private draft text
    into it, so it must be owned by the invoking account and carry no group or
    other access at all: a foreign directory can be replaced or read by its
    owner, and a mode as permissive as `0755` lets any other local account
    read the captured draft text (AC5). Rejecting here — before the layout is
    completed and before any child is spawned — also keeps the run from
    spending a model call on a queue it cannot keep private."""
    stat_result = directory.stat()
    if hasattr(os, "getuid") and stat_result.st_uid != os.getuid():
        raise UsageError(
            f"queue directory {directory} belongs to uid {stat_result.st_uid}, "
            f"not to the invoking uid {os.getuid()}"
        )
    if stat_result.st_mode & 0o077:
        raise UsageError(
            f"queue directory {directory} grants group or other access: "
            f"mode {stat_result.st_mode & 0o7777:04o}"
        )


def _create_private_directory(directory: Path) -> None:
    """Create `directory` with mode `0700`, creating any missing ancestor with
    the same mode. `os.mkdir` applies the process umask to the mode it is
    given, so the mode is fixed explicitly afterwards; a directory that is
    already there — and already judged private enough by `ensure_queue_layout` —
    is left alone, as is a pre-existing ancestor above the created chain, which
    belongs to whoever made it and never receives a report file."""
    missing: list[Path] = []
    probe = directory
    while not probe.exists():
        missing.append(probe)
        parent = probe.parent
        if parent == probe:
            break
        probe = parent
    for created in reversed(missing):
        created.mkdir()
        os.chmod(created, PRIVATE_DIR_MODE)


def ensure_queue_layout(config: EvaluationConfig) -> None:
    """Create the queue and its `pending`/`approved`/`evaluations` directories
    (#118's layout) before the first child, because the child validates the
    queue it was pointed at. An existing path that is not a usable directory
    is a usage failure, and so is a managed path that is a symlink, belongs to
    another account or grants group or other access: the raw case data must
    stay readable to the evaluator alone and must not be redirected through a
    link to somewhere outside the evaluation queue (AC5)."""
    directories = managed_directories(config)
    # Every managed path is judged before any of them is created, so a queue
    # this run cannot keep private is refused without leaving a half-built
    # layout — and a half-spent run — behind.
    for directory in directories:
        if directory.is_symlink():
            raise UsageError(f"queue path {directory} must not be a symlink")
        if not directory.exists():
            continue
        if not directory.is_dir():
            raise UsageError(f"queue path {directory} exists but is not a directory")
        _reject_privilege_leak(directory)
    for directory in directories:
        _create_private_directory(directory)


def _write_private_text(path: Path, text: str) -> None:
    """Write one report file with mode `0600`: `Path.write_text` creates the
    file under the process umask, which with the usual `022` would leave the
    raw child output and raw draft text world-readable. `O_EXCL` also keeps a
    pre-existing path — a leftover from an earlier crash in this same run
    directory — from being silently overwritten."""
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, PRIVATE_FILE_MODE)
    with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
        handle.write(text)
    os.chmod(path, PRIVATE_FILE_MODE)


def default_spawn(argv: list[str], stdin_bytes: bytes, env: dict[str, str]) -> ChildResult:
    """The real subprocess seam: one `subprocess.run`, no retries."""
    completed = subprocess.run(
        argv,
        input=stdin_bytes,
        capture_output=True,
        env=env,
        check=False,
    )
    return ChildResult(
        exit_code=completed.returncode,
        stdout=completed.stdout.decode("utf-8", errors="replace"),
        stderr=completed.stderr.decode("utf-8", errors="replace"),
    )


def parse_success_line(result: ChildResult) -> tuple[str, str]:
    """Parse the one JSON line an exit-0 child prints (#90): exactly
    `{draftId, status}` with `status` `pending`. Anything else — trailing
    tokens, a second line, a wrong type, an unexpected status — is malformed
    and raises `ValueError`."""
    text = result.stdout
    if not text.endswith("\n"):
        text = text + "\n"
    lines = [line for line in text.split("\n") if line.strip()]
    if len(lines) != 1:
        raise ValueError(f"expected exactly one stdout line, got {len(lines)}")
    document = json.loads(lines[0])
    if not isinstance(document, dict) or set(document) != {"draftId", "status"}:
        raise ValueError("stdout line is not exactly {draftId, status}")
    draft_id = document["draftId"]
    status = document["status"]
    if not isinstance(draft_id, str) or not UUID_RE.match(draft_id):
        raise ValueError(f"draftId is not a canonical lowercase UUID: {draft_id!r}")
    if status != "pending":
        raise ValueError(f"generate must report status 'pending', got {status!r}")
    return draft_id, status


def parse_pending_artifact(text: str, expected_draft_id: str) -> dict:
    """Check the pending artifact against #118's version 1 envelope: it carries
    `schemaVersion` 1 and the keys `draftId`, `createdAt`, `request`, `card`
    and `provenance`; its `draftId` is the very id the child's success line
    named; its `createdAt` is canonical UTC; and `request`, `card` and
    `provenance` are objects. Parseable JSON at the reported path is not a
    completed draft — an empty object, a foreign schema version or another
    draft's artifact is the draft path producing the wrong thing — so this
    raises `ValueError` and the caller classifies it `invalid-output`."""
    document = json.loads(text)
    if not isinstance(document, dict):
        raise ValueError("pending artifact is not a JSON object")
    missing = sorted(ARTIFACT_KEYS - set(document))
    if missing:
        raise ValueError(f"pending artifact lacks {missing}")
    # `!= 1` alone would accept `true` and `1.0` because True == 1 and
    # 1.0 == 1 in Python; the envelope requires the integer 1.
    if type(document["schemaVersion"]) is not int or document["schemaVersion"] != 1:
        raise ValueError(f"pending artifact schemaVersion must be the integer 1, got {document['schemaVersion']!r}")
    draft_id = document["draftId"]
    if not isinstance(draft_id, str) or not UUID_RE.match(draft_id):
        raise ValueError(f"pending artifact draftId is not a canonical lowercase UUID: {draft_id!r}")
    if draft_id != expected_draft_id:
        raise ValueError(
            f"pending artifact draftId {draft_id!r} differs from the success line "
            f"{expected_draft_id!r}"
        )
    created_at = document["createdAt"]
    if not isinstance(created_at, str) or not CANONICAL_UTC_RE.match(created_at):
        raise ValueError(f"pending artifact createdAt is not canonical UTC: {created_at!r}")
    request = document["request"]
    if not isinstance(request, dict) or not ARTIFACT_REQUEST_KEYS <= set(request):
        raise ValueError("pending artifact request is not a LookupRequest object")
    for field in ("card", "provenance"):
        if not isinstance(document[field], dict):
            raise ValueError(f"pending artifact {field} is not an object")
    return document


@dataclass(frozen=True)
class CaseClassification:
    outcome: str
    child_stderr_code: str | None
    raw_response: str | None
    raw_draft_text: str | None
    reason: str


def classify_child_result(result: ChildResult, queue_dir: Path) -> CaseClassification:
    """Map one child's exit code and fixed stderr code onto the report's
    outcome labels. A completed case reads *only* the pending artifact the
    child identified — never a scan of `pending/` — and that artifact must
    satisfy #118's envelope for the id the success line named; the raw text of
    whatever file is there is kept in the private case record either way."""
    stderr_code = result.stderr.strip() or None
    if result.exit_code == 4 and stderr_code in ADAPTER_CODE_OUTCOMES:
        return CaseClassification(
            outcome=ADAPTER_CODE_OUTCOMES[stderr_code],
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"child exit 4 with adapter code {stderr_code}",
        )
    if result.exit_code != 0:
        return CaseClassification(
            outcome=OTHER,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"child exit {result.exit_code}"
            + (f" with code {stderr_code}" if stderr_code else " and no stderr code"),
        )

    # Exit 0: the success signal itself must be well formed, and the pending
    # artifact it names must exist and be that draft. Both failures are output
    # failures of the owner draft path, not transport failures.
    try:
        draft_id, _ = parse_success_line(result)
    except (ValueError, KeyError) as error:
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"malformed success output: {error}",
        )
    artifact_path = queue_dir / "pending" / f"{draft_id}.json"
    raw_draft_text: str | None = None
    # A leftover symlink must not be read through: the named path has to be a
    # regular file inside pending/, like the queue directories themselves.
    if artifact_path.is_symlink():
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"pending artifact {artifact_path.name} is a symlink and was not followed",
        )
    try:
        raw_bytes = artifact_path.read_bytes()
    except FileNotFoundError:
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"pending artifact {artifact_path.name} is missing",
        )
    except OSError as error:
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=None,
            reason=f"pending artifact is unreadable: {error}",
        )
    try:
        raw_draft_text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as error:
        # UnicodeDecodeError is a ValueError, not an OSError: a non-UTF-8
        # pending file must classify this case invalid-output — keeping the
        # raw bytes as latin-1 text — instead of aborting the whole run.
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=raw_bytes.decode("latin-1"),
            reason=f"pending artifact is not valid UTF-8: {error}",
        )
    try:
        parse_pending_artifact(raw_draft_text, draft_id)
    except ValueError as error:
        # Unreadable and wrong both keep the raw text: the private case record
        # is where a wrong artifact's bytes stay for the report.
        return CaseClassification(
            outcome=INVALID_OUTPUT,
            child_stderr_code=stderr_code,
            raw_response=result.stdout,
            raw_draft_text=raw_draft_text,
            reason=f"pending artifact fails the artifact contract: {error}",
        )
    return CaseClassification(
        outcome=COMPLETED,
        child_stderr_code=stderr_code,
        raw_response=result.stdout,
        raw_draft_text=raw_draft_text,
        reason="child completed and the pending artifact was read",
    )


def _run_id(queue_dir: Path) -> str:
    """A second-resolution UTC run id, suffixed while a same-second rerun
    would collide with an earlier run directory."""
    base = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    candidate = base
    counter = 2
    while (queue_dir / "evaluations" / candidate).exists():
        candidate = f"{base}-{counter}"
        counter += 1
    return candidate


def _canonical_utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run_evaluation(
    config: EvaluationConfig,
    holdouts: list[dict],
    spawn,
    clock,
    environ: dict[str, str],
) -> dict:
    """Attempt up to `max_calls` cases in corpus order, one child each, no
    retries, and write the run's artifacts under the evaluation queue. The
    returned summary is also what lands in `<run-id>/summary.json`; the raw
    draft texts stay in the case artifacts, never in the summary (AC5), and the
    run directory and its report files are written for the evaluator's eyes
    only."""
    ensure_queue_layout(config)
    run_directory = config.queue_dir / "evaluations" / _run_id(config.queue_dir)
    run_directory.mkdir(parents=False, exist_ok=False)
    os.chmod(run_directory, PRIVATE_DIR_MODE)

    child_env = dict(environ)
    child_env[QUEUE_DIR_ENV] = str(config.queue_dir)

    attempts = 0
    case_records: list[dict] = []
    outcome_counts: dict[str, int] = {}
    total_elapsed = 0.0

    for case in holdouts:
        case_id = case["id"]
        if attempts >= config.max_calls:
            case_records.append(
                {
                    "schemaVersion": 1,
                    "caseId": case_id,
                    "phrase": case["phrase"],
                    "attempted": False,
                    "outcome": UNATTEMPTED,
                    "elapsedSeconds": None,
                    "reason": "the --max-calls ceiling was reached before this case",
                }
            )
            outcome_counts[UNATTEMPTED] = outcome_counts.get(UNATTEMPTED, 0) + 1
            continue

        # One admitted case: one spawn, counted whether it succeeds or fails.
        attempts += 1
        started = clock()
        result = spawn(
            ["java", "-jar", config.jar, *CHILD_ARGV_TAIL],
            encode_child_input(case["phrase"]),
            dict(child_env),
        )
        classification = classify_child_result(result, config.queue_dir)
        elapsed = clock() - started
        total_elapsed += elapsed
        outcome_counts[classification.outcome] = outcome_counts.get(classification.outcome, 0) + 1

        case_record = {
            "schemaVersion": 1,
            "caseId": case_id,
            "phrase": case["phrase"],
            "attempted": True,
            "outcome": classification.outcome,
            "childExitCode": result.exit_code,
            "childStderrCode": classification.child_stderr_code,
            "elapsedSeconds": elapsed,
            "childStdin": json.loads(encode_child_input(case["phrase"]).decode("utf-8")),
            "rawResponse": classification.raw_response,
            "rawStderr": result.stderr,
            "rawDraftText": classification.raw_draft_text,
            "reason": classification.reason,
        }
        case_records.append(case_record)
        _write_private_text(
            run_directory / f"{case_id}.json",
            json.dumps(case_record, ensure_ascii=False, indent=2) + "\n",
        )

    summary = {
        "schemaVersion": 1,
        "generatedAt": _canonical_utc_now(),
        "jar": config.jar,
        "maxCalls": config.max_calls,
        "holdoutCount": len(holdouts),
        "attempts": attempts,
        "unattemptedCaseIds": [record["caseId"] for record in case_records if not record["attempted"]],
        "outcomes": outcome_counts,
        "elapsedSeconds": {
            "total": total_elapsed,
            "cases": [
                {
                    "caseId": record["caseId"],
                    "outcome": record["outcome"],
                    "elapsedSeconds": record["elapsedSeconds"],
                }
                for record in case_records
            ],
        },
    }
    _write_private_text(
        run_directory / "summary.json",
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n",
    )
    summary["runDirectory"] = str(run_directory)
    return summary


def main(
    argv: list[str] | None = None,
    *,
    runner=None,
    holdouts_path: Path | None = None,
    environ: dict[str, str] | None = None,
    clock=None,
) -> int:
    """The command's entry point. `runner`, `holdouts_path`, `environ` and
    `clock` are the seams the test suite replaces; production passes none."""
    environment = os.environ if environ is None else environ
    try:
        config = load_config(list(sys.argv[1:] if argv is None else argv), environment)
        holdouts = load_holdouts(
            DEFAULT_HOLDOUTS_PATH if holdouts_path is None else holdouts_path,
            load_seed_phrases(),
            # The shipped corpus is pinned at HOLDOUT_COUNT (AC1); an explicitly
            # named corpus may be smaller, which is what the cap examples run.
            required_count=None if holdouts_path is not None else HOLDOUT_COUNT,
        )
        try:
            summary = run_evaluation(
                config,
                holdouts,
                runner if runner is not None else default_spawn,
                clock if clock is not None else time.monotonic,
                environment,
            )
        except OSError as error:
            print(f"evaluate: runtime failure: {error}", file=sys.stderr)
            return RUNTIME_EXIT
    except SystemExit as exit_request:  # argparse's own usage errors exit 2.
        code = exit_request.code
        return code if isinstance(code, int) else USAGE_EXIT
    except UsageError as error:
        print(f"evaluate: {error}", file=sys.stderr)
        return USAGE_EXIT

    for record in summary["elapsedSeconds"]["cases"]:
        if record["outcome"] == UNATTEMPTED:
            print(f"evaluate: {record['caseId']} unattempted")
        else:
            print(
                f"evaluate: {record['caseId']} {record['outcome']} "
                f"elapsed={record['elapsedSeconds']:.3f}s"
            )
    outcomes = ",".join(f"{name}={count}" for name, count in sorted(summary["outcomes"].items()))
    print(
        f"evaluate: attempts={summary['attempts']} outcomes={outcomes} "
        f"total-elapsed={summary['elapsedSeconds']['total']:.3f}s "
        f"report={summary['runDirectory']}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
