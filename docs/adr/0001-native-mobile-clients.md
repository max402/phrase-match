# ADR 0001: Native mobile clients for iOS and Android

- **Status:** Accepted
- **Decision date:** 2026-12-12 (approved by Maxim)
- **Deciders:** Maxim (product owner); architecture recorded here for GH-57 and GH-58
- **Consumers:** GH-57 (Epic: iOS app) and GH-58 (Epic: Android app). Ticket #60 (GH-57.1) delivers this ADR together with the shared behavioural test vectors in `contract/fixtures/mobile/` and their contract tests in `contract/tests/mobile-fixtures.test.mjs`. GH-58 implementation tickets depend directly on these artifacts.

## Context

The July architecture direction (issue #4, the private wiki's 2026-07-24 mobile decision) chose Kotlin Multiplatform with Compose Multiplatform: shared Kotlin networking, SSE, cache and state code, with Android shipping first and an iOS skeleton later. That direction predates the current product order — macOS PoC, then web, then mobile — and predates two facts that change the trade-off:

1. The macOS client's logic already exists in Swift as the `PhraseMatchCore` SwiftPM library (`macos/Sources/PhraseMatchCore`: wire models, incremental UTF-8/SSE parsing, the HTTP client, and the lookup and history view models), tested against the shared contract fixtures.
2. The shared wire contract (`contract/`) already couples the platforms at the boundary that matters: JSON Schemas, SSE event fixtures, HTTP statuses and error codes. Both clients can be held to one behaviour without sharing one language.

Maxim approved on 2026-12-12: native SwiftUI for iOS 17 and Kotlin with Jetpack Compose for Android API 26. This ADR records that decision, the boundary each client draws, and the behavioural contract both must implement.

## Decision

Build **two native clients** that share no application code:

| Platform | Stack | Minimum | Client project |
|---|---|---|---|
| iOS (GH-57) | Swift, SwiftUI | iOS 17 | new top-level `ios/` folder (GH-57 decides layout) |
| Android (GH-58) | Kotlin, Jetpack Compose | Android API 26 | new top-level `android/` folder (GH-58 decides layout) |

The two clients are coupled only by:

- **The shared wire contract** — `contract/card.schema.json`, `contract/card-content.schema.json`, `contract/wire-schemas.mjs`, the wire fixtures in `contract/fixtures/wire/`, and the contract tests. Both clients consume the same frames, the same error envelopes, and the same revision semantics.
- **The shared behavioural vectors** — `contract/fixtures/mobile/normalization.json`, `lookup-scenarios.json` and `edit-scenarios.json`, validated by `contract/tests/mobile-fixtures.test.mjs`. Each platform's unit tests run the same vectors against its own implementation, so drift between iOS and Android surfaces as a failing vector, not as a silent product divergence.
- **This ADR** — the common behaviour below is normative for both clients.

### The Apple core reuse boundary

The iOS app **reuses `PhraseMatchCore`** (`macos/Sources/PhraseMatchCore`) as its client core: `WireModels`, `SSEParser`, `PhraseMatchClient`, `LookupViewModel` and `HistoryViewModel` carry over to the SwiftUI app, with platform adaptations only where iOS requires them (no `NSPanel`, no `RegisterEventHotKey`; the share-sheet and text-selection entry points replace the global hotkey; `Info.plist` and ATS settings differ). `PhraseMatchCore` is wire-only Swift: it depends on Foundation and the contract shapes, never on AppKit view code (that lives in `PhraseMatchApp`) and never on backend types. GH-57 tickets decide how the shared core is packaged for iOS (for example, a multiplatform SwiftPM package or a copied/adapted target) without changing what it contains.

### The independent Kotlin client

The Android app is an **independent Kotlin implementation**. It shares no code with the iOS app and no code with the backend, even though both sides are Kotlin: the backend's Gradle modules are not an Android dependency. Its only shared artifacts are `contract/` and this ADR. Kotlin on Android is chosen for platform fit (Jetpack Compose, the platform HTTP/SSE stack, headless JVM unit tests), not for shared-code leverage that no longer exists.

### Excluded from mobile dependencies

**Spring and server persistence types are excluded from mobile dependencies.** Neither client depends on `backend/` code: no Spring types, no Spring MVC/SSE internals, no JDBC/JPA/Flyway types, and no backend domain classes cross the HTTP boundary into a client. The backend's Java/Kotlin domain types (`Normalization.kt`, `RequestValidator.kt`, card and history models) are mirrored on each platform from the wire contract, and the shared normalization vectors pin the mirror. The backend may change its internal persistence and framework choices without a client-visible contract change.

## Alternatives and rationale

### Kotlin Multiplatform with Compose Multiplatform (the July direction) — rejected

- **Reuse already exists, on the Apple side.** `PhraseMatchCore` is proven Swift code tested against the contract fixtures; native iOS reuse captures it directly. KMP would have rewritten it in Kotlin to share with Android, duplicating what the wire contract already shares.
- **Toolchain reality on the owner's Mac.** Full Xcode with iOS simulator runtimes is installed; no Android SDK is installed yet, and GH-58's first ticket must add it. KMP would add a third toolchain dimension (Kotlin/Native, CocoaPods/Xcode integration for the iOS half) on top of both, raising headless-CI cost for a two-platform product.
- **Literal-minded implementation workers.** One language and one idiomatic stack per platform keeps tickets mechanical: an iOS ticket touches Swift/SwiftUI, an Android ticket touches Kotlin/Compose. Cross-language shared modules turn every ticket into a two-platform change.
- **The coupling KMP provides by construction, this ADR provides by contract.** Shared KMP state/networking code prevents iOS/Android drift structurally; here the same guarantee comes from executable vectors both clients must pass. The trade-off is accepted deliberately: drift becomes a test failure to fix, and the contract tests already run on Node 24 in CI for every change to `contract/`.

### Share only data, not behaviour — rejected in favour of executable vectors

Documenting the behaviour in prose alone (this ADR without the JSON vectors) would leave each client free to interpret "provisional", "superseded" or "stale save" differently. The vectors make the interpretation executable: a client that renders a superseded request's late `complete` as a card, or that fires a second automatic `PUT` after a 412, fails its own test run against the same fixtures.

### Continue with the macOS client on iOS (Mac Catalyst) — rejected

Catalyst would reuse `PhraseMatchApp` wholesale but imports the desktop interaction model (panel, hotkey, menu bar) into a phone, and its AppKit-derived UI is the least "native-feeling" option for the GH-57 goal. The reusable part is the core, which the decision above already reuses.

## Common behaviour (normative for both clients)

Both clients implement the behaviour in `docs/plan/poc-plan.md` §§3–5 with the following mobile-specific readings. The shared vectors in `contract/fixtures/mobile/` are executable for the items marked ✔.

1. **Normalization** ✔ — the canonical rule, identical to `backend/.../Normalization.kt` and pinned by `contract/tests/contract.test.mjs`: Unicode NFC, collapse every run of Unicode `White_Space` to one U+0020, trim ASCII spaces, lowercase with the root locale, then NFC again. Punctuation, accents and the Russian е/ё distinction survive; case and incidental whitespace do not. Control characters (category `Cc`, including U+0085 NEL) are a **separate rejection**: `а\nб` normalizes to `а б` yet stays invalid. The length limit counts **Unicode code points**: 160 valid, 161 invalid, measured on the submitted string before normalization. `contract/fixtures/mobile/normalization.json` carries the vectors, including actual 160- and 161-code-point strings with supplementary-plane characters.
2. **Explicit submission** — a lookup starts only on an explicit user action (submit button, or a share-sheet/text-selection submission). Nothing submits while typing, and a failed, cancelled or superseded lookup is never replayed automatically; resubmission is always explicit.
3. **Progress** ✔ — the client state machine is `idle → submitting → (provisional) → complete | failed`; cancellation ends in `idle`. The state names in `lookup-scenarios.json` are exactly these five. Consecutive equal states are collapsed before comparison: a scenario asserts one transition per state change.
4. **Provisional content** ✔ — a `preview` frame renders as provisional content, visibly labelled as not final. `complete` replaces it with the persisted card; `lookup_error` clears it. A client that ignores previews (`omit-preview`) still completes correctly; a client that shows them must clear them on error.
5. **Cancellation** ✔ — the user can cancel a running lookup; the client cancels the request, ignores any late frames for the cancelled `requestId`, and returns to `idle`. Cancellation writes nothing.
6. **Supersession** ✔ — submitting a second lookup while one runs supersedes the first: the client stops observing the retired request at `provisional` and counts **only the writes belonging to the retired request** (zero — the superseding request's completion is not charged to it). If the server continues after disconnect and commits, the completed lookup becomes visible through history on the next sync; a failed send that aborts before persistence leaves no history entry (poc-plan §4).
7. **Failures and retry** ✔ — a terminal `lookup_error` presents its `code` and `message` and honours its `retryable` flag. Two client-classified failures carry **no server envelope**: an interrupted lookup (broken transport or EOF before a terminal event) and an offline miss (no network for a novel lookup). Both end in `failed` with `failureCode: null` and `retryable: true` — the user may explicitly resubmit; nothing retries by itself. ✔ For edits, a **412 never triggers a second automatic PUT** (see below).
8. **Backend-scoped persistence** — everything the device stores (cached cards, device history, in-progress drafts) is scoped by the configured backend base URL. Changing the base URL in settings switches the whole scope; scopes never merge, so a LAN-pilot backend and a future hosted backend cannot leak cards or history into each other's lists.
9. **Revision guards** ✔ — an edit carries the full `CardContent` and an exact strong `If-Match: "<revision>"` with the revision the draft was built from. On 412 the client re-reads the current card once (GET), keeps the draft, and lets the user retry deliberately. The retry is a new explicit PUT; the automatic path is exactly one PUT and at most one re-read GET.
10. **Separate history scopes** — the device history list shows only the active backend's scope (item 8). A history entry records the phrase **as submitted** (display form and case preserved) plus the lookup time, mirroring `lookup_history` server-side; the normalized key is used only for cache lookup, never displayed as the record's phrase.
11. **Read-only offline use** ✔ — previously retrieved cards and history are readable offline as **read-only snapshots**: no editing, no correction, no novel lookup. An offline hit (`offline-cached`, fixture `null`) serves the cached snapshot alongside an offline indication and completes; an offline miss (`offline-empty`, fixture `null`) fails as retryable. The snapshot is separate from live wire delivery — it is the device's own stored copy, and it never mutates the backend.
12. **Full-content corrections** ✔ — a saved correction PUTs the complete `CardContent`, never a partial patch. Source and target-language structure stay fixed; a user edit increments the revision and retains the card's provenance. Edits never replace immutable seed fixtures and never enter a provider request (poc-plan §3, §5).
13. **Target visibility never changes requests or saved content** — the settings' target-language visibility filters **only which targets are displayed**. The `POST /lookups` request always carries `targetLanguages: ["de","en"]` in that order, and a saved card always contains both targets with both variant sets. Hiding English on screen does not drop English from the request, the cache, the correction, or the next display.

### Write counts (item ✔ in 3–7, 11)

`cacheWrites` and `deviceHistoryWrites` count what the device persists for one scenario's request. The invariant, enforced by `validateLookupScenarios`: **a scenario ends in `complete` exactly when it has one cache write and one device-history write**; every other ending (`failed`, `idle`, stopped-at-`provisional`) writes neither. A completed delivery upserts the card snapshot into the device cache (a no-op when the identical snapshot is already stored, as on an offline hit) and appends one device-history entry for the active backend scope.

### Failure codes and retryability

`failureCode` carries the terminal `lookup_error` envelope's `code` when the server delivered one (`unsupported_phrase`, `provider_timeout`, …, from the wire schema's enum), and `null` for the two client-classified failures (interrupted, offline miss) where no envelope exists. `retryable` mirrors the envelope's flag when one exists and the client's own classification otherwise (both client-classified failures are retryable by explicit resubmission). It is `null` for every non-failed ending.

## Lookup scenario vocabulary

`contract/fixtures/mobile/lookup-scenarios.json` defines the deterministic deliveries above. `fixture` is relative to `contract/fixtures/wire/`; offline scenarios have `fixture: null` and their content is the device snapshot (item 11). `stimulus` is one of:

| Stimulus | Delivery |
|---|---|
| `normal` | the fixture stream exactly as stored |
| `omit-preview` | the stream with the `preview` frame dropped; the client must not require it |
| `error-after-preview` | `generated.sse`'s `accepted` and `preview` frames, then the `lookup_error` frame **from `error.sse`** replacing `complete` |
| `eof-after-preview` | `generated.sse` truncated after `preview`: EOF with no terminal event — an interrupted lookup |
| `cancel-after-preview` | the user cancels after `preview`; the client cancels and returns to `idle` |
| `supersede-after-preview` | a second submission supersedes the request; observation of the retired request stops at `provisional` |
| `provider-timeout` | `error.sse` with its `lookup_error` envelope substituted by `{code:"provider_timeout", message:"Provider timed out.", retryable:true}` |
| `offline-cached` | no wire: the device snapshot serves the phrase; ends `complete` |
| `offline-empty` | no wire, no snapshot: ends `failed`, retryable |

## Edit scenario vocabulary

`contract/fixtures/mobile/edit-scenarios.json` fixes the four save behaviours. Field meanings, normative for both clients:

- **`baseRevision`** — the card revision the draft was built from; the value sent as the exact strong `If-Match` precondition.
- **`putStatus`** — the HTTP status `PUT /cards/{id}` returns (poc-plan §4: 200, 400, 404, 412, 428).
- **`currentRevision`** — after a 412, the revision of the card the client's **single automatic re-read** (GET) found; `null` when no re-read happened (a 200) or the re-read failed.
- **`structureMatches`** — whether the draft's structure (source phrase, target languages, variant and warning slots) still matches the card structure the client holds: the re-read card when a re-read succeeded, otherwise the card at `baseRevision` the draft was built from. It is `false` only when a successfully re-read card has diverged from the draft's structure.
- **`draftRetained`** — the user's draft survives the outcome intact. A stale save always keeps the draft (poc-plan §5); a successful save consumes it.
- **`canResubmit`** — eligibility to retry the conflict: `true` only when the client holds a fresh revision (`currentRevision` not `null`) **and** the draft's structure still matches. The retry is an explicit user action against the fresh revision. **A 412 never triggers a second automatic PUT** — the automatic path after a conflict is one re-read GET and nothing else.

The four scenarios:

| Scenario | `putStatus` | `currentRevision` | `structureMatches` | `draftRetained` | `canResubmit` | Meaning |
|---|---|---|---|---|---|---|
| `successful-save` | 200 | `baseRevision + 1` | true | false | false | The draft was saved; the revision advanced; nothing to retry. |
| `stale-save-reread-succeeded` | 412 | newer than base | true | true | true | Someone else saved first; the re-read found the fresh revision and the structure still matches; the user may deliberately resubmit the retained draft against it. |
| `stale-save-reread-failed` | 412 | `null` | true | true | false | The conflict is real but the re-read failed, so no fresh revision is held; the draft is kept and the user cannot resubmit until a re-read succeeds. |
| `stale-save-structure-changed` | 412 | newer than base | false | true | false | The re-read card's structure diverged from the draft; the draft is kept but blind resubmission is not eligible — the user must re-apply the correction to the reloaded card. |

## Runtime configuration and networking

- **HTTPS-first.** The backend base URL is user-configurable in settings (the pilot has no hosted backend yet), and clients treat the base URL as HTTPS-first: production configurations require `https://`.
- **Deadlines.** The streaming lookup response gets a **120-second** deadline — card generation on the owner's local model can take tens of seconds, and the deadline bounds the whole SSE response, not the first frame. Non-streaming JSON calls (health, card GET/PUT, history) get a **15-second** deadline each.
- **Simulator/emulator development HTTP.** Development builds targeting the iOS simulator or the Android emulator may use plain `http://` against the Mac: the iOS App Transport Security exception and the Android cleartext-traffic exception are scoped to development builds and loopback/LAN development hosts only.
- **Android `adb reverse` exception.** An Android development build may reach the Mac's backend over `http://127.0.0.1:<port>` via `adb reverse`, which maps the Mac's loopback into the device. This is a development exception alongside the one above, not a production configuration.
- **Initial physical-device checks over Cloudflare HTTPS.** The first on-device verification (a real phone talking to the Mac) exposes the backend through a Cloudflare HTTPS tunnel, so the device completes a trusted HTTPS session without installing a custom CA certificate.
- **Hosting is planned separately.** Anything beyond "Maxim's Mac only" (decision D2) — the July Oracle Cloud (OCI) deployment path with HTTPS, identity and per-user history — is a separate, later plan and is not part of GH-57 or GH-58.
- **Retention.** Locally cached cards, history entries and drafts are kept **indefinitely until the user clears local data**. There is no TTL, no eviction policy and no size cap in the mobile clients; clearing local data (or uninstalling) removes the scope completely.

## Consequences

- Two native codebases to build, test and CI-run; GH-57 and GH-58 each own one, and their first tickets must make builds and tests headless on this Mac and in GitHub Actions.
- Behavioural drift between iOS and Android is caught by the shared vectors only when both clients run them; the contract tests make the vectors part of every `contract/` change, and each platform's unit-test tickets must wire the same vectors into its own suite.
- `PhraseMatchCore` becomes a shared asset between the macOS app and the iOS app; changes to its wire handling must keep both consumers green.
- The backend remains free to change internals (Spring, persistence, provider adapters) as long as the wire contract and these vectors hold.
- The `contract/` package gains a `fixtures/mobile/` directory and one more test file; existing wire, seed and fake fixtures are unchanged.

## References

- `docs/plan/poc-plan.md` §§3–5 (data model, API and event contract, lookup/persistence/correction)
- `docs/plan/decisions-for-maxim.md` (D2: Maxim's Mac only; client order macOS → web → mobile)
- GH-57 (Epic: iOS app), GH-58 (Epic: Android app), issue #4 (superseded July Android/KMP epic)
- `contract/tests/contract.test.mjs` (normalization reference implementation), `contract/wire-schemas.mjs` (event and envelope shapes)
- `backend/src/main/kotlin/app/phrasematch/domain/Normalization.kt`, `RequestValidator.kt` (the server-side rules the vectors mirror)
- Private wiki `mobile-architecture` page (the July KMP decision this ADR supersedes for the client direction)