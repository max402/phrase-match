# batch-backend-web — fix architect review of PR 24

## Goal
Address every finding in the architect review of PR 24 (branch feat/batch-backend-web) below, with the regression tests it asks for.

## Exact scope
backend/, web/ and contract/ only.

## How to test
```bash
(cd backend && ./gradlew test)
npm ci --prefix contract && npm --prefix contract test
node --test web/*.test.mjs
```

## Definition of done
All tests pass; commit `batch-backend-web: address architect review of PR 24`.

## Architect review
### Architect review (codex, gpt-6.2-sol)

VERDICT: changes requested

1. **P2 — A generated card can be persisted after cancellation.** The final cancellation check runs before `writeStamp()` and `GeneratedCard` construction. If the deadline expires or the thread is interrupted during that work, the service still calls the store. Prepare the submission first, then recheck cancellation immediately before `insertGeneratedCard`. Add a test whose injected clock advances the monotonic time during `writeStamp()` and assert `provider_timeout` with no card or history write. [LookupService.kt:311](/Users/max/IdeaProjects/phrase-match.worktrees/task-T-007-lookup-service/backend/src/main/kotlin/app/phrasematch/lookup/LookupService.kt:311)
2. **P2 — A delayed timer lets the browser accept a late completion.** I reproduced a successful lookup after a 15 ms deadline by keeping the `accepted` callback busy for 40 ms. The next frame is delivered before the timer can run. Keep the timer for stalled reads and check a monotonic expiry after fetch and body reads and before delivering each frame. Add a regression that expects `TimeoutLookupError`, no `complete` callback, and a released reader. [web/lookup-client.mjs:250](/Users/max/IdeaProjects/phrase-match.worktrees/task-T-003b-shared-wire-schemas/web/lookup-client.mjs:250)
3. **P2 — The browser validates payloads but accepts invalid event sequences.** I reproduced a successful `complete` without `accepted` and a generated lookup that delivered two previews. Track the known-event sequence before invoking `onEvent`. Require exactly one `accepted` before other known events, allow at most one `preview`, and reject a stored completion after a preview. Preserve unknown-event handling and add regressions for the malformed sequences. [web/lookup-client.mjs:289](/Users/max/IdeaProjects/phrase-match.worktrees/task-T-003b-shared-wire-schemas/web/lookup-client.mjs:289)
4. **P3 — The browser accepts successful HTTP responses outside the SSE contract.** The stored fixture resolved with `201 text/plain` because the client only checks `response.ok`. Require status `200` and media type `text/event-stream`, allowing parameters. Reject mismatches with `ProtocolLookupError`, cancel the body, and test that no callbacks fire. [web/lookup-client.mjs:391](/Users/max/IdeaProjects/phrase-match.worktrees/task-T-003b-shared-wire-schemas/web/lookup-client.mjs:391)

I reviewed local PR head `00bf89c` against the ticket specs, PoC plan, and prior architect notes. No matching `docs/architect` note was present. On matching sources, all 69 contract tests and 122 web tests passed. I did not rerun Gradle or verify live GitHub checks.

---
<sub>codex exec via the architect script · run 20261211-221952-codex-51120</sub>
