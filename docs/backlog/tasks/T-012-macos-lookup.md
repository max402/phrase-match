# T-012 — Mac lookup flow and result view

## Goal

Turn the keyboard popup into a working lookup and card surface.

## Context

Read [§1](../../plan/poc-plan.md#1-goal-and-exit-criteria), [§3–§4](../../plan/poc-plan.md#3-card-data-model), and [§6](../../plan/poc-plan.md#6-latency-and-failure-handling).

## Exact scope

- Update `macos/Sources/PhraseMatchApp/RootView.swift` and `PanelController.swift` for a focused phrase field, explicit submit, dismissal and cancellation. Add `ResultCardView.swift` with independently visible German and English sections.
- Add `macos/Sources/PhraseMatchCore/LookupViewModel.swift` using the T-011 client. Model idle, submitting, provisional, complete and error states. Ignore responses superseded by a new submit or panel dismissal.
- Time the first useful display state using a monotonic clock and log one duration per lookup without phrase text. Add `macos/Tests/PhraseMatchCoreTests/LookupViewModelTests.swift` with a gated fake client.

## Out of scope

Card editing, history, target selection, external editor integration beyond the shortcut, and incremental submission while typing.

## Acceptance criteria

- [ ] A submit requests Russian → German and English together. It renders preview meaning and a variant with example, then a completed card with ranked variants, register, notes, warnings and origin.
- [ ] Preview is visibly provisional and a failed lookup clears it. Cancellation or supersession cannot repaint a newer request's state.
- [ ] Tests cover state transitions and useful-result timing. Mac bundle still builds. If T-008 has landed, check both reference cards on the real server; T-016 always repeats that check.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift build --package-path macos
swift test --package-path macos --filter LookupViewModelTests
./macos/scripts/build-app.sh
```

## Branch name

`task/T-012-macos-lookup`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-012: render streamed lookups in the Mac panel`.

## Architect notes (from T-011 review)

Guard UI updates with the active lookup identity as well as cancelling the previous task.

Apply the lookup ID guard to error handling as well as event-driven UI updates.
