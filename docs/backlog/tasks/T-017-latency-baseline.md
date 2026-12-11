# T-017 — First-useful latency baseline

## Goal

Measure and record whether the warmed local PoC meets the first-useful target.

## Context

Read [§1](../../plan/poc-plan.md#1-goal-and-exit-criteria), [§6](../../plan/poc-plan.md#6-latency-and-failure-handling), and T-016's acceptance notes.

## Exact scope

- Create `scripts/poc-latency.py` and `scripts/tests/test_poc_latency.py`. Run as a T-016 scenario. Use a monotonic clock per request and record first useful and complete timestamps. Run the exact warm-up and measurement counts in §6.
- Reset the fixed fake-generated card between cold trials using the disposable Compose project only. Require the harness-provided unique smoke project name and make the query match only the designated generated fixture. Keep reset outside the timed interval.
- Update `docs/plan/poc-acceptance.md` with measured stored and fake-cold durations, actual counts, failures, hardware and GUI spot-check timings. Preserve the threshold and record evidence if it is missed.

## Out of scope

Live-model benchmarking, background load testing, and rewriting the architecture for a performance miss.

## Acceptance criteria

- [ ] Report nearest-rank p50 and p95 for first useful content and completion, separately for 30 stored hits and 30 fake-cold misses.
- [ ] Verify every sample's mode and terminal event. Fail the gate on any sample error or first-useful p95 above 1,000 ms in either cohort.
- [ ] Tests demonstrate that an accepted-only stream is not useful and that threshold and percentile behavior are deterministic.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
python3 -m unittest discover -s scripts/tests -p 'test_poc_latency.py'
./scripts/poc-smoke.sh scripts/poc-latency.py
```

## Branch name

`task/T-017-latency-baseline`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-017: measure first-useful lookup latency`.
