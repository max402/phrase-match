# T-018 — Approved live provider adapter

## Goal

Implement one explicitly selected live model behind the existing adapter port.

## Context

Read [§2](../../plan/poc-plan.md#2-system-and-components), [§5–§6](../../plan/poc-plan.md#5-lookup-persistence-and-correction), and [D1](../../plan/decisions-for-maxim.md#d1-live-model-input-privacy-and-spend). Start after the coordinator records the selected endpoint, model, input policy, credential source and limits.

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/provider/live/` for the HTTP transport, prompt mapping, bounded schema output parsing and provenance. Update provider selection and `backend/src/main/resources/application.yml` to opt in via `PHRASEMATCH_PROVIDER=live`. Keep credentials in the selected runtime secret source.
- Retain the six-second deadline and capped request/response sizes. Apply a provider output token cap. Map the model's structured out-of-scope classification to `unsupported_phrase`. Emit a typed preview only once a complete useful variant is decodable; a single final response is acceptable. Keep prompts restricted to the explicitly submitted phrase and required language/format context.
- Create `backend/src/test/kotlin/app/phrasematch/provider/LiveLookupProviderTest.kt` with a local mock endpoint. Document exact setup and exit behavior in `backend/README.md`.

## Out of scope

Live calls during unit tests, vendor failover, committing credentials, web research during lookup, and provider-specific client behavior.

## Acceptance criteria

- [ ] Fake remains the default. Live opt-in without required configuration fails clearly and never silently falls back to another paid model.
- [ ] Mock tests cover outbound format, bounded structured output, timeout, malformed output, rate limit, and redaction. Default smoke still passes without credentials.
- [ ] Provider metadata identifies model and prompt version. Neither raw prompts nor credentials appear in logs or source.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*LiveLookupProviderTest')
./scripts/poc-smoke.sh
```

## Branch name

`feat/T-018`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-018: add the approved opt-in live model adapter`.

## Architect note (from T-008 review)

`FixtureLookupProvider`'s absolute-`nanoTime` deadline comparison is fixed in T-008; the live provider must use the same elapsed-time subtraction.
