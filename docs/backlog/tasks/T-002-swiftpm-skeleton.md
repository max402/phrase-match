# T-002 — SwiftPM skeleton

## Goal

Build, test, and package a minimal menu-bar application using the installed Command Line Tools.

## Context

Read [§2 and §7](../../plan/poc-plan.md#2-system-and-components).

## Exact scope

- Create `macos/Package.swift`, `macos/.gitignore`, `macos/Sources/PhraseMatchCore/`, `macos/Sources/PhraseMatchApp/PhraseMatchApp.swift`, and `macos/Tests/PhraseMatchCoreTests/`. Use Swift 6 mode, macOS 14 deployment target, a Core library and an App executable. Add a smoke test for stable app defaults used by the target.
- Create `macos/Info.plist` with a stable bundle identifier and `LSUIElement=true`, and `macos/scripts/build-app.sh` to produce `macos/.build/PhraseMatch.app`. Build and copy the executable with SwiftPM and shell tools, allow repeat builds, and use ad-hoc signing if necessary.
- Use a minimal AppKit startup path with an unobtrusive menu-bar item and Quit action so packaging can be smoke tested on the actual Mac.

## Out of scope

Hotkey, real lookup, external Swift dependencies, full Xcode, and changes outside `macos/`.

## Acceptance criteria

- [ ] `swift build` and `swift test` succeed with Command Line Tools.
- [ ] The assembled bundle has a valid plist and executable and is usable after a repeated build.
- [ ] Opening the bundle presents its menu item and Quit works. Record the observed result.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
swift build --package-path macos
swift test --package-path macos
./macos/scripts/build-app.sh
plutil -lint macos/.build/PhraseMatch.app/Contents/Info.plist
open macos/.build/PhraseMatch.app
```

## Branch name

`task/T-002-swiftpm-skeleton`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-002: scaffold the SwiftPM macOS app`.
