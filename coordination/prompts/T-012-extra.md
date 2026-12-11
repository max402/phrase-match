Environment notes from the coordinator:
- Full Xcode is being installed on this Mac and its license is not accepted yet, so plain `swift` may exit with a license error. Run Swift commands with `DEVELOPER_DIR=/Library/Developer/CommandLineTools` exported (e.g. `export DEVELOPER_DIR=/Library/Developer/CommandLineTools` first). CLT has no XCTest: use swift-testing.
- The macOS package already has a workaround for the TestingMacros plugin path in macos/Package.swift; keep it.

This branch is based on local branch integration/mac (main + the approved but not-yet-merged macOS tasks T-002/T-010/T-011). Build on its macos/ package and the contract/ fixtures. Keep the build CLT-only (no SwiftUI macros, no Xcode plugin paths).
GUI acceptance steps that need a human: implement them, cover view-model logic with programmatic tests, and list the exact manual checks in your final report. Remove helper scripts before committing.
