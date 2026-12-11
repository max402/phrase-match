Environment notes from the coordinator:
- Full Xcode is being installed on this Mac and its license is not accepted yet, so plain `swift` may exit with a license error. Run Swift commands with `DEVELOPER_DIR=/Library/Developer/CommandLineTools` exported (e.g. `export DEVELOPER_DIR=/Library/Developer/CommandLineTools` first). CLT has no XCTest: use swift-testing.
- The macOS package already has a workaround for the TestingMacros plugin path in macos/Package.swift; keep it.
Keep the macOS build CLT-only (AppKit views, no SwiftUI macros, no Xcode plugin paths). GUI checks that need a human: implement, cover view-model logic with programmatic tests, and list manual checks in your report. Remove helper scripts before committing.
