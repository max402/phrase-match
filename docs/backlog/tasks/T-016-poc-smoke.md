# T-016 — Offline end-to-end acceptance smoke

## Goal

Verify the whole offline application on a disposable stack and record the manual client checks.

## Context

Read [§1](../../plan/poc-plan.md#1-goal-and-exit-criteria), [§7](../../plan/poc-plan.md#7-repository-layout-and-commands) and [§8](../../plan/poc-plan.md#8-testing-and-reference-cards).

## Exact scope

- Create `scripts/poc-smoke.sh`, `scripts/poc-smoke.py`, and `scripts/tests/test_poc_smoke.py`. Build a Boot jar, start it with a unique disposable Compose project, wait for liveness, run the scenario, and clean up only that project's process and volumes on exit.
- Default smoke ports are DB 55433 and HTTP 18081. Port collisions fail cleanly. Run the default Python scenario in two phases, keeping its expected card ID and revision in a temporary state file. The shell restarts the backend between phases while retaining the DB. For T-017, accept an optional repository-relative Python scenario instead. Invoke it once with the backend base URL as its first argument and set `PHRASEMATCH_SMOKE_COMPOSE_PROJECT`.
- Create `docs/plan/poc-acceptance.md` with reproducible commands, the Mac and browser smoke checklists, and observed outcomes. Exercise default ports for manual clients, or launch the desktop executable and Node with `PHRASEMATCH_BASE_URL` when connecting to an isolated instance.

## Out of scope

Performance thresholds, real inference, and deployment.

## Acceptance criteria

- [ ] Smoke checks stored seed cards, a fake miss with preview, a repeat hit, history, edit with revision precondition, stale revision, and persistence across a backend restart. Include unsupported input and an interrupted stream recovery test.
- [ ] The smoke harness test exercises stream parsing and asserts useful results and expected fixture content. The full scenario reports failures with a nonzero exit code.
- [ ] On the Mac, demonstrate the global shortcut, previews, errors, history, corrections and browser lookup against the real backend and record the results.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
python3 -m unittest discover -s scripts/tests -p 'test_poc_smoke.py'
(cd backend && ./gradlew test bootJar)
swift test --package-path macos
node --test web/*.test.mjs
npm ci --prefix contract
npm --prefix contract test
./scripts/poc-smoke.sh
```

## Branch name

`task/T-016-poc-smoke`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-016: verify offline lookup, corrections and restart end to end`.

## Architect note (from T-001 review)

Select the executable Boot JAR explicitly; `backend/build/libs` may also contain a `-plain.jar`.

Exercise the packaged backend against a fresh Compose volume (T-005 note).

## Architect note (from T-014 review)

Verify a correction is visible immediately in History, when reopening an older history entry, and on a same-key lookup after a backend restart.
