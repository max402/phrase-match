# T-010 — Mac global hotkey and panel

## Goal

Open and focus a compact PhraseMatch popup while another editor is active.

## Context

Read [§1–§2](../../plan/poc-plan.md#1-goal-and-exit-criteria) and [§10](../../plan/poc-plan.md#10-risks).

## Exact scope

- Update `macos/Sources/PhraseMatchApp/PhraseMatchApp.swift`. Add `HotkeyRegistration.swift`, `PanelController.swift`, and `RootView.swift` there. Register ⌃⌥⇧P using a single HIToolbox hotkey, unregister on exit, and report registration failure through the status menu.
- Make the status menu's Look up command open the same reusable panel. Activate the app and focus a placeholder phrase field on each show. Dismiss with Escape and let the previous application regain keyboard focus. Add a simple panel visibility policy under `macos/Sources/PhraseMatchCore/` if needed by the tests.
- Add `macos/Tests/PhraseMatchCoreTests/PanelVisibilityTests.swift` or an app test target if testing AppKit policy directly. If needed, update `macos/Package.swift` only to register that test target.

## Out of scope

Keystroke monitoring, clipboard or selection capture, configurable shortcuts, backend access, and result views.

## Acceptance criteria

- [ ] The hotkey opens one focusable panel from TextEdit and one other editor. Type a Cyrillic phrase immediately, dismiss with Escape, then resume writing in the editor.
- [ ] Repeat the test with Maxim's active keyboard layouts. Record the observed shortcut and any permission prompt or conflict.
- [ ] Menu-bar Look up opens the same panel and offers a route when shortcut registration fails. Programmatic tests cover open and dismiss behavior.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift test --package-path macos --filter PanelVisibilityTests
./macos/scripts/build-app.sh
open macos/.build/PhraseMatch.app
```

## Branch name

`task/T-010-macos-hotkey`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-010: open the Mac lookup panel from a global shortcut`.
