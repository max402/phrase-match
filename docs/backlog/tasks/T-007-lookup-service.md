# T-007 — Cache-first lookup orchestration

## Goal

Resolve stored cards before any model call and make generation failure safe.

## Context

Read [§4–§6](../../plan/poc-plan.md#4-api-and-event-contract).

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/lookup/LookupService.kt` and lookup event types. Accept a validated request and an event sink. Expose a distinct result for stored and generated completions.
- Use `CardStore` and `LookupProvider` from T-005 and T-006. Implement an in-process per-key reservation and a two-key generation bound with nonblocking admission. Recheck storage after acquiring the slot, pass the monotonic deadline to the provider, and do not persist a late final payload.
- Validate preview before emission and final content before calling the transactional store. Release owned reservations in every terminal path, including sink failures. Create `backend/src/test/kotlin/app/phrasematch/lookup/LookupServiceTest.kt` with deterministic test doubles and concurrency gates.

## Out of scope

Transport framing, durable jobs, background workers, and live provider.

## Acceptance criteria

- [ ] A stored hit calls the provider zero times and records history once. A cold success emits preview before commit, then complete after commit. Repeats show the stored card.
- [ ] Same-key contention yields `lookup_in_progress`, and the third simultaneous distinct miss yields `busy`. A subsequent call can acquire each released reservation.
- [ ] Failure and invalid or timed-out model output leave no partial history or card. A sink failure after commit leaves consistent persisted data.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*LookupServiceTest')
```

## Branch name

`task/T-007-lookup-service`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-007: resolve cached lookups and bound generation`.

## Architect note (from T-006 review)

Recheck the same monotonic deadline before persisting, including when a provider returns a late success. Interruption surfaces across the provider port as `ProviderFailure.Timeout`.

## Architect note (from T-005 review)

Recheck storage after acquiring the generation slot and before calling the provider; use the card returned by the store as the canonical winner.
