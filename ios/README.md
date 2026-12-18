# PhraseMatch iOS

The iPhone client: a SwiftUI app target that links the shared client core from
the macOS SwiftPM package, plus headless build and test commands that need no
Xcode GUI and no Apple developer account.

Placeholder scope (GH-57.2): the app is a `NavigationStack` with one editable
field identified by `lookup.input`. Nothing performs a lookup yet; later GH-57
tickets fill in the screens. What this ticket does establish is everything
around it: the project, the shared scheme, the core dependency, the fixture
reference and the repeatable simulator commands.

## Prerequisites

- **Full Xcode**, license accepted, selected for the run — either the system
  selection (`xcode-select -p`) or `DEVELOPER_DIR`. Command Line Tools alone are
  not enough: `xcodebuild` and the iOS simulator runtimes only exist in a full
  Xcode install. The script stops with that diagnostic instead of a
  cryptic build failure.
- **One available iPhone simulator** on an installed iOS runtime at or above the
  project's deployment target (iOS 17). Download one in Xcode (Settings →
  Platforms → iOS) or `xcrun simctl create`.
- **No Apple development team.** Simulator builds and tests run without
  signing, so a clean checkout works for anyone with Xcode installed.
- **No third-party dependencies.** The only package dependency is the local
  `../macos` package; nothing is fetched from the network. `python3` — which
  ships with Xcode and the Command Line Tools — decodes the `simctl` JSON in
  `scripts/test.sh`.

**Which Xcode.** The project keeps to iOS 17 and Swift 6 (`SWIFT_VERSION = 6.0`
in every build configuration, `.iOS(.v17)` in the package manifest,
`IPHONEOS_DEPLOYMENT_TARGET = 17.0`), and nothing in it asks for a newer
compiler or a newer project format. That is deliberate: GH-57.15's CI job should
run on the pinned `/Applications/Xcode_26.2.app/Contents/Developer` that GH-55's
macOS job already uses. Only Xcode 27.2 is installed on this Mac, so every
command below was verified there; `DEVELOPER_DIR` is how you pick a different
install.

## Commands

Run any of these from the repository root or from anywhere else — the script
resolves its own location:

| Command | What it does |
| --- | --- |
| `./ios/scripts/test.sh build` | `xcodebuild build` for the selected simulator. |
| `./ios/scripts/test.sh unit` | `xcodebuild test -only-testing:PhraseMatchTests`. |
| `./ios/scripts/test.sh ui` | `xcodebuild test -only-testing:PhraseMatchUITests`. |
| `./ios/scripts/test.sh all` | `xcodebuild test` for the scheme, i.e. both test targets; fails if either fails. |
| `./ios/scripts/test-simulator-selection.sh` | Headless regression of the selection logic below: fixture `simctl` JSON plus stubbed `xcrun`/`xcodebuild`, no simulator needed. |

Every mode uses the same invocation shape:

```
xcodebuild -project ios/PhraseMatch.xcodeproj -scheme PhraseMatch \
  -configuration Debug \
  -destination 'platform=iOS Simulator,id=<UDID>' \
  -derivedDataPath ios/.build/DerivedData \
  -resultBundlePath ios/.build/TestResults/<mode>.xcresult \
  [test flags]
```

Unknown modes, a missing compatible simulator and an unusable `SIMULATOR_UDID`
all exit nonzero **before** `xcodebuild` runs, with a message naming the
destination or the flag to fix. An `xcodebuild` failure propagates as the
script's exit status.

## Simulator selection

Without `SIMULATOR_UDID` the script decodes the JSON from
`xcrun simctl list devices available --json` (with `python3`, so indentation and
key order never matter) and picks the available iPhone on the newest installed
iOS runtime that meets the deployment target — version numbers are compared
part by part, so a patch release like iOS 26.2.1 beats 26.2 and 26.10 beats
26.2 — breaking ties by device name, then UDID, for a stable choice; on
Maxim's Mac that is `iPhone 17` on iOS 27.2. It prints the device it chose, for
example `Using simulator: iPhone 17 (<UDID>)`, so a failure can be reproduced
exactly. The parser and the ordering are pinned by
`./ios/scripts/test-simulator-selection.sh`, which needs no simulator: it drives
`test.sh` with pretty, compact and reordered fixture JSON and a recording
`xcodebuild` stub.

`SIMULATOR_UDID=<UDID>` overrides the choice, and is compared to the eligible
UDIDs by **exact string equality** — never as a pattern, so `.*` matches only a
device whose UDID is literally `.*`, and never line by line, so a multiline
value must itself be exactly one eligible UDID — against the same device list
before `xcodebuild` is invoked: an unavailable device, a deleted device, a
non-iPhone device or an iPhone on an older runtime all fail fast with the
destination they would have produced plus the UDIDs that would work. Unset the
variable to go back to automatic selection.

`DEVELOPER_DIR` is respected, never overwritten: export it to pick a specific
Xcode (the CI job in GH-57.15 pins one the same way).

## Where results land

- `ios/.build/DerivedData` — the build's derived data.
- `ios/.build/TestResults/<mode>.xcresult` — one result bundle per mode
  (`build`, `unit`, `ui`, `all`; `build.xcresult` holds the build results),
  deleted and rewritten on each run because `xcodebuild` refuses an existing
  `-resultBundlePath`. Rerunning a mode therefore works with no manual cleanup.

Summarize a run with
`xcrun xcresulttool get test-results summary --path ios/.build/TestResults/unit.xcresult`.

Both `.build` and Xcode's per-user state (`xcuserdata`, local
`*.mobileprovision` / `*.provisionprofile` files at any depth under `ios/`) are
Git-ignored, so a checkout never carries build output.

## Layout and wiring

| Path | Role |
| --- | --- |
| `PhraseMatch.xcodeproj` | The project: targets `PhraseMatch` (app), `PhraseMatchTests` (unit, hosted by the app) and `PhraseMatchUITests` (XCUITest). Bundle id `dev.phrasematch.ios`, deployment target iOS 17, Swift 6. |
| `PhraseMatch.xcodeproj/xcshareddata/xcschemes/PhraseMatch.xcscheme` | The shared `PhraseMatch` scheme, committed with **both** test targets enabled so `all` runs both. |
| `PhraseMatch/App/` | App scene and `RootView`; `RootView` owns the `NavigationStack`. |
| `Shared/` | Compiled into the app today and into the future Share extension target. Keep it extension-safe: no `UIApplication`, no window or scene state, no app-only lifecycle code. It is empty right now (the `.gitkeep` only keeps the folder in Git). |
| `PhraseMatchTests/` | Unit tests with swift-testing, matching the macOS test style. |
| `PhraseMatchUITests/` | XCUITest launch smoke test. |
| `scripts/test.sh` | The commands above. |
| `scripts/test-simulator-selection.sh` | Headless regression for `test.sh`'s simulator selection and result bundles. |

`PhraseMatch`, `Shared`, `PhraseMatchTests` and `PhraseMatchUITests` are Xcode
**synchronized source folders**: adding a file to one of them is enough, no
`project.pbxproj` edit and no membership bookkeeping. Nothing had to be
excluded from a folder yet, so the project carries no membership exceptions;
add one when a future file genuinely needs it.

**Core reuse.** The app and the unit-test target depend on the
`PhraseMatchCore` product of `../macos` through a local Swift package reference,
so wire models, the SSE parser and the HTTP client are compiled from the same
sources the macOS client uses. Only that product is linked: the package's
`PhraseMatchApp` executable and its AppKit views stay outside the iOS
dependency graph (the manifest lists `.iOS(.v17)` beside `.macOS(.v14)` for
exactly this reason). The macOS commands keep working unchanged:
`swift build --package-path macos` and `swift test --package-path macos`.

**Fixtures.** `contract/fixtures` is a folder reference in the project, added to
the unit-test target's resources. Later tests read the original repository
fixtures straight out of the test bundle —
`Bundle(for:).resourceURL` plus `fixtures/wire/generated.sse`,
`fixtures/seed/…` — with no copies to keep in sync. One test asserts the folder
really is in the bundle.
