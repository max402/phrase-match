# T-011 — Swift HTTP and SSE client

## Goal

Expose a typed API to the Mac views and parse semantic events without waiting for the response to finish.

## Context

Read [§3–§4](../../plan/poc-plan.md#3-card-data-model), [§6](../../plan/poc-plan.md#6-latency-and-failure-handling), and T-003's `contract/fixtures/wire/`.

## Exact scope

- Create `macos/Sources/PhraseMatchCore/WireModels.swift`, `SSEParser.swift`, and `PhraseMatchClient.swift`. Use Foundation `URLSession.bytes(for:delegate:)` for lookup and ordinary JSON methods for card GET, history GET, and card PUT.
- Default to `http://127.0.0.1:8080` with a validated loopback `PHRASEMATCH_BASE_URL` override. Use a twelve-second resource deadline, forward cancellation, send a strong `If-Match`, and expose typed conflict and interrupted-stream errors.
- Create `macos/Tests/PhraseMatchCoreTests/SSEParserTests.swift` and `PhraseMatchClientTests.swift`. Read shared wire fixtures from `contract/fixtures/wire/` using a path derived from the test source location.

## Out of scope

AppKit UI, retries, persistence, and provider-specific logic.

## Acceptance criteria

- [ ] Feed SSE fixtures one byte at a time, including multibyte characters and split CRLF delimiters. Parse useful preview while the stream remains open.
- [ ] Handle SSE comments, unknown events, typed HTTP and SSE errors, and EOF before a terminal event. Cancel superseded work without continuing to deliver events.
- [ ] Tests verify history cursor encoding, ETag handling and PUT precondition, plus response decoding for both targets.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift test --package-path macos --filter 'SSEParserTests|PhraseMatchClientTests'
```

## Branch name

`task/T-011-swift-api-client`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-011: consume the PhraseMatch HTTP and SSE contract in Swift`.

## Architect note (from T-003 review)

Exercise a seed-provenance card through GET and decode UTC timestamps with and without fractional seconds (both SSE completion fixtures carry generated provenance).

Accept UTC timestamps with whole and fractional seconds; preserve history IDs and cursors as decimal strings.
