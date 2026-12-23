# Live holdout evaluation record (GH-119)

This page records the live acceptance run of the approved owner draft path against the blind holdout corpus, as split out of #41. It publishes aggregates only: the private prompts, credentials, endpoint host, raw model outputs and evaluation queue paths stay out of this repository, and case-level records stay in the private evaluation queue. The 1,000 ms offline first-useful latency gate (poc-plan §6) is a separate, unchanged measurement of the two offline cohorts; nothing on this page feeds it.

## The run (2026-12-23, Maxim's Mac)

Toolchain: Temurin JDK 21.0.11 (also the `java` on the PATH at run time), Python 3.15.2 (Homebrew), backend Boot JAR `backend-0.1.0.jar` packaged by `backend/gradlew bootJar` from base commit 48d63dd (the merged draft codec #116, adapter #40, review queue #118 and evaluator #41 line).

One invocation of the holdout evaluator:

```console
$ python3 scripts/live/evaluate.py --allow-live \
    --jar backend/build/libs/backend-0.1.0.jar \
    --queue-dir <private evaluation queue, outside the checkout> \
    --max-calls 20
```

The corpus is the versioned 20 Russian expressions in `scripts/live/holdouts.json`; the evaluator refuses any of them that appears in the seed fixtures, attempts them in order, one child (`java -jar … draft generate --allow-model`) each, and retries nothing.

- **Ceiling.** 20 attempts: the owner authorized one attempt on each of the 20 holdouts for this run and no retries inside it (issue #119 owner decision, 2026-12-20). A pre-run synthetic probe of the live path used one expression outside the corpus and so consumed none of the 20.
- **Model configuration.** The approved D1 configuration: Flash Next with reasoning on Maxim's Mac Studio LAN runtime — one non-streaming attempt per request, the bearer key supplied through `PHRASEMATCH_DRAFT_API_KEY`, and the external system prompt supplied as a private file holding the concise trial prompt text of the reasoning trial recorded with the 2026-12-13 D1 decision, copied verbatim (prompt version `concise-2026-12-12`); the request encoder appends the pinned unsupported-expression suffix. The per-attempt limits D1 sets — 16,000 completion tokens including reasoning, a ten-minute deadline, 64 KiB request and 1 MiB response bodies — are enforced by the draft adapter, not by the evaluator.
- **Environment adaptation.** This workstation's process egress filter denies direct LAN connections from freshly launched JVM processes, so the children reached the runtime through a local loopback tunnel forwarded to it. The runtime, model, prompt, key and request body are the D1 configuration; elapsed times include the local hop.
- The run wrote its aggregate summary and 20 private case records under `evaluations/<run-id>/` in the evaluation queue (run id `20261223T183438Z`); the stored pending drafts and case records are the reviewer's case-level material.

## Attempt accounting

| Count | Value |
| --- | --- |
| Authorized for this run | 20 (one attempt per holdout, no retries) |
| Attempted | 20 |
| Excluded by the ceiling (unattempted) | 0 |
| Completed, as the evaluator classifies | 0 |
| Evaluator outcome `invalid-output` | 20 |
| Drafts stored reviewable in the private queue | 13 |
| Attempts the draft output validator rejected (child `invalid_output`) | 7 |
| `unsupported` verdicts | 0 |
| `timeout` failures | 0 |
| Token-cap (`output-limit`) failures | 0 |
| Other child outcomes | 0 |

Every attempt ended in the evaluator's `invalid-output` class: 13 only because of the timestamp-contract defect below (their artifacts satisfy #118's envelope and the drafts are reviewable), and 7 because the private draft validator genuinely refused the model's JSON. See [Defect surfaced by this run](#defect-surfaced-by-this-run).

## Timing

Elapsed is the evaluator's monotonic terminal time per attempt: from just before spawning the child to after classifying its result. Statistics are nearest-rank.

| Cohort (its outcome) | Denominator | elapsed p50 | elapsed p95 |
| --- | --- | --- | --- |
| Time to reviewable final draft — attempts whose draft landed in `pending/` | 13 | 68.7 s | 160.9 s |
| Output-validator rejections — child exit 4 `invalid_output` | 7 | 49.9 s | 374.7 s |
| All attempted cases (the attempt denominator) | 20 | 63.2 s | 160.9 s |
| `timeout` outcome | 0 | undefined | undefined |
| Token-cap (`output-limit`) outcome | 0 | undefined | undefined |

- **Time to reviewable final draft** is measured per attempt from the explicit request to the reviewable output, as poc-plan §11 defines the metric: the queue stores the complete artifact before the child prints its success line, so the 13-attempt cohort above is that time.
- **Time to first useful draft is unavailable for this command**: `draft generate` emits exactly one success line, written only when the reviewable artifact is stored; there is no earlier first-useful event to time.
- **Timeout rule check:** no attempt timed out, so the attempt denominator carries zero timeout contributions and no attempt inflated the reviewable-draft cohort.
- The 46/49 JSON cards and 42-second median quoted in the D1 record are the 2026-12-13 reasoning trial's results on the trial corpus and runner — historical, not this cohort.

## Bounded token usage

`draft generate` reports no token counts, so this run can state the bound and its breaches, not consumption: every attempt ran under the D1 per-attempt caps (16,000 completion tokens including reasoning, 64 KiB request, 1 MiB response, ten-minute deadline) and neither the token cap (`output-limit`: 0) nor the deadline (`timeout`: 0) was breached in any of the 20 attempts. The attempts ran one at a time, one draft active at a time, for a total of 30 min 27 s of attempt time. Recording per-attempt usage is a follow-up candidate outside this ticket.

## Retry needs

Under D1 every failure is terminal for its attempt and a re-request is a new explicit attempt. The 7 validator-rejected holdouts need 7 explicit re-requests if the owner wants drafts for them; the 13 reviewable drafts need review, not retry. No retry was issued inside this run.

## Reviewer coverage

Maxim reviews every draft personally (D1). At filing time no draft has been scored, so every review dimension is pending with a reviewed denominator of 0. The six dimensions and the fields the drafts actually carry:

| Review dimension | State | Aggregate over the 13 reviewable drafts |
| --- | --- | --- |
| Meaning | pending — reviewed denominator 0 | a meaning note is present in 13/13 |
| Alternatives | pending — reviewed denominator 0 | 2–4 analog lines spread over the two target languages in all 13 |
| Examples (where present) | pending — reviewed denominator 0 | the private draft format carries no example field: examples are absent in 13/13 |
| Register | pending — reviewed denominator 0 | the private draft format carries no register field: absent in 13/13 |
| False friends | pending — reviewed denominator 0 | the private draft format carries no warnings/false-friend field: absent in 13/13 |
| Origin caution | pending — reviewed denominator 0 | an origin note is present in 13/13; it states "unknown" in 8/13 |

Supporting aggregates: every draft names its source language as Russian and leaves the literal-translation field empty, as the draft contract requires for a Russian source; each carries 3 sense-knots and 3–4 tags; the cultural-code field is empty in 1/13. Reviewing proceeds draft by draft against the stored pending artifacts (`draft approve <id>` marks one approved); owner scoring of the dimensions above is the outstanding step for this run.

## Defect surfaced by this run

The evaluator classifies a completed attempt by checking the stored pending artifact, and its `createdAt` check accepts only whole-second UTC text. #118 writes that timestamp with `CanonicalUtc` — the repository's contract form (`utcDateTime`: `T`/`Z` literal, seconds always present, an optional fraction of 1–9 digits, trailing zeros omitted), and a wall-clock instant in practice carries the fraction. The evaluator (#41) was written before #118 landed, so all 13 otherwise-valid reviewable drafts were classified `invalid-output` on a legal timestamp spelling while their artifacts satisfy #118's envelope exactly.

Follow-up (an evaluator edit, out of #119's scope): relax the evaluator's `createdAt` acceptance to the canonical form `CanonicalUtc` accepts — and update the evaluator tests that pin the fractionless spelling. With that fix, the run's cohort classifies as 13 `completed` / 7 `invalid-output` on the same 20 attempts.

## Scope

D1 model selection is unchanged; Qwen4 was not evaluated; the evaluator code is used exactly as merged (#41, untouched by this ticket); no frontend publication; the offline latency gate is untouched.
