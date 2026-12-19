# PoC acceptance record

poc-plan §8 requires GUI and automated acceptance to be recorded separately. This page holds the automated record; the manual/browser record follows once its ticket runs.

## Automated acceptance (GH-38)

Run on Maxim's Mac on 2026-12-14: Temurin JDK 21.0.11, Docker Compose v5.7.0 (Rancher Desktop), Python 3.15.2 (Homebrew). `java` on the PATH here is JDK 26, which Gradle 8.14.9 cannot compile its Kotlin DSL with, so the backend build and the backend launch both ran with `JAVA_HOME` and `PATH` pointed at Temurin 21.0.11.

### What the automated smoke covers

`./scripts/poc-smoke.sh` builds the Boot JAR, claims a disposable Compose project name — refusing one that already owns containers, networks or volumes — and starts the project under it, so the PostgreSQL volume is one this run created (host port 55433); it launches the backend on 127.0.0.1:18081 against that database with the fake provider and polls `/health` against a wall-clock deadline — counting an answer only when the backend process it launched owns the listener on that port — before checking anything. One invocation, one fresh database, verifies:

- both seed hits, byte-for-byte against the curated fixtures, plus the normalized (lowercased, NBSP-padded) submission of the first seed serving the same card while history keeps the spelling as typed;
- unsupported input ending `accepted → lookup_error` with non-retryable `unsupported_phrase` and no history entry;
- an interrupted stream (client hangs up right after `preview`, no terminal frame seen) leaving no partial card, and the same lookup recovering to a complete card matching the curated fake-provider fixture — accepting whichever order §4 pairs with `servedFrom`: the stored hit `accepted → complete` when the interrupted attempt committed, or the cold retry `accepted → preview → complete` when it aborted before persisting;
- the repeat lookup serving that card from storage with the same UUID;
- history paging and the exclusive `before` cursor covering every row exactly once;
- a successful edit raising revision 1 → 2 with the new ETag, and a stale `If-Match: "1"` answering 412 `stale_revision` without disturbing the stored correction;
- after the harness restarts the backend process against the same volume, the corrected snapshot again by UUID and revision 2, a new lookup serving it from storage, the seeds still served, and the pre-restart history readable. Phase two submits the first seed only in its canonical spelling, so the exact padded, lowercased history entry proves that the phase-one submission persisted.

The harness captures each phase's output, prints one evidence line per run, and audits every captured log against the exit status that produced it, so a run cannot claim a pass its log does not record. Teardown stops only the backend process and removes only the Compose project this invocation started, with its volume; `down -v` and the queries that confirm it are retried, Docker's exit status is reported separately from its output, and a cleanup the run could not verify fails the run even when every scenario passed. GUI and browser acceptance, the §6 latency gate, real inference and production databases are out of this scope.

### Commands

```console
$ python3 scripts/tests/test_poc_smoke.py
$ (cd backend && ./gradlew test bootJar)
$ ./scripts/poc-smoke.sh
$ ./scripts/poc-smoke.sh scripts/poc-smoke.py
```

Ports default to HTTP 18081 and DB 55433; `PHRASEMATCH_PORT`, `PHRASEMATCH_DB_PORT` and `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` override them. A repository-relative scenario argument runs that script once, with `http://127.0.0.1:18081` as its argv[1], in place of both default phases — above, the smoke's own check set is the scenario.

`PHRASEMATCH_SMOKE_COMPOSE_PROJECT` is normally left unset, which gives each invocation its own name and therefore its own fresh volume. An override is refused, before anything is built or started, if the name already owns containers, networks or volumes — including `<name>_phrasematch-db`, the volume compose created for it — because free smoke ports say nothing about the database a stopped stack kept: pick another name or unset the variable rather than having someone else's data removed. The name is locked for the whole run, including its teardown, so a second invocation with the same name fails that lock instead of sharing the volume and racing the first run's cleanup. That lock lives at `/tmp/poc-smoke-project-<name>.lock` whichever `TMPDIR` each invocation runs under — only the run directory follows `TMPDIR` — so two invocations naming the same project contend for one lock, and the loser stops before the Docker preflight, the port checks and the build. A run killed hard can leave the lock directory (`/tmp/poc-smoke-project-<name>.lock`) behind; removing it is safe once no run with that name is going.

### What a custom scenario must print

The harness captures a scenario's whole output and audits it against the status it exited with, so a scenario has to end with exactly one **evidence line**: the marker `poc-smoke-evidence:`, a space, and one JSON object whose only key is `checks`. A passing scenario's last three lines look like this:

```console
scenario: check health outcome=pass
scenario: check seed-hit outcome=pass
poc-smoke-evidence: {"checks":[{"name":"health","outcome":"pass"},{"name":"seed-hit","outcome":"pass"}]}
```

- That line is the **last** line of output. A traceback or any other text after it makes the harness reject the run, and printing the line twice is a mismatch too.
- The recorded outcomes and the exit status must agree: exit 0 only when every outcome is `pass`, and nonzero when any outcome is `fail`. An evidence line naming a `fail` check under exit 0 — or exit 1 with every check `pass` — is refused.
- At least one check must be named, each name once, with `outcome` exactly `pass` or `fail`. A scenario that recorded no checks proves nothing and fails the audit whatever its status.

`scripts/poc-smoke.py` prints that line itself in scenario mode, which is why it works as the example above. `python3 scripts/poc-smoke.py --check-evidence <captured-log> --scenario-status <n>` runs the same audit against any captured log, which is what the harness calls between scenarios.

### Observed outcomes

- `scripts/tests/test_poc_smoke.py`: 45 tests, `OK` — incremental SSE parsing (every chunk size including one byte at a time, LF/CRLF/bare-CRLF, comments and unknown fields), incomplete-frame reporting (undispatched frame, partial line, truncated UTF-8), evidence/status mismatch cases, the frame orders that count as recovering from a hung-up lookup (`accepted → complete` under `servedFrom:"stored"` and `accepted → preview → complete` under `servedFrom:"generated"`, and each order refused under the other value, with a retryable `storage_failure` that arrives after `preview` and is retried to a generated completion), and a post-restart history page that holds only phase two's own lookups failing where the page holding phase one's submitted spelling passes.
- `(cd backend && ./gradlew test bootJar)`: `BUILD SUCCESSFUL in 36s` — the backend suite, integration tests against PostgreSQL included.
- Default harness (`./scripts/poc-smoke.sh`): exit 0. The project name was claimed (`claimed compose project phrasematch-smoke-1797270427-43471 (lock …/poc-smoke-project-phrasematch-smoke-1797270427-43471.lock)`) and preflighted (`compose project phrasematch-smoke-1797270427-43471 owns no container, network or volume; its volume will be created fresh`), `GET /health answered 200 after 2s over 5 probes`, phase one recorded 14 checks `pass` (13 scenarios plus the state file, `cardId=d70b8fb1-3026-443e-9367-d92449d873bc revision=2`), the backend process was restarted against the same volume (`backend launch 2` against the same JDBC URL, and the same `200 after 2s over 5 probes`), and phase two recorded 7 checks `pass`. Both phases' evidence lines audited `consistent with the scenario's exit status 0`.
- Custom scenario (`./scripts/poc-smoke.sh scripts/poc-smoke.py`): exit 0 under its own project name `phrasematch-smoke-1797270441-44034`, claimed and preflighted the same way. The scenario ran once against the backend URL and recorded 13 checks `pass`; its evidence audited consistent with exit status 0.
- Port conflict: with an unrelated listener on 18081, the harness exited 1 with `port 18081 is already served by Python (pid 44215); this run wants it free and leaves that listener alone`, created no project after preflighting its name, and that listener still answered HTTP 200 after the run.
- A run whose log carries no evidence line: `./scripts/poc-smoke.sh scripts/tests/test_poc_smoke.py`. The unittest runner takes the backend URL the harness passes as argv[1] as a test name, so it stopped with `FAILED (errors=1)` (`AttributeError: module '__main__' has no attribute 'http://127'`) and printed no evidence line, and the harness exited 1 with `the run exited 1 but its captured evidence does not agree with that claim (log: …/poc-smoke.KqhHR5/scenario.log)` — after a verified cleanup. A harness probe with a stubbed scenario, not an observed outage: a scenario exiting 1 while its own evidence line names only `pass` checks is rejected with the same message, and the stack that run started was still stopped, removed and verified.
- Reused project name: `PHRASEMATCH_SMOKE_COMPOSE_PROJECT=gh38reuseprobe` with a run killed by SIGKILL after `/health` answered, so its stack stayed up and nothing was torn down. The next run with that name exited 1 (`compose project gh38reuseprobe is already claimed by another smoke run (lock …/poc-smoke-project-gh38reuseprobe.lock held by pid 43259); remove that directory only when no run with this name is still going`) — the killed run's own pid, and the run refused before it built, started or removed anything of its own. With that stale lock directory removed, as its message says, a third run exited 1 again, this time from the preflight, naming everything the stopped stack still owned by name: `compose project gh38reuseprobe already owns volume gh38reuseprobe_phrasematch-db; network gh38reuseprobe_default; container gh38reuseprobe-db-1; this run removes only what it created — unset PHRASEMATCH_SMOKE_COMPOSE_PROJECT or pick a name nothing owns (compose would name this project's volume gh38reuseprobe_phrasematch-db)`. `docker volume ls` reported the same volume before and after both refusals: neither run removed a database it did not create, and neither started a stack of its own.
- Lock contention does not depend on `TMPDIR` (2026-12-18): one invocation under `TMPDIR=/tmp` claimed `gh38lockprobe`, and while it still held it a second invocation naming the same project with `TMPDIR` pointed at another directory exited 1 — `compose project gh38lockprobe is already claimed by another smoke run (lock /tmp/poc-smoke-project-gh38lockprobe.lock held by pid 69439)` — before the Docker preflight, before the port checks and before the build, with its own temporary directory still empty. `docker volume ls`, `docker network ls` and `docker ps -a` named no resource under `gh38lockprobe` before either run and after both.
- Teardown and health waits under stubbed Docker and curl (harness probes, not observed outages): with `compose down -v` exiting 1 and the volume/network/container listings failing, the harness logged all three attempts, `docker did not answer while checking project ..., so its contents are unverified` and `project ... is not verified clean after 3 attempts`, kept the scenario's own status 7, and — in the variant whose scenario passed — exited 1 for the cleanup it could not verify. A variant where `down -v` succeeds but the volume survives printed `project ... still holds volume ..._phrasematch-db` the same three times, never `no container, network or volume remains`. With `/health` accepting the connection and then stalling until each probe's own budget, a 6s bound stopped the run after 7s having made 3 probes. The same wait with stubbed `curl` and `lsof` (2026-12-18) accepted the answer when the launched pid owned the listener, refused it with `GET http://127.0.0.1:18091/health answered but backend pid <pid> is not listening on port 18091` when `lsof` said otherwise, and refused it on the deadline when nothing answered; the refusal happens inside the readiness wait, so no scenario runs.

### Cleanup evidence

From the passing default run:

```console
poc-smoke: cleanup: backend pid 43978 started by this invocation is stopped
poc-smoke: cleanup: removing Compose project phrasematch-smoke-1797270427-43471 and its volumes
poc-smoke: cleanup: attempt 1 of 3: compose -p phrasematch-smoke-1797270427-43471 down -v --remove-orphans
poc-smoke: cleanup:  Container phrasematch-smoke-1797270427-43471-db-1 Stopping
poc-smoke: cleanup:  Container phrasematch-smoke-1797270427-43471-db-1 Stopped
poc-smoke: cleanup:  Container phrasematch-smoke-1797270427-43471-db-1 Removing
poc-smoke: cleanup:  Container phrasematch-smoke-1797270427-43471-db-1 Removed
poc-smoke: cleanup:  Volume phrasematch-smoke-1797270427-43471_phrasematch-db Removing
poc-smoke: cleanup:  Network phrasematch-smoke-1797270427-43471_default Removing
poc-smoke: cleanup:  Volume phrasematch-smoke-1797270427-43471_phrasematch-db Removed
poc-smoke: cleanup:  Network phrasematch-smoke-1797270427-43471_default Removed
poc-smoke: cleanup: no container, network or volume remains for project phrasematch-smoke-1797270427-43471
```

The last line comes from a query that answered, not from a missing one: the harness only prints it after volume, network and container listings came back empty, and it never prints `no container, network or volume remains` when a listing named anything. The run whose evidence claim was rejected exited 1 and cleaned up the same way — its backend stopped, `no container, network or volume remains for project phrasematch-smoke-1797271315-49865`. After the whole set of runs above, `docker ps -a` and `docker volume ls` filtered on `phrasematch-smoke` were both empty, so every project those runs created is gone. A run that never gets past its preflight removes nothing at all: it owns no container, network, volume or process yet, and the reused-name runs above left the existing volume in place.

> Note (2026-12-14, from the first harness run): the history check initially required stored phrases to be trim-stable, but §3 and §4 keep history query text exactly as submitted — padding included. The first run therefore failed on a harness expectation, not on the backend; the check now asserts only that the as-submitted phrase is not blank, and the reruns passed.

## Manual acceptance — pending

The browser companion check against the real backend and the macOS GUI flows need the browser acceptance work tracked in GH-37; that record is **pending** until the separate manual acceptance PR files it. Latency cohorts (poc-plan §6) are likewise not part of the automated record above.
