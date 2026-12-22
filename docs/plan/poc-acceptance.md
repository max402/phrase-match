# PoC acceptance record

poc-plan §8 requires GUI and automated acceptance to be recorded separately. This page holds the automated record (GH-38, GH-39); the manual/browser record filed by GH-115 follows under [Manual acceptance (GH-115)](#manual-acceptance-gh-115) and is observation evidence, not harness output.

## Automated acceptance (GH-38)

Run on Maxim's Mac on 2026-12-14: Temurin JDK 21.0.11, Docker Compose v5.7.0 (Rancher Desktop), Python 3.15.2 (Homebrew). `java` on the PATH here is JDK 26, which Gradle 8.14.9 cannot compile its Kotlin DSL with, so the backend build and the backend launch both ran with `JAVA_HOME` and `PATH` pointed at Temurin 21.0.11. Re-run on 2026-12-19 with the same toolchain (`java` on the PATH is Temurin 21.0.11 by then, and the backend build still carried `JAVA_HOME` pointed at it); the outcomes dated 2026-12-19 below are from that re-run, after the review conversations on PR #143.

### What the automated smoke covers

`./scripts/poc-smoke.sh` builds the Boot JAR, claims a disposable Compose project name — refusing one that already owns containers, networks or volumes — and starts the project under it, so the PostgreSQL volume is one this run created (host port 55433); it launches the backend on 127.0.0.1:18081 against that database with the fake provider and polls `/health` against a wall-clock deadline — counting an answer only when the backend process it launched owns the listener on that port — before checking anything. One invocation, one fresh database, verifies:

- both seed hits, byte-for-byte against the curated fixtures, plus the normalized (lowercased, NBSP-padded) submission of the first seed serving the same card while history keeps the spelling as typed;
- unsupported input ending `accepted → lookup_error` with non-retryable `unsupported_phrase` and no history entry;
- the one generatable phrase read to its end while the database is still fresh — `accepted → preview → complete` under `servedFrom: generated` — before anything spends that cold lookup, so a cold card the server committed while its terminal frame went unsent cannot pass: from the next read onwards every lookup of that phrase is an ordinary stored hit carrying a complete card;
- §6's fixture-only reset between those two reads: only the card that cold read wrote, and only the history rows linked to it, deleted inside the Compose project this invocation claimed (`docker compose exec` + `psql`, never through a JDBC URL or a host port that could name a different stack), and proved afterwards by that card answering 404 and the curated seed card it never named still answering 200 at revision 1;
- an interrupted stream (client hangs up right after `preview`, no terminal frame seen) leaving no partial card, and the same lookup recovering to a complete card matching the curated fake-provider fixture — accepting whichever order §4 pairs with `servedFrom`: the stored hit `accepted → complete` when the interrupted attempt committed, or the cold retry `accepted → preview → complete` when it aborted before persisting, both of which the reset above keeps reachable;
- the repeat lookup serving that card from storage with the same UUID;
- history paging and the exclusive `before` cursor covering every row exactly once;
- a successful edit raising revision 1 → 2 with the new ETag, and a stale `If-Match: "1"` answering 412 `stale_revision` without disturbing the stored correction;
- after the harness restarts the backend process against the same volume, the corrected snapshot again by UUID and revision 2, a new lookup serving it from storage, the seeds still served, and the pre-restart history readable. Phase two submits the first seed only in its canonical spelling, so the exact padded, lowercased history entry proves that the phase-one submission persisted.

The harness captures each phase's output, prints one evidence line per run, and audits every captured log against the exit status that produced it, so a run cannot claim a pass its log does not record. Both backend launches — the first and the one that follows the restart — run under `env -i` with an allowlisted environment (the OS variables a JVM needs, plus `PHRASEMATCH_PORT` and `PHRASEMATCH_DB_URL` set by the harness itself), with `spring.config.location` pinned to the packaged `classpath:/application.yml` and the selected port and JDBC URL named on the java command line; inherited `SPRING_DATASOURCE_URL`, `SPRING_FLYWAY_URL`, `SPRING_PROFILES_ACTIVE`, `SPRING_APPLICATION_JSON`, `JAVA_TOOL_OPTIONS` or `_JAVA_OPTIONS` therefore cannot move this run's migrations, listener, card writes or JVM options off the stack it created. The claimed project name is exported as `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` for the whole run, including the scenario it runs, because §6's fixture-only reset can only name the database it may delete from by that project. Teardown stops only the backend process and removes only the Compose project this invocation started, with its volume; `down -v` and the queries that confirm it are retried, Docker's exit status is reported separately from its output, and a cleanup the run could not verify fails the run even when every scenario passed. GUI and browser acceptance, the §6 latency gate, real inference and production databases are out of this scope.

### Commands

```console
$ python3 scripts/tests/test_poc_smoke.py
$ (cd backend && ./gradlew test bootJar)
$ ./scripts/poc-smoke.sh
$ ./scripts/poc-smoke.sh scripts/poc-smoke.py
```

Ports default to HTTP 18081 and DB 55433; `PHRASEMATCH_PORT`, `PHRASEMATCH_DB_PORT` and `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` override them. A repository-relative scenario argument runs that script once, with `http://127.0.0.1:18081` as its argv[1], in place of both default phases — above, the smoke's own check set is the scenario. That argument is resolved to a canonical regular file inside this checkout before the project name is claimed, the ports are probed and the build starts: a path that traverses out of the repository, and a link that resolves outside it, are refused, and what runs is the resolved path rather than the argument re-read. `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` is exported to everything the run starts, including the scenario, so the §6 fixture-only reset can name the stack its delete belongs to.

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

Re-run on 2026-12-19, after the review conversations on PR #143. `55433` was held on this machine by an unrelated `ssh` tunnel, so these runs passed `PHRASEMATCH_DB_PORT=55443` and kept HTTP 18081:

- `scripts/tests/test_poc_smoke.py`: 74 tests, `OK`. New since 2026-12-14: the cold generation read (`accepted → preview → complete` under `servedFrom:"generated"` passes and records the card; a cold card committed while its `complete` frame went unsent fails; a cold read answered from `stored` fails; a completion with no preview fails; a stream that ends before its last frame dispatches fails; the order pins completion → reset → hang-up → recovery), §6's fixture-only reset (the command names the claimed project and this repository's `compose.yaml` and carries no JDBC URL or host port; the SQL deletes only that card id and its own history rows; a card id that is not a canonical UUID never reaches the database; `psql` exit status, a `psql` timeout and a missing `docker` are each reported; the generated card gone and the seed card still at revision 1 pass, while a surviving generated card, a seed card the reset also removed and a seed moved off revision 1 each fail; the run refuses to reset without the exported project name; and cold read → reset → hang-up → stored recovery is walked end to end on canned streams), and the shell half's scenario argument guard, exercised by sourcing `scripts/poc-smoke.sh` so no project name is claimed, no port is probed and nothing is built.
- `(cd backend && ./gradlew test bootJar)`: `BUILD SUCCESSFUL in 59s` — the backend suite, integration tests against PostgreSQL included.
- Default harness: exit 0 under `phrasematch-smoke-1797687795-36701`, `GET /health answered 200 after 3s over 6 probes`, phase one 16 checks `pass` (15 scenarios plus the state file, `cardId=0d2b5bd1-ae51-46dc-99a3-993f6c1927f1 revision=2`), `backend launch 2` against the same JDBC URL and the same volume answering `200 after 2s over 5 probes`, phase two 7 checks `pass`, both evidence lines audited `consistent with the scenario's exit status 0`, and the verified cleanup line for that project.
- The port conflict observed on the way to that run: exit 1 with `poc-smoke: error: port 55433 is already served by ssh (pid 76523); this run wants it free and leaves that listener alone`, after claiming and preflighting its project name but before the build and before anything was started; the lock was released on the way out, no container, network or volume was created, and that same `ssh` listener was still listening when the rerun with the override finished.
- Custom scenario (`./scripts/poc-smoke.sh scripts/poc-smoke.py`): exit 0 under `phrasematch-smoke-1797687842-37006`, logging `running scenario scripts/poc-smoke.py (/Users/max/IdeaProjects/phrase-match.worktrees/feat-38-t-016-run-the/scripts/poc-smoke.py) once against http://127.0.0.1:18081` — the resolved path, not the argument — and 15 checks `pass` from scenario mode, `cold-generated-completion` and `cold-fixture-reset` among them, the latter reaching the stack through the project name the harness exported.
- Backend configuration is not inherited from the caller (harness probe): the default run again under `SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55999/notthisdatabase`, `SPRING_FLYWAY_URL=jdbc:postgresql://127.0.0.1:55998/notthisdatabase`, `SPRING_FLYWAY_ENABLED=false`, `SPRING_FLYWAY_USER`/`SPRING_FLYWAY_PASSWORD=other`, `SPRING_CONFIG_LOCATION` and `SPRING_CONFIG_ADDITIONAL_LOCATION` pointed at directories that do not exist, `SPRING_PROFILES_ACTIVE=gh38probe`, `SPRING_APPLICATION_JSON='{"server":{"port":19999}}'`, `PHRASEMATCH_LOOKUP_MODE=reviewed-only`, `JAVA_TOOL_OPTIONS=-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:55997/x` and `_JAVA_OPTIONS=-Dspring.flyway.enabled=false` — none of those databases exists here. Exit 0 with the same 16 and 7 passing checks under `phrasematch-smoke-1797687891-37282`, and both backend logs (`backend-1.log`, `backend-2.log`) recording `Database: jdbc:postgresql://127.0.0.1:55443/phrasematch (PostgreSQL 18.7)` and `Tomcat started on port 18081` with `No active profile set, falling back to 1 default profile: "default"` and neither carrying a `Picked up JAVA_TOOL_OPTIONS` or `Picked up _JAVA_OPTIONS` line. The two `Picked up` lines in that run's output come from Gradle's own JVM while it built the JAR, not from either backend launch. Migrations, datasource, profile, config files, listener and JVM options therefore stayed on the stack the invocation created on both launches, and the seeds the phases compared their fixtures against are the ones that fresh volume was migrated with.
- Scenario arguments that leave the checkout are refused before anything is claimed (harness probes): `./scripts/poc-smoke.sh ../README.md` exited 1 with `poc-smoke: error: scenario ../README.md resolves to /Users/max/IdeaProjects/phrase-match.worktrees/README.md, outside this repository (/Users/max/IdeaProjects/phrase-match.worktrees/feat-38-t-016-run-the); the scenario must be a repository-relative path that stays inside the checkout`, and a link planted at `scripts/gh38-escape-probe.py` pointing at `../../../README.md` exited 1 the same way, naming `/Users/max/IdeaProjects/README.md`. Neither run printed a project claim, a port probe or a build line, no `/tmp/poc-smoke-project-*.lock` was left, and no container, network or volume carried a `phrasematch-smoke` name afterwards.
- Cleanup after the whole 2026-12-19 set: `docker ps -a` and `docker volume ls` filtered on `phrasematch-smoke` were both empty, no `/tmp/poc-smoke-project-*.lock` remained, and the backend processes these runs started were gone.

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

## Latency gate (GH-39)

`scripts/poc-latency.py` measures the poc-plan §6 first-useful gate on the warmed disposable stack, with the two cohorts measured separately: **stored** — fixture hits on the two curated seeds, alternated, where the complete stored card is the useful result — and **cold** — the generated fixture phrase, where the useful result is the preview of `accepted → preview → complete` under `servedFrom: "generated"`. Each cohort runs five warm-up submissions then thirty serial measured submissions. One monotonic clock starts at request submission and stops when the useful event and the terminal `complete` have been parsed; header arrival and `accepted` do not count. Every sample is checked for its expected event order, `servedFrom` and terminal event. Before every cold submission — warm-ups included — only the designated generated fixture card and the history rows linked to it are deleted, by canonical key with `origin = 'generated'`, inside the Compose project the harness claimed (`PHRASEMATCH_SMOKE_COMPOSE_PROJECT`, never through a host port or JDBC URL), outside the timed interval. The gate fails on any sample error or a nearest-rank p95 for first-useful content above 1,000 ms in either cohort; p50 and p95 are reported per cohort for first useful and completion. The measurement pieces that need no backend — the nearest-rank percentile, the 1,000 ms boundary, the accepted-only sample, the reset scoping and its ordering — are unit-tested in `scripts/tests/test_poc_latency.py`.

### Commands

```console
$ python3 -m unittest discover -s scripts/tests -p 'test_poc_latency.py'
$ PHRASEMATCH_DB_PORT=55443 ./scripts/poc-smoke.sh scripts/poc-latency.py
```

### Observed outcome

Run on Maxim's Mac on 2026-12-19. Hardware as the scenario recorded it: `macOS-27.2.1-arm64-arm-64bit-Mach-O on arm64, 10 CPUs, Python 3.15.2`; the backend built and ran on Temurin JDK 21.0.11 (the `java` on the PATH), Docker 29.9.2 with Compose v5.7.0. `55433` was held by an unrelated `ssh` tunnel, so the run passed `PHRASEMATCH_DB_PORT=55443` and kept HTTP 18081, under its own project name `phrasematch-smoke-1797692855-77242` with a fresh volume; `GET /health answered 200 after 3s over 5 probes`.

- `python3 -m unittest discover -s scripts/tests -p 'test_poc_latency.py'`: 36 tests, `OK` — the ticket's percentile example (thirty samples from 1 to 30 ms give p50 15 ms and p95 29 ms) and the rank arithmetic against float noise; the threshold boundary (a first-useful p95 of exactly 1,000 ms passes, 1,001 ms fails, and the rank decides it rather than the average); the accepted-only stream (no first-useful result, no terminal event — a sample error that fails the gate) together with the wrong shapes in both directions (a stored hit answered from `generated`, a cold miss answered from `stored`, a cold miss without its preview, a stored hit carrying one, a preview without its example); the reset scoping (the command names the claimed project and this repository's `compose.yaml` with no JDBC URL or host port, and the SQL deletes only the fixture key's generated card and only its own history rows) and the ordering (on one shared log, reset and submit alternate thirty-five times, warm-ups included, and a failed reset is still followed by its submission); and a full canned run recording five warm-ups and thirty measured submissions per cohort with separate p50 and p95 for first useful and completion, its evidence line passing the same audit the harness runs.
- `PHRASEMATCH_DB_PORT=55443 ./scripts/poc-smoke.sh scripts/poc-latency.py`: exit 0, all 8 checks `pass`, 0 errors. Measured counts: 5 warm-ups and 30 measured submissions per cohort; 35/35 cold-cohort fixture resets. Nearest-rank percentiles over the 30 measured samples of each cohort:

| Cohort | Metric | p50 | p95 |
|---|---|---|---|
| stored (fixture hits) | first useful | 7.0 ms | 9.5 ms |
| stored (fixture hits) | complete | 7.0 ms | 9.5 ms |
| cold (generated fixture) | first useful | 4.8 ms | 5.2 ms |
| cold (generated fixture) | complete | 174.6 ms | 181.3 ms |

  First-useful p95 is 9.5 ms stored and 5.2 ms cold against the 1,000 ms gate: **pass** in both cohorts. Every stored sample carried `accepted → complete` under `servedFrom: "stored"`; every cold sample carried `accepted → preview → complete` under `servedFrom: "generated"`, which is also the standing proof that each reset left the phrase cold. Teardown removed only the project this run claimed, verified by `no container, network or volume remains for project phrasematch-smoke-1797692855-77242`. The run's logs are in the temporary directory the harness printed (`poc-smoke.rup89v`); the per-sample durations are in that run's captured scenario log, and the whole outcome is reproducible with the command above.

Re-run on 2026-12-20 on this branch, with every command's exit code and result lines recorded below. Hardware as the scenario recorded it: `macOS-27.2.1-arm64-arm-64bit-Mach-O on arm64, 10 CPUs, Python 3.15.2`; the backend built with Temurin JDK 21.0.11 (the `java` on the PATH; `BUILD SUCCESSFUL in 1s`, the boot JAR up to date from the earlier build), Docker 29.9.2 with Compose v5.7.0. The unrelated `ssh` tunnel (pid 76523) still holds 55432, 55433, 5432 and 55443 on this machine, so the two default database ports and the 2026-12-19 override were all refused by the port preflight, and the passing run passed `PHRASEMATCH_DB_PORT=55444`.

- `python3 -m unittest discover -s scripts/tests -p 'test_poc_latency.py'`: **exit 0** — `Ran 36 tests in 0.114s` and `OK`.
- `./scripts/poc-smoke.sh scripts/poc-latency.py` (the command the ticket states, without an override): **exit 1**, before the build and before anything was started — `poc-smoke: error: port 55433 is already served by ssh (pid 76523); this run wants it free and leaves that listener alone`, after claiming and preflighting `phrasematch-smoke-1797731317-2925`. An environment conflict on the default DB port, not a failure of this ticket's files; the same `ssh` listener was untouched.
- `PHRASEMATCH_DB_PORT=55443 ./scripts/poc-smoke.sh scripts/poc-latency.py`: **exit 1** the same way — `poc-smoke: error: port 55443 is already served by ssh (pid 76523)`, the 2026-12-19 override now held by the same tunnel.
- `PHRASEMATCH_DB_PORT=55444 ./scripts/poc-smoke.sh scripts/poc-latency.py`: **exit 0**, all 8 checks `pass`, 0 errors, under its own fresh project `phrasematch-smoke-1797731398-4091` (`GET /health answered 200 after 3s over 6 probes`). The result lines:

  ```console
  poc-latency: note hardware: macOS-27.2.1-arm64-arm-64bit-Mach-O on arm64, 10 CPUs, Python 3.15.2
  poc-latency: note stored cohort: 5 warm-up submissions and 30 measured submissions
  poc-latency: note stored first useful: p50 8.0 ms, p95 12.3 ms over 30 measured samples
  poc-latency: note stored complete: p50 8.0 ms, p95 12.3 ms over 30 measured samples
  poc-latency: note stored gate: pass
  poc-latency: note cold cohort: 5 warm-up submissions and 30 measured submissions
  poc-latency: note cold first useful: p50 4.9 ms, p95 5.3 ms over 30 measured samples
  poc-latency: note cold complete: p50 165.4 ms, p95 175.9 ms over 30 measured samples
  poc-latency: note cold gate: pass
  poc-latency: check cold-reset outcome=pass — 35/35 fixture resets, each before one cold submission and outside its timed interval; 0 errors
  evidence: consistent with the scenario's exit status 0
  ```

  Nearest-rank percentiles over the 30 measured samples of each cohort, first-useful p95 12.3 ms stored and 5.3 ms cold against the 1,000 ms gate: **pass** in both cohorts, 0 sample errors. Both cohorts' event order, `servedFrom` and terminal event were checked per sample (the `stored-measured-samples` and `cold-measured-samples` checks, 30/30 each, 0 errors). Teardown removed only the project this run claimed, verified by `no container, network or volume remains for project phrasematch-smoke-1797731398-4091`. The run's logs are in the temporary directory the harness printed (`poc-smoke.mjJMPt`).

### GUI spot check (app timer) — pending

§6 records the GUI spot checks separately from this automated record: the macOS app's own timer on a warmed stack, checked in the editor flows rather than by the harness. That record is **pending** with the manual acceptance work tracked in GH-37; the automated numbers above do not stand in for it.

## Manual acceptance (GH-115)

Filed 2026-12-22 on Maxim's Mac (macOS 27.2, arm64). Build under test: the app, backend and proxy code of this branch's commit `81acc71292f98e2902050e4557254cb147ba7a5e`; that commit changes only this record file, so the tested code is identical to its parent `ef247040d767d90bd9266dea8f3079dd8571d579`. Everything under this heading is **observed UI evidence**, distinct from the automated records above, which are harness output: the checks below were performed interactively against a disposable PoC-mode stack and read back through screen captures and the database, not by the smoke harness. The §6 GUI spot check (app timer) stays **pending** — it is not part of this ticket — and #43 still covers the separate reviewed-only browser pass.

### Test evidence (recorded separately from the interactive checks)

Run on 2026-12-22 on this machine (Swift 6.4.2, target `arm64-apple-macosx27.2.0`; Node v24.14.1):

- `swift test --package-path macos`: **exit 0**, rerun 2026-12-22 with the full log kept. The full log carries exactly two test-run summaries, one per test target: PhraseMatchCoreTests — `Test run with 140 tests in 9 suites passed after 30.806 seconds.`, and PhraseMatchAppTests — `Test run with 24 tests in 4 suites passed after 10.600 seconds.`, neither with a failure. The log also holds two XCTest `All tests` bundles that executed 0 tests each: both targets use swift-testing, so their XCTest bundles are empty scaffolding. An earlier entry for this line kept only the last summary line and wrongly claimed both targets were covered by it; that parenthetical is removed.
- `npm ci --prefix contract`: **exit 0**.
- `npm --prefix contract test`: **exit 0** — `tests 104`, `suites 14`, `pass 104`, `fail 0`.
- `node --test web/*.test.mjs`: **exit 0** — `tests 189`, `suites 44`, `pass 189`, `fail 0`.

These four results are the automated portion of this ticket's evidence; the desktop and browser observations below are the interactive portion.

### Stack

- Disposable Compose project `phrasematch-manual-115` started from this repository's `compose.yaml` with `PHRASEMATCH_DB_PORT=55444`: the unrelated `ssh` tunnel (pid 76523) still held 55432 and 55443, as in the 2026-12-19/20 runs above.
- Backend: `java -jar backend/build/libs/backend-0.1.0.jar` on 127.0.0.1:18081 against `jdbc:postgresql://127.0.0.1:55444/phrasematch`, default PoC-mode fake provider. `/health` answered 200 after 4s, and `lsof -nP -a -p <pid> -iTCP:18081 -sTCP:LISTEN` confirmed the launched process owned the listener.
- Proxy: `PHRASEMATCH_BASE_URL=http://127.0.0.1:18081 node web/server.mjs` served the companion at http://127.0.0.1:4173 and forwarded `POST /api/v1/lookups` to the backend. Because the backend port is nondefault, both the desktop executable and the Node proxy were pointed at it through `PHRASEMATCH_BASE_URL`, as the ticket's Interfaces section prescribes.
- Desktop app: built with `macos/scripts/build-app.sh` (`macos/.build/PhraseMatch.app`, ad-hoc signed) and launched with `PHRASEMATCH_BASE_URL=http://127.0.0.1:18081`.

### Observed browser check

Real Chrome build, driven headless over raw CDP: **Google Chrome 159.0.8154.113** (`HeadlessChrome/159.0.0.0` user agent, `--headless=new`), opened against the proxy-served companion page `http://127.0.0.1:4173/`. The generated fake fixture phrase `делать из мухи слона` was typed into the page's phrase field and submitted through the page's own button; a MutationObserver recorded the status/result surfaces. The fresh volume made the lookup cold, so the preview was expected and observed.

Observed order (timestamps are page `performance.now()` milliseconds at the recorded DOM change):

| t | status surface | result surface |
|---|---|---|
| 142 | `Looking up…` | empty |
| 257 | `Provisional result — waiting for the completed card.` | `Provisional` heading with partial card content (meaning and first German variant), provisional flag true |
| 448 | `Lookup complete.` | completed card: phrase heading, meaning, German variants with register/notes/examples, English variants; provisional flag false |

So the browser evidence is a visible preview followed by a completed card, in that order, through the proxy (`POST /api/v1/lookups`). Stack cleanup for this run is recorded under Cleanup evidence below.

### Observed desktop checks

Each named action below has its observed result; none was pending. The app's global shortcut is ⌃⌥⇧P.

- **Shortcut and focus, TextEdit:** with TextEdit frontmost (a document containing a typed, selected phrase), the shortcut opened the lookup panel and moved keyboard focus to its phrase field: text typed immediately afterwards replaced the field's selected content, verified by reading the field back from a screen capture. The panel does not copy the editor's selection into the field — by design it keeps its previous field text, selected and ready to replace — so the focus requirement is that the field takes the keyboard, which it did.
- **Shortcut and focus, Sublime Text (the second editor):** same result from Sublime Text frontmost — the shortcut opened the panel, and characters typed from the Sublime context landed in the panel's field (the field read back as `Wsublime-focus-check` after two typed inputs).
- **Escape:** from both the TextEdit and the Sublime Text contexts, Escape closed the panel and keyboard focus went back to the invoking editor (the frontmost query reported TextEdit, then `sublime_text`, after each Escape). The panel's close button dismisses through the same path (observed once: the window left the screen list).
- **Menu fallback:** the `PM` status item's menu offers `Look up` with no hotkey-failure item (registration succeeded); clicking it opened the panel — the same route the hotkey uses.
- **Preview:** the generated fixture card and its history rows were deleted inside the Compose project (`DELETE FROM lookup_history WHERE card_id = …; DELETE FROM card_documents WHERE id = … AND origin = 'generated'`, one row each, psql through `docker compose exec`), making `делать из мухи слона` cold again. Submitting it from the panel showed, in a sequence of rapid screen captures: the previous completed card → **`Provisional — still being refined`** with partial content (frame 6) → the completed card with the full fixture content (frame 7 onward). The preview was visible, then replaced by the complete card.
- **Typed failure:** submitting `совершенно не поддерживается фразой` produced the failure message `Phrase is not in the seed data — no provider output was available for it.` with no retry hint (the failure is non-retryable), and the failed phrase gained no `lookup_history` row — the database held only the two successful lookups' rows afterwards.
- **History and corrections:**
  - A completed card in the open lookup result and in History carries an `Edit…` control at the card's end; it opens a separate `Correct card — PhraseMatch` window with the source read-only and editable meaning/variant fields.
  - Saving raises the revision: the database moved 1 → 2 → 3 across two saves (the first save re-saved the unchanged meaning; the second carries the corrected meaning ending `[hand-corrected]`), and the editor reported `Saved — revision 3.`
  - **Immediately:** after closing the editor, the History card page showed the corrected meaning including `[hand-corrected]` without a manual reload.
  - **From an older entry:** a newer lookup (`копаться в грязном белье`, which became the newer history row) was made, then the older `делать из мухи слона` entry was reopened from the History list — it displayed the latest corrected revision.
  - **After restart:** the backend process was killed and a new process launched against the same volume (`/health` 200 after 4s). Reopening the History list and the same entry displayed the same latest corrected revision.

### Observation method and environment notes

The app's accessibility tree was degraded in this session (window elements reported zero frames; System Events listed no windows for the app, TextEdit or Sublime), so observations were made by capturing the screen, cropping the panel window's bounds from the capture, and reading the text with Vision OCR; input was CGEvents posted to the session event tap (keyboard, mouse, scroll, and the ⌃⌥⇧P shortcut). Two session quirks to know for the next manual pass, not app findings: the agent host app held the frontmost slot persistently, so the frontmost-app query kept reporting the editor even while the panel had keyboard focus — focus was therefore verified by where typed text landed; and the display sleeps between checks, so every capture is preceded by `caffeinate -u` (a capture taken while the display sleeps is entirely black). Cyrillic typed through System Events `keystroke` came out as repeated `a`s on this keyboard layout; unicode keyboard events preserved it.

### Cleanup evidence

After the checks: the app, the proxy, headless Chrome and the backend were stopped; `docker compose -p phrasematch-manual-115 down -v --remove-orphans` removed the project's container, volume and network, and `docker ps -a`, `docker volume ls` and `docker network ls` filtered on `phrasematch-manual-115` were all empty afterwards. The `PHRASEMATCH_BASE_URL` set with `launchctl setenv` for the `open`-launched app was unset again. The scratch CDP probe script used for the browser check was removed from the checkout; this PR touches only this file.

The §6 latency cohorts' GUI spot checks (app timer) remain **pending** under the Latency gate (GH-39) above; the automated numbers there do not stand in for them.
