# T-018 — Approved Flash Next draft adapter

## Goal

Implement the opt-in Flash Next draft adapter for the owner draft path: one explicit owner request, one non-streaming attempt on the configured Mac Studio LAN runtime, and a result that waits for Maxim's review.

## Context

Read [§2](../../plan/poc-plan.md#2-system-and-components), [§5–§6](../../plan/poc-plan.md#5-lookup-persistence-and-correction), [§11](../../plan/poc-plan.md#11-owner-draft-path), and [D1](../../plan/decisions-for-maxim.md#d1-live-model-input-privacy-and-spend). The draft policy was approved on 2026-12-13. The current task specification is GitHub issue #40; #90 tracks the planned local `draft` command and private review queue that consume this adapter.

## Exact scope

Follow issue #40. In summary:

- Environment-only configuration from `PHRASEMATCH_DRAFT_BASE_URL`, `PHRASEMATCH_DRAFT_MODEL`, `PHRASEMATCH_DRAFT_PROMPT_FILE`, `PHRASEMATCH_DRAFT_PROMPT_VERSION`, and `PHRASEMATCH_DRAFT_API_KEY`. Invalid settings fail clearly before any network call, and the adapter never silently falls back to another paid model.
- One POST per admitted, sendable request to the configured base path `chat/completions` with streaming off, the 16,000 completion-token cap covering reasoning and answer tokens together, reasoning enabled, the required bearer key from `PHRASEMATCH_DRAFT_API_KEY`, the configured external system prompt, and the original `LookupRequest` (phrase spelling preserved) as the user message. An admitted request whose serialized UTF-8 body exceeds 64 KiB fails before sending with zero POSTs. No redirect following, application retry, or vendor failover.
- One active owner draft at a time through per-owner admission; a concurrent attempt is refused as busy rather than queued.
- One elapsed budget of ten minutes that starts after admission, before serialization, and covers transport, full body receipt, and validation, with body limits of 64 KiB for the request and 1 MiB for the response.
- Bounded decoding of the model's structured output through `DraftCardDecoder` against the private draft schema defined by #92; success returns validated draft JSON with provider provenance, with typed failure codes, terminal failure outcomes, and redaction of prompt, phrase, key, reasoning, and response content.
- Loopback-only tests in `backend/src/test/kotlin/app/phrasematch/provider/LiveLookupProviderTest.kt` plus the decoder and admission suites named by #40. Document exact setup and exit behavior in `backend/README.md`.

## Out of scope

Owner CLI and review queue (#90), conversion of validated draft JSON into `CardContent`, catalog publication, live calls during ordinary lookup tests, committing credentials, web research during lookup, and provider-specific client behavior.

## Acceptance criteria

- [ ] The issue #40 acceptance criteria hold: configuration fails clearly before any network call, the captured request matches the approved D1 policy, limits and typed failures behave as specified, and redaction covers every sensitive value.
- [ ] Mock tests cover outbound format and headers, the required key, the original phrase, one POST on failure, busy rejection, timeout, oversized bodies, malformed output, and cap and unsupported outcomes. The default fixture smoke still passes with all draft settings unset.
- [ ] Provider metadata identifies runtime, model, and prompt version. Neither raw prompts nor credentials appear in logs or source.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*LiveLookupProviderTest' --tests '*DraftCardDecoderTest' --tests '*DraftAdmissionTest')
```

The fixture smoke check requires the harness from #38, which blocks prerequisite #39. Run it with all draft settings unset.

```bash
(
  unset PHRASEMATCH_DRAFT_BASE_URL PHRASEMATCH_DRAFT_MODEL PHRASEMATCH_DRAFT_PROMPT_FILE \
    PHRASEMATCH_DRAFT_PROMPT_VERSION PHRASEMATCH_DRAFT_API_KEY
  ./scripts/poc-smoke.sh
)
```

## Dependencies

Blocked by #39, #91, #92, and #93. #90 consumes the adapter's `generate(request)`.

## Branch name

`task/T-018-live-provider`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-018: add the approved opt-in live model adapter`.
