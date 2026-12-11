Environment notes from the coordinator:
- Full Xcode is being installed on this Mac and its license is not accepted yet, so plain `swift` may exit with a license error. Run Swift commands with `DEVELOPER_DIR=/Library/Developer/CommandLineTools` exported (e.g. `export DEVELOPER_DIR=/Library/Developer/CommandLineTools` first). CLT has no XCTest: use swift-testing.
- The macOS package already has a workaround for the TestingMacros plugin path in macos/Package.swift; keep it.

This branch is stacked on task/T-002-swiftpm-skeleton (not yet merged; it awaits a manual GUI check). Build on its macos/ package. GUI acceptance steps that need a human (hotkey from TextEdit, keyboard layouts) cannot be done by you: implement them, cover open/dismiss logic with programmatic tests, and list the exact manual checks in your final report.
