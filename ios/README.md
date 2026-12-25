# PhraseMatch iOS

The iPhone client: a SwiftUI app target that links the shared client core from
the macOS SwiftPM package, plus headless build and test commands that need no
Xcode GUI and no Apple developer account.

The app is a `NavigationStack` around the lookup screen: type or paste a phrase,
submit it explicitly, follow progress or cancel, and read the card. The editor
is not connected yet; later GH-57 tickets add the remaining screens. The
embedded `PhraseMatchShare` extension looks up text shared from another app
inside the share sheet. The project also carries the shared scheme, the core
dependency, the fixture reference and the repeatable simulator commands.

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
| `PhraseMatch.xcodeproj` | The project: targets `PhraseMatch` (app), `PhraseMatchShare` (app extension, embedded in the app), `PhraseMatchTests` (unit, hosted by the app) and `PhraseMatchUITests` (XCUITest). Bundle ids `dev.phrasematch.ios` (app) and `dev.phrasematch.ios.share` (extension), deployment target iOS 17, Swift 6. |
| `PhraseMatch.xcodeproj/xcshareddata/xcschemes/PhraseMatch.xcscheme` | The shared `PhraseMatch` scheme, committed with **both** test targets enabled so `all` runs both. |
| `PhraseMatch/App/` | App scene and `RootView`; `RootView` owns the `NavigationStack`. |
| `Shared/` | Compiled into the app **and** into the Share extension: `Configuration/` (settings, backend session), `Persistence/` (card store, migrations, `DatabaseLocation` and `StorageLocations`), `Lookup/` (coordinator, screen state, phrase rule) and `Views/` (the phrase field, the result surface, the failure screen). Keep it extension-safe: no `UIApplication`, no window or scene state, no app-only lifecycle code. |
| `PhraseMatchShare/` | The Share extension's own sources: `SharedTextLoader` (the shared text, and the typed refusals for more than one item, for non-text, and for text that will not decode), `ShareViewController` (one run: shared settings and database through the `Shared/` factories, the host's `Done`/`Cancel`, retirement of active work once) and `ShareLookupView` (the app's own field and result surface, with no history, settings or editing). Its `Info.plist` and `PhraseMatchShare.entitlements` are membership exceptions in both targets, so neither build copies the other's file. |
| `PhraseMatchTests/` | Unit tests with swift-testing, matching the macOS test style. |
| `PhraseMatchUITests/` | XCUITest launch smoke test. |
| `scripts/test.sh` | The commands above. |
| `scripts/test-simulator-selection.sh` | Headless regression for `test.sh`'s simulator selection and result bundles. |

`PhraseMatch`, `Shared`, `PhraseMatchShare`, `PhraseMatchTests` and
`PhraseMatchUITests` are Xcode **synchronized source folders**: adding a file to
one of them is enough, no `project.pbxproj` edit and no membership bookkeeping.
`Shared/` belongs to the app and the extension, and `PhraseMatchShare/` belongs
to the extension **and** to the app — see *Two targets, one copy of the sources*
below. Membership exceptions are the one kind of bookkeeping the folders need,
and only for the files a build must read by path instead of compiling:
each of the two targets excludes its own `Info.plist` and its own
`.entitlements` file from its synchronized folders.

**Core reuse.** The app, the Share extension and the unit-test target depend on
the `PhraseMatchCore` product of `../macos` through a local Swift package
reference, so wire models, the SSE parser and the HTTP client are compiled from
the same sources the macOS client uses. Only that product is linked: the package's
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

## Google sign-in client id

The Settings account section (GH-313) signs in with Google over the
`PMGoogleClientID` Info.plist key. The value is an OAuth client **of type iOS**
for this app's bundle id (`dev.phrasematch.ios`); its client id is the audience
the sign-in carries and the id the backend checks the Google ID token against.

The key is empty by default and no client id is committed. With it empty the
account section keeps its sign-in button on screen, disabled, with a
"not configured" note.

The same client id must also be listed in the backend's
`PHRASEMATCH_GOOGLE_CLIENT_IDS` allowlist: the backend refuses any Google
token whose audience is not listed, so a build that sets only the plist key
fails the exchange with a generic error.

No client secret is used: the app is an installed app and signs in with the
authorization-code flow with PKCE (see
`Shared/Configuration/IOSAccountSession.swift`), so nothing secret is baked
into the build.

A Debug build can state a different id per launch with the launch-argument pair
`-PMGoogleClientID <value>` — how the UI tests state a configured or an
unconfigured build; like every launch argument it dies with the process and
never changes the committed key.

## Share extension

`PhraseMatchShare` is an app-extension target embedded in the app: bundle id
`dev.phrasematch.ios.share`, `APPLICATION_EXTENSION_API_ONLY = YES`, and an
`Info.plist` that declares the `com.apple.share-services` point, the principal
class `PhraseMatchShare.ShareViewController`, and an activation rule that takes
a share only when it carries plain text — an attachment conforming to
`public.plain-text`, or the item's own attributed text — so a photo-only or
link-only share never opens it. The same file carries the app's own
`NSAppTransportSecurity` and `NSLocalNetworkUsageDescription`: an extension is a
separate bundle and iOS reads only its own Info.plist, so without them a backend
the app may reach — a loopback backend, or a plain-http `.local` or LAN address
the endpoint policy accepts — would be refused in the sheet.

`./ios/scripts/test.sh build` builds the app and the extension for the selected
simulator with no developer account: no build configuration names a
`DEVELOPMENT_TEAM` or a provisioning profile, and the product is
`PhraseMatch.app/PlugIns/PhraseMatchShare.appex`.

**Inside the sheet.** A run reads the shared settings and the shared database
location through the `Shared/` factories, loads what the host shared with
`SharedTextLoader.load(from:)` — exactly one logical text item, a typed refusal
otherwise — and presents the app's own `PhraseInputView` over the app's own
`LookupResultView`, with the shared text already in the field and editable.
Nothing is submitted until the writer presses Look up, and the submission goes
through the app's own `LookupCoordinator` under the app's own phrase rule, so
progress, cancellation, a provisional preview, a cached card beside an offline
failure and a terminal failure all read exactly as they do in the app. The sheet
holds no history list, no settings and no editing. **Done** ends the request with
`completeRequest(returningItems:)`, **Cancel** ends it with
`cancelRequest(withError:)` and the user-cancelled error, and a lookup still
running is retired once — including when the host app takes the sheet away. Both
acts wait for a completion the run already claimed before telling the host: the
host may end the extension process the moment it is handed the request, which
would lose a card and history row still on their way to the shared database, so
`LookupCoordinator` exposes its unfinished write as `pendingCompletionSave` and
the controller awaits it first. A run with nothing still writing answers the host
in the same turn. A run with no backend configured, with no shared container, or
with a share the loader refused shows its own reason and the same **Done** control
instead of starting a lookup.

**Shared container.** Both processes ask for the App Group
`group.dev.phrasematch.ios` — `PhraseMatch/PhraseMatch.entitlements` and
`PhraseMatchShare/PhraseMatchShare.entitlements` carry nothing else — so the
settings value and `phrasematch.sqlite` the app writes are the ones the extension
reads. The run resolves the group through `StorageLocations` and refuses to look
anything up when it has only a container of its own, rather than building a
private cache the app would never show.

**Two targets, one copy of the sources.** The `PhraseMatchShare/` folder belongs
to the extension target **and** to the app target, so `PhraseMatch.app` — which
hosts `PhraseMatchTests` — carries the extension's sources as well as
`PlugIns/PhraseMatchShare.appex`, and the unit tests install the extension's own
view controller and view tree through `@testable import PhraseMatch`. The
extension's build configurations define `PHRASEMATCH_SHARE_TARGET`, and
`Shared/Configuration/BackendSession.swift` guards its Debug
`fixtureSessionConfiguration()` with `#if DEBUG && !PHRASEMATCH_SHARE_TARGET`
because that seam names `FixtureURLProtocol`, which only the app target compiles.

**Running it on the simulator.**

1. `./ios/scripts/test.sh build`, then install and launch what it built:
   `xcrun simctl install booted ios/.build/DerivedData/Build/Products/Debug-iphonesimulator/PhraseMatch.app`
   and `xcrun simctl launch booted dev.phrasematch.ios`.
2. In the app, open the toolbar's **Settings** action and confirm the endpoint
   the extension will be asked to use. A Debug simulator install defaults to
   `http://127.0.0.1:8080`; a device that has never been configured has no
   endpoint, which is what makes the extension say it is unconfigured.
3. Start that backend so a lookup has something to answer — `./gradlew bootRun`
   in `backend/` binds `127.0.0.1:8080`, and the simulator shares the Mac's
   loopback.
4. In any simulator app that shares selected text, select the text, open the
   share sheet and pick **Phrase Match**. A share sheet lists an extension only
   after its `⋯` / **More…** (or **Edit Actions…**) reveals it; pinning it there
   keeps it on the first row afterwards.
5. The sheet shows the phrase in the field, editable. Press **Look up**, follow
   the progress, the preview or the card, then press **Done** to hand the sheet
   back — a completed lookup lands in the same device-history store the app
   reads, in the same file and under the same backend scope as one the app ran
   itself. **Cancel** goes back the same way, and a lookup it retires stores
   nothing: only a completed lookup writes, and the row it earned is kept.

**What the automated run covers.** `./ios/scripts/test.sh unit` runs the
extension's suites inside the app process: the loader's accept and refuse cases,
the screen the extension presents, and `ShareViewController` driven with recorded
host acts and a per-run fixture transport that replays `contract/fixtures/wire`
frames behind gates, so delayed generation, a terminal failure, a host dismissal
mid-generation and a Done mid-generation are each exercised deterministically,
and no two runs share fixture state. Done and Cancel are also driven with the
run's own completion write held behind a store gate, so the host act is shown to
land after the write rather than underneath it. The declaration test reads the
embedded `.appex` and parses its activation rule as an `NSPredicate`, evaluating
it against share-shaped items, because the host reads that rule before the
extension starts. One test proves the container is really
shared: it runs the extension's lookup against one container, then opens that
same container with a store instance of the app's own and reads back the history
row and the card the extension completed. The share sheet itself is host-driven
UI and is exercised by hand, as above.

**Pending on a physical device (GH-70 AC13).** Running the extension on a device
needs a development team and profiles that carry the App Group for both bundle
ids, which this project does not have yet. Once it is enrolled, repeat the steps
above on that device and confirm the two processes really do share one container:
the history row and the card a lookup completed in the sheet are the ones the
app's own store reads back, and that card opens with no connection.

## Accessibility

The baseline (GH-72): every interactive control carries a localized accessible
name, the card's target headings and the comparison's section headings carry
the header trait, a variant is announced with its language, one-based rank and
phrase together, every interactive control's tappable area is at least
44 × 44 points — each button carries its 44 pt frame and content shape inside
the Button's label, a tap anywhere in a text field's 44 pt-tall area focuses
it, and the segmented pickers and the settings address field are system
controls the app itself sizes to at least 44 pt
(`PhraseMatch/Features/HitTargetControls.swift`) — the loading,
provisional, offline, failure and conflict states are told apart by text as
well as colour, the surfaces scroll at the largest accessibility text size,
and every colour is a semantic system colour. The automated checks for these
live in `PhraseMatchTests/AccessibilityBaselineTests.swift` and in
`BootstrapUITests`: one UI test measures the rendered frames of the lookup
submit, the settings address field and Save, and both segmented pickers at the
default text size,
and the accessibility-size launch, which runs at
`UICTContentSizeCategoryAccessibilityXXXL`, reaches the lookup field and the
primary action and scrolls the settings form to its Save.

### Manual VoiceOver checklist

Work through this on a device or simulator with VoiceOver, in **both**
languages (the device language drives the wording; the catalog carries English
and Russian):

1. **Lookup** — VoiceOver names the phrase field ("Russian phrase") and the
   Look up button; submitting announces progress; a provisional result is
   announced as "Preliminary result"; the completed card reads source, meaning,
   the German section, its variants — each announced as, for example, "German,
   variant 1, die Daumenschrauben anziehen" — then warnings, usage notes and
   origin, in that order.
2. **History** — the scope picker, each row (phrase and time), Load more and
   Retry are named; the cached/offline caption is announced.
3. **Editor** — every field is named by its caption; the conflict banner says
   "This card has changed" and the comparison names the draft ("Your draft —
   kept as edited") and the persisted card ("Current saved values (revision
   N) — read-only") as separate sections.
4. **State announcements without colour** — mute the screen or switch to
   grayscale and confirm progress, provisional, offline, failure and conflict
   remain tellable from what VoiceOver says.
5. **Share extension** — open the sheet from another app: Cancel, Done, the
   field and Look up are named, and a failed or provisional lookup announces
   its state inside the sheet.
6. **Largest accessibility text size** — Settings → Accessibility → Display &
   Text Size → Larger Text → the largest category (or the UI test's launch):
   every field and action is reachable by scrolling.
7. **Light, dark and increased contrast** — flip the appearance in
   Settings → Display & Brightness and confirm text and controls stay readable
   in both; check increased contrast in Settings → Accessibility → Display &
   Text Size.

### Checks performed

None of the automated checks has been run in a simulator since the segmented
pickers, the settings address field, the editor fields and the origin menu were
resized; that change was only compiled. The measured 44 pt result is whatever
the `CI / iOS` job reports for the current commit.

### Checks awaiting a suitable device or host

- Tap just above and below the text in the settings address field and in an
  editor field, and confirm the field takes focus.
- Items 1–5 and 7 above need VoiceOver and a human ear or eye; no headless run
  replaces them. The announced *wording* is pinned by the unit tests; the
  announcement *order* and the announcements' intelligibility are this
  checklist's.
- The Russian wording on a device set to Russian (item 1–5 in Russian) needs a
  Russian-language device or simulator language change; the compiled catalog
  carries both languages and the unit tests read both tables, but only a
  Russian device displays them.
- The Share extension's VoiceOver behaviour inside the real share sheet
  (item 5) needs the extension installed — on a simulator per the steps above,
  or on a physical device once GH-70's provisioning exists.
