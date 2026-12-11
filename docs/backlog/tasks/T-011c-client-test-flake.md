# T-011c — Fix the flaky cancellation test in the Swift client suite

## Goal
`PhraseMatchClientTests/cancellingConflictRefreshIsNotMaskedByConflict` fails about 1 in 4 full `swift test` runs (assertion `proto.didStop`, around line 741). It passes alone. Make it deterministic without weakening what it checks: cancelling the caller during the conflict re-read surfaces cancellation (not the conflict), and the in-flight re-read is stopped.

## Exact scope
- `macos/Tests/PhraseMatchCoreTests/PhraseMatchClientTests.swift` and its test helpers (e.g. `MockURLProtocol`, `waitUntil`).
- `macos/Sources/PhraseMatchCore/` only if the flake reveals a real client bug (for example, cancellation not reaching the URL task); say so in the report if you change it.

## Out of scope
UI, backend, contract, other tests' behavior.

## How to test
```bash
export DEVELOPER_DIR=/Library/Developer/CommandLineTools
for i in $(seq 1 15); do
  out=$(swift test --package-path macos 2>&1) || { echo "$out"; exit 1; }
  [ "$(echo "$out" | grep -c 'Test run with .* passed')" -eq 2 ] || { echo "$out"; exit 1; }
  echo "run $i ok"
done
```
All 15 full runs must pass. Explain the root cause in the report.

## Branch name
`task/T-011c-client-test-flake`

## Definition of done
15 consecutive full runs pass; commit `T-011c: make cancellation re-read test deterministic`.
