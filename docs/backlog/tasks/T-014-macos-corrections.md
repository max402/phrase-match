# T-014 — Mac card corrections

## Goal

Let the writer correct and persist result text from lookup or history.

## Context

Read [§3–§5](../../plan/poc-plan.md#3-card-data-model).

## Exact scope

- Add `macos/Sources/PhraseMatchApp/CardEditorView.swift` and update `RootView.swift` and `ResultCardView.swift` to open it from completed cards. Edit meaning, existing variant fields, usage and warning text, and origin status and note. Keep source and languages read-only. Adding, removing or reordering entries is deferred.
- Add `macos/Sources/PhraseMatchCore/CardEditViewModel.swift` and `macos/Tests/PhraseMatchCoreTests/CardEditViewModelTests.swift`. Submit the full edited content using the current revision via T-011. On stale revision, retain the draft, offer the latest persisted card for review, and require explicit resubmission against that revision.

## Out of scope

Auto-merge, autosave, shared edit review, and changes to source, target language or list structure.

## Acceptance criteria

- [ ] Save returns the new revision. Both the current view and a later lookup of the same key show the saved text. Cancel leaves the persisted card alone.
- [ ] Validation errors and connectivity failures preserve unsaved input. No editor opens for a preview.
- [ ] A stale revision does not replace the stored card. The draft stays visible while the user reloads and reviews the current values.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift build --package-path macos
swift test --package-path macos --filter CardEditViewModelTests
```

## Branch name

`task/T-014-macos-corrections`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-014: edit and save card corrections on macOS`.

## Architect note (from T-011 review)

Preserve the draft when `.conflict(current: nil)` occurs and offer an explicit reload before resubmission.

## Architect note (from T-013 review)

Verify that opening an older history entry after a correction shows the newly saved revision.

Carry the strong ETag from `FetchedCard` into the history editor, or fetch card and ETag together before editing (T-013 note).
