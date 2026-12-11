# T-011b — Swift timestamp precision follow-up

## Goal
Make the Swift client accept every timestamp form the shared contract allows: UTC with uppercase `Z`, whole seconds or 1–9 fractional digits, for both `updatedAt` and `lookedUpAt`.

## Exact scope
- `macos/Sources/PhraseMatchCore/` timestamp decoding used by `PhraseMatchClient` (do not change other behavior).
- Tests in `macos/Tests/PhraseMatchCoreTests/` covering 0, 1, 3, 6 and 9 fractional digits on both fields, and rejecting a 10-digit fraction and a non-`Z` offset.

## Out of scope
Backend, contract, UI.

## How to test
```bash
export DEVELOPER_DIR=/Library/Developer/CommandLineTools
swift test --package-path macos
```

## Branch name
`task/T-011b-swift-timestamps`

## Definition of done
Tests pass; commit `T-011b: accept 0–9 fractional timestamp digits`.
