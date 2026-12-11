# T-021 — Browser lookup client

## Goal

Deliver semantic lookup events to the browser as the backend sends them.

## Context

Depends on T-003 and can start now with fixture streams and an injected fetch. [Wire fixtures](../../../contract/fixtures/wire/) · [API contract](../../plan/poc-plan.md#4-api-and-event-contract) · [Request deadline](../../plan/poc-plan.md#6-latency-and-failure-handling)

## Exact scope

- Add `web/lookup-client.mjs` and `web/sse.mjs`. Export `lookup(phrase, {signal, onEvent, fetchImpl})` with browser fetch as the default. POST the fixed Russian → German and English request to the relative `/api/v1/lookups` route. Deliver named events incrementally through `onEvent`.
- Decode UTF-8 incrementally. Support LF, CRLF, arbitrary byte chunks, comments and unknown event names. End the lookup on the first terminal event. Deliver `lookup_error` as a typed terminal event. Reject the returned promise on HTTP or transport errors, with distinct handling for EOF before terminal, abort and timeout. Enforce the twelve-second request deadline through body reads and release the reader on every exit.
- Add `web/lookup-client.test.mjs` and `web/sse.test.mjs` using the shared fixtures and controlled streams.

## Out of scope

Proxy and UI state, models, card/history endpoints, automatic replay and reconnect.

## Acceptance criteria

- [ ] Tests deliver a useful preview while the fake response is still open, even with split Cyrillic bytes and split CRLF boundaries. A stored hit can skip preview.
- [ ] Tests distinguish a typed HTTP error, a terminal stream error, EOF before terminal, and cancellation or timeout. Aborted work stops delivering events and every lookup sends at most one POST.

## How to test

Run from the worktree root with Node 24.

```bash
node --test web/lookup-client.test.mjs web/sse.test.mjs
```

## Branch name

`task/T-021-web-lookup-client`

## Definition of done

- [ ] The listed tests and acceptance checks pass with fixture streams and injected fetch.
- [ ] Commit the task on its branch with message `T-021: consume the lookup stream with browser fetch`.
