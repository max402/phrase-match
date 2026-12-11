# T-011d — Harden remaining macOS tests

## Goal
Remove the two remaining sources of test nondeterminism flagged in review.

## Exact scope
1. `macos/Tests/PhraseMatchCoreTests/PhraseMatchClientTests.swift`: in `cancellingInFlightJsonRequestIsNotReportedAsTimeout`, replace the immediate `proto.didStop` assertion with the same bounded `waitUntil` used by T-011c.
2. `macos/Tests/PhraseMatchAppTests/CardEditorAppTests.swift`: use direct AppKit action dispatch (send the control's target/action) instead of `performClick` everywhere, and `defer` sheet cleanup on every exit path.

## Out of scope
Production code, other tests.

## How to test
```bash
export DEVELOPER_DIR=/Library/Developer/CommandLineTools
for i in $(seq 1 10); do
  out=$(swift test --package-path macos 2>&1) || { echo "$out"; exit 1; }
  [ "$(echo "$out" | grep -c 'Test run with .* passed')" -eq 2 ] || { echo "$out"; exit 1; }
  echo "run $i ok"
done
```
All 10 full runs must pass and print both completion summaries.

## Branch name
`task/T-011d-test-hardening`

## Definition of done
10 consecutive full runs pass; commit `T-011d: harden cancellation and editor UI tests`.
