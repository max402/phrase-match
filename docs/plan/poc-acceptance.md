# PoC acceptance record

poc-plan §8 requires GUI and automated acceptance to be recorded separately. This page holds the automated record; the manual/browser record follows once its ticket runs.

## Automated acceptance (GH-38)

Run on Maxim's Mac on 2026-12-14: Temurin JDK 21.0.11, Docker Compose v5.7.0 (Rancher Desktop), Python 3 (Homebrew).

### What the automated smoke covers

`./scripts/poc-smoke.sh` builds the Boot JAR, starts a uniquely named disposable Compose project with a fresh PostgreSQL volume (host port 55433), launches the backend on 127.0.0.1:18081 against that database with the fake provider, and polls `/health` before checking anything. One invocation, one fresh database, verifies:

- both seed hits, byte-for-byte against the curated fixtures, plus the normalized (lowercased, NBSP-padded) submission of the first seed serving the same card while history keeps the spelling as typed;
- unsupported input ending `accepted → lookup_error` with non-retryable `unsupported_phrase` and no history entry;
- an interrupted stream (client hangs up right after `preview`, no terminal frame seen) leaving no partial card, and the same cold lookup recovering to a complete card matching the curated fake-provider fixture;
- the repeat lookup serving that card from storage with the same UUID;
- history paging and the exclusive `before` cursor covering every row exactly once;
- a successful edit raising revision 1 → 2 with the new ETag, and a stale `If-Match: "1"` answering 412 `stale_revision` without disturbing the stored correction;
- after the harness restarts the backend process against the same volume, the corrected snapshot again by UUID and revision 2, a new lookup serving it from storage, the seeds still served, and the pre-restart history readable.

The harness captures each phase's output, prints one evidence line per run, and audits every captured log against the exit status that produced it, so a run cannot claim a pass its log does not record. Teardown stops only the backend process and removes only the Compose project this invocation started, with its volume. GUI and browser acceptance, the §6 latency gate, real inference and production databases are out of this scope.

### Commands

```console
$ python3 scripts/tests/test_poc_smoke.py
$ (cd backend && ./gradlew test bootJar)
$ ./scripts/poc-smoke.sh
$ ./scripts/poc-smoke.sh scripts/poc-smoke.py
```

Ports default to HTTP 18081 and DB 55433; `PHRASEMATCH_PORT`, `PHRASEMATCH_DB_PORT` and `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` override them. A repository-relative scenario argument runs that script once, with `http://127.0.0.1:18081` as its argv[1], in place of both default phases — above, the smoke's own check set is the scenario.

### Observed outcomes

- `scripts/tests/test_poc_smoke.py`: 34 tests, `OK` — incremental SSE parsing (every chunk size including one byte at a time, LF/CRLF/bare-CRLF, comments and unknown fields), incomplete-frame reporting (undispatched frame, partial line, truncated UTF-8), and evidence/status mismatch cases.
- `./gradlew test bootJar`: `BUILD SUCCESSFUL` — the backend suite, integration tests against PostgreSQL included.
- Default harness (`./scripts/poc-smoke.sh`): exit 0. Phase one recorded 14 checks `pass` (13 scenarios plus the state file), restarted the backend process (`backend launch 2` against the same JDBC URL and volume), phase two recorded 7 checks `pass`, reading `state.json` (`cardId=3647dacf-badd-4759-aed1-cff21ec47240 revision=2`). Both phases' evidence lines audited `consistent with the scenario's exit status 0`.
- Custom scenario (`./scripts/poc-smoke.sh scripts/poc-smoke.py`): exit 0. The scenario ran once against the backend URL and recorded 13 checks `pass`; its evidence audited consistent with exit status 0.
- Port conflict: with an unrelated listener on 18081, the harness exited 1 with `port 18081 is already served by Python (pid 53571); this run wants it free and leaves that listener alone`, created nothing, and the original listener answered HTTP 200 after the run.
- Failing run cleanup: the first full run failed its history check (see the note below) and exited 1; its log ends with the backend stopped and the project volume removed — a failing scenario leaves no process or volume from the invocation.

### Cleanup evidence

From the passing default run:

```console
poc-smoke: cleanup: backend pid 53042 started by this invocation is stopped
poc-smoke: cleanup: removing Compose project phrasematch-smoke-1797252818-52923 and its volumes
poc-smoke: cleanup:  Volume phrasematch-smoke-1797252818-52923_phrasematch-db Removed
poc-smoke: cleanup:  Network phrasematch-smoke-1797252818-52923_default Removed
poc-smoke: cleanup: no volume remains for project phrasematch-smoke-1797252818-52923
```

The failing history-page run cleaned up the same way (`Volume ... Removed`, `no volume remains for project ...`, backend stopped) and left nothing behind despite exiting 1.

> Note (2026-12-14, from the first harness run): the history check initially required stored phrases to be trim-stable, but §3 and §4 keep history query text exactly as submitted — padding included. The first run therefore failed on a harness expectation, not on the backend; the check now asserts only that the as-submitted phrase is not blank, and the reruns passed.

## Manual acceptance — pending

The browser companion check against the real backend and the macOS GUI flows need the browser acceptance work tracked in GH-37; that record is **pending** until the separate manual acceptance PR files it. Latency cohorts (poc-plan §6) are likewise not part of the automated record above.
