# T-019 — Live quality and latency evaluation

## Goal

Measure whether the approved provider is useful on new phrases within Maxim's data and spend limits.

## Context

Read [§6](../../plan/poc-plan.md#6-latency-and-failure-handling), [§8](../../plan/poc-plan.md#8-testing-and-reference-cards), [D1](../../plan/decisions-for-maxim.md#d1-live-model-input-privacy-and-spend), and the approved adapter's `backend/README.md`.

## Exact scope

- Add `scripts/live/holdouts.json` with 20 distinct public or original Russian expressions, expected meanings and plausible target alternatives, and cases where literal translation or false friends would be misleading. Keep them out of provider prompts and seed data. Use fewer only if the approved budget requires it, and record the resulting sample size.
- Add `scripts/live/evaluate.py` and `scripts/live/test_evaluate.py` with `--allow-live`, `--base-url`, and `--max-calls`. Require explicit opt-in, a loopback PhraseMatch URL, an enforced call limit derived from the approved spending ceiling and the adapter's per-request maximum, and an isolated live-configured DB with no holdout cards. Send each admitted holdout once, record timing and outcomes, and stop on the approved hard cap or provider failures that prevent a valid comparison.
- Create `docs/plan/live-evaluation.md` with count, intentional exclusions, first-useful and completion p50/p95, latencies by outcome, cost or its bounded estimate, and a card review scorecard. Ask a fluent reviewer to rate meaning, target phrasing and examples, register, false friends, and origin caution. Mark any unreviewed dimensions as pending.

## Out of scope

Public rollout, production writing input, changes to the offline acceptance gate, and unlimited paid retries.

## Acceptance criteria

- [ ] The local mock run tests limit enforcement and distinguishes a model miss from a cache hit and provider failure. No live invocation runs as part of automated tests.
- [ ] Within the approved scope, record completed live attempts and planned versus actual counts. Flag missing preview, slow cold response, and any misleading equivalents where observed.
- [ ] Keep credentials and private text out of the report. Live readiness is assessed separately from the fake-provider baseline.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
python3 -m unittest discover -s scripts/live -p 'test_evaluate.py'
python3 scripts/live/evaluate.py --help
```

After confirming the local backend and isolated DB are configured for the approved model, set `PHRASEMATCH_LIVE_MAX_CALLS` to the approved call limit and run:

```bash
python3 scripts/live/evaluate.py --allow-live --base-url http://127.0.0.1:18081 --max-calls "${PHRASEMATCH_LIVE_MAX_CALLS:?set the approved call limit}"
```

## Branch name

`task/T-019-live-evaluation`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-019: evaluate live idiom quality and latency`.
