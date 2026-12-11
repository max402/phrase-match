# T-006 — Provider port and deterministic fake

## Goal

Make known cache misses streamable and testable without a live model.

## Context

Read [§2](../../plan/poc-plan.md#2-system-and-components) and [§4–§6](../../plan/poc-plan.md#4-api-and-event-contract).

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/provider/LookupProvider.kt` and `FixtureLookupProvider.kt`. Define a request with lookup context and a monotonic deadline, a preview callback, a final content/provenance result, and typed unsupported, timeout and unavailable failures. Adapter work must honor the deadline and interruption.
- Register the fixture fake by default. Load only classpath `contract/fixtures/fake/make-mountain.json` and match its canonical key. Emit a preview built from its first German variant, then the fixture card. Use a short deterministic gap with a replaceable wait or clock for tests.
- Create `backend/src/test/kotlin/app/phrasematch/provider/FixtureLookupProviderTest.kt`.

## Out of scope

Model SDK, HTTP calls, seed fixtures, persistence, and SSE serialization.

## Acceptance criteria

- [ ] The known miss emits exactly one valid useful preview before deterministic final content, with generated provenance identifying fake, fixture model, and prompt version.
- [ ] Unknown misses yield `unsupported_phrase` with no fabricated output. Deadline or cancellation terminates the bounded wait.
- [ ] The provider tests require no network, API key or database.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*FixtureLookupProviderTest')
```

## Branch name

`task/T-006-fake-provider`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-006: add the provider port and deterministic fixture adapter`.
