# T-008 — Lookup HTTP and semantic SSE

## Goal

Expose the public lookup route and flush structured events over a bounded HTTP stream.

## Context

Read [§2](../../plan/poc-plan.md#2-system-and-components), [§4](../../plan/poc-plan.md#4-api-and-event-contract), and [§6](../../plan/poc-plan.md#6-latency-and-failure-handling).

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/http/LookupController.kt`, SSE framing and error handlers, a bounded MVC async configuration, and a loopback request guard for `/api/v1/**` in the same package.
- Apply strict JSON parsing and the 32 KiB cap to API bodies before decoding, including chunked requests, and reuse the envelope and codes when T-009 adds PUT. Configure stream timeout, four streaming workers and an eight-entry queue. Use a 503 envelope when refusing before the stream.
- Review fixes also own `backend/src/main/kotlin/app/phrasematch/provider/FixtureLookupProvider.kt` (elapsed-time deadline check) with `backend/src/test/kotlin/app/phrasematch/provider/FixtureLookupProviderTest.kt`, and the hard timeout in `backend/src/test/kotlin/app/phrasematch/domain/CardValidationTest.kt`.
- Add `backend/src/test/kotlin/app/phrasematch/http/LookupControllerTest.kt` and `ApiRequestGuardTest.kt`. Cover a real loopback response with a controlled provider or service double that pauses completion until the test observes a full preview.

## Out of scope

Card/history controllers, retained SSE IDs and replay, and provider token forwarding.

## Acceptance criteria

- [ ] Valid POST returns `text/event-stream`, no-cache, complete UTF-8 frames, and exactly one terminal event on an open stream. Preview bytes are readable before completion.
- [ ] Malformed, oversized, unsupported media and disallowed-origin requests fail before starting lookup. Host and Origin checks work for the local browser proxy.
- [ ] A stored result skips preview, typed failures map to `lookup_error`, and disconnects free capacity eventually without partial writes.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*LookupControllerTest' --tests '*ApiRequestGuardTest' --tests '*FixtureLookupProviderTest' --tests '*CardValidationTest')
```

## Branch name

`feat/T-008`, stacked on PR 24's `feat/batch-backend-web` (T-007) until that merges, then rebased onto `main`. The original work was on `task/T-008-lookup-sse`, which also carries a private eval-data commit and must never be pushed. The coordinator rebuilds `feat/T-008` by cherry-picking only the T-008 commits and runs `coordination/bin/check-public-branch.sh feat/T-008` (tip and every commit) before pushing. If PR 24 has not yet absorbed `main` after PR 26, its tip still carries the eval data files, so stack T-008 only on the updated #24 branch (see `coordination/eval/README.md`).

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-008: expose the semantic lookup stream`.

## Architect note (from T-001 review)

Use `kotlin("plugin.spring")` at the pinned Kotlin version where Spring needs subclass proxies (configuration, `@Transactional` services).

## Architect note (from T-004 review)

Use `DomainJson` at the HTTP boundary so strict wire rules apply to requests and responses.

Give the large-exponent revision regression test a hard timeout (T-004 note).

## Architect note (from T-009 review)

Provide one shared pre-decode body limit and Host/Origin guard for all `/api/v1/**` routes; reuse the error envelope and cover card PUT when integrated.

## Architect note (from T-007 review)

Keep `servedFrom=generated` when an insert loses the key conflict (it names the lookup path that ran). `complete.card` and history use the canonical winner the store returns. T-008 and T-017 rely on this.

## Architect note (from T-007 review)

Provider adapters must check deadlines by subtraction (elapsed time), not by comparing absolute `nanoTime` values, so they agree with the service across signed wraparound. `FixtureLookupProvider.kt` still compares absolute values: fix it in T-008 (not later), with a regression that sets the clock near `Long.MAX_VALUE` so the deadline wraps.
