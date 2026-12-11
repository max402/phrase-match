# T-013 — Mac lookup history

## Goal

Let the writer browse past successful submissions and reopen the current saved card.

## Context

Read [§3](../../plan/poc-plan.md#3-card-data-model) and [§4](../../plan/poc-plan.md#4-api-and-event-contract).

## Exact scope

- Add `macos/Sources/PhraseMatchApp/HistoryView.swift` and update `RootView.swift` with a History entry and a return path to lookup. Use submitted phrase and local display time per row and a Load more action.
- Add `macos/Sources/PhraseMatchCore/HistoryViewModel.swift` and `macos/Tests/PhraseMatchCoreTests/HistoryViewModelTests.swift`. Reuse T-011 card/history calls and T-012 result card view. Refresh the first page when reopening history.

## Out of scope

History search, filtering, deletion, offline cache, and the edit form.

## Acceptance criteria

- [ ] List recent completed submissions newest first, including repeats. Load more uses `nextBefore` and stops on null.
- [ ] Selecting an item fetches its card by ID and shows its current revision. A stale selection cannot overwrite a more recent selection.
- [ ] Empty history and page or card errors show a usable state. Retrying a failed page does not duplicate rows.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift build --package-path macos
swift test --package-path macos --filter HistoryViewModelTests
```

## Branch name

`task/T-013-macos-history`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-013: browse completed lookups on macOS`.

## Architect notes (from T-011 review)

Preserve server order and paginate with the decimal-string `nextBefore` cursor.
