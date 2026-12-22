import Foundation
import PhraseMatchCore
import SwiftUI
import Testing

@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - Fakes

/// A `LookupClient` whose stream the test drives frame by frame, the same seam
/// `LookupCoordinatorTests` uses: every `lookup(phrase:)` call registers its
/// continuation, so "nothing started" is a count of zero and a delivery is a
/// step the test performs.
private final class GatedLookupClient: LookupClient, @unchecked Sendable {
    private let lock = NSLock()
    private var continuations: [AsyncThrowingStream<ServerEvent, any Error>.Continuation] = []

    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            self.lock.lock()
            self.continuations.append(continuation)
            self.lock.unlock()
        }
    }

    var streamCount: Int {
        lock.lock(); defer { lock.unlock() }
        return continuations.count
    }

    func yield(_ event: ServerEvent, toStream index: Int = 0) {
        continuation(at: index)?.yield(event)
    }

    private func continuation(
        at index: Int
    ) -> AsyncThrowingStream<ServerEvent, any Error>.Continuation? {
        lock.lock(); defer { lock.unlock() }
        guard continuations.indices.contains(index) else { return nil }
        return continuations[index]
    }
}

/// The store half of the seam, minimal: snapshots the test seeds, nothing else.
/// The coordinator-driven tests below assert what the *screen* renders and what
/// state the coordinator reaches, not what the store was asked for — those
/// counts belong to `LookupCoordinatorTests`.
private final class TestCardStore: CardStore, @unchecked Sendable {
    private let lock = NSLock()
    private var snapshots: [String: CardEnvelope] = [:]

    func seed(phrase: String, card: CardEnvelope) {
        lock.lock(); defer { lock.unlock() }
        snapshots[PhraseKey.normalize(phrase)] = card
    }

    func card(id: UUID) async throws -> CardEnvelope? { snapshot(withID: id) }

    func card(phrase: String) async throws -> CardEnvelope? { snapshot(forPhrase: phrase) }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {}

    func upsert(_ card: CardEnvelope) async throws {}

    func deviceHistory() async throws -> [DeviceHistoryEntry] { [] }

    func mergeServerHistory(_ page: HistoryPage) async throws {}

    func serverHistory() async throws -> [HistoryItem] { [] }

    // The locking sits in synchronous helpers, because `NSLock` is unavailable
    // in asynchronous contexts.
    private func snapshot(withID id: UUID) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return snapshots.values.first { $0.id == id }
    }

    private func snapshot(forPhrase phrase: String) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return snapshots[PhraseKey.normalize(phrase)]
    }
}

// MARK: - Fixtures

/// A card unmistakably its own: the id, revision and wording make "which card
/// is on screen" a comparison, never a guess.
private func card(id: UUID = UUID(uuidString: "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")!,
                  revision: Int = 1,
                  meaning: String = "Eine zwischengeschaltete Bedeutung.") -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: revision,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
        provenance: CardProvenance(origin: .seed),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "Aus einer Fliege einen Elefanten machen.",
                                                  register: "neutral",
                                                  closenessNote: "Eine close note.",
                                                  example: "Ein Beispielsatz.")],
                           warnings: []),
            ],
            usageNotes: [],
            origin: CardOrigin(status: "imagery", note: "Ein Herkunftshinweis.")))
}

private func previewEvent() -> PreviewEvent {
    PreviewEvent(meaning: "Eine vorläufige Bedeutung.",
                 language: "de",
                 variant: CardVariant(phrase: "Vorläufige Variante.",
                                      register: "neutral",
                                      closenessNote: "Vorläufig.",
                                      example: "Ein vorläufiger Satz."))
}

private func completeEvent(card: CardEnvelope = card()) -> CompleteEvent {
    CompleteEvent(card: card, servedFrom: .stored)
}

private func screenState(_ lookup: LookupState,
                         cachedCard: CardEnvelope? = nil,
                         failure: MobileFailure? = nil,
                         isRefreshing: Bool = false) -> LookupScreenState {
    LookupScreenState(lookup: lookup, cachedCard: cachedCard,
                      failure: failure, isRefreshing: isRefreshing)
}

/// The delivery-state predicates the tests read, each written so the pattern
/// match stays inside a boolean the `#expect` can take.
private func isIdle(_ state: LookupScreenState) -> Bool {
    if case .idle = state.lookup { return true }
    return false
}

private func isSubmitting(_ state: LookupScreenState) -> Bool {
    if case .submitting = state.lookup { return true }
    return false
}

private func isComplete(_ state: LookupScreenState) -> Bool {
    if case .complete = state.lookup { return true }
    return false
}

// MARK: - Reflection helpers

/// Every `String` reachable at any depth through the view's reflected body.
///
/// `String(describing:)` shows a view tree's *types* and the text it holds, but
/// an accessibility identifier is stored one level deeper — inside the
/// `AccessibilityAttachment` a modifier boxes — where describing prints only
/// the box's type name. Walking the `Mirror` tree of the built body instead
/// reaches the strings the identifiers and labels actually are. The budget
/// bounds the walk of a tree as large as a rendered card, and the depth cap
/// keeps a pathological nesting from growing the stack.
private func collectedStrings(in view: some View) -> Set<String> {
    var result = Set<String>()
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        if let string = value as? String {
            result.insert(string)
            return
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// Every value of type `T` reachable at any depth through reflection.
///
/// A nested custom view is opaque to its parent's describing output — only its
/// stored properties are reflected — so the tests read the composition through
/// the nodes it actually holds: a `FailureView` node's stored `failure` and
/// `onRetry` *are* the retry-gating decision `LookupResultView` made, and a
/// `LookupView` node inside the root is the lookup screen's presence.
private func descendants<T>(ofType type: T.Type, in view: some View) -> [T] {
    var result: [T] = []
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200, result.count < 64 else { return }
        budget -= 1
        if let match = value as? T {
            result.append(match)
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(view.body, depth: 0)
    return result
}

/// Whether any collected string holds `fragment`. Set membership is exact, and
/// the sentences the views show are longer than the fragments the tests name.
private func hasText(_ strings: Set<String>, _ fragment: String) -> Bool {
    strings.contains { $0.contains(fragment) }
}

/// The describing output of a reflected view tree, with the escapes reflection
/// puts inside string literals resolved back — for the checks that read text
/// out of the type-and-storage names describing prints.
private func rendered(_ view: some View) -> String {
    String(describing: view.body)
        .replacingOccurrences(of: "\\'", with: "'")
        .replacingOccurrences(of: "\\\"", with: "\"")
}

// MARK: - Async helpers

/// Run the main actor until `condition` holds, by yielding rather than sleeping
/// a fixed time — the same pattern `LookupCoordinatorTests` uses, because every
/// asynchronous step here is main-actor work the test itself queued.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 400,
                       _ condition: @MainActor @escaping () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what)")
}

/// Let everything already queued on the main actor run.
@MainActor
private func settle(rounds: Int = 24) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// A unique, empty defaults suite and container for one `AppModel`.
@MainActor
private func makeStorageLocations(tag: String = UUID().uuidString) -> StorageLocations {
    let name = "LookupViewTests.\(tag)"
    let defaults = UserDefaults(suiteName: name)!
    defaults.removePersistentDomain(forName: name)
    let container = FileManager.default.temporaryDirectory
        .appending(path: "LookupViewTests-\(tag)", directoryHint: .isDirectory)
    return StorageLocations(defaults: defaults, containerURL: container,
                            isSharedAcrossProcesses: false)
}

// MARK: - The suite

/// The assembled lookup experience: the input screen, the result surface's
/// switch over `LookupScreenState`, the failure and retry rules, the coordinator
/// lifecycle `RootView` owns, and the stability of the specified identifiers
/// across the target-language visibility.
///
/// The delivery states are driven through a real `LookupCoordinator` over a
/// gated client where the behaviour is about the coordinator (submission,
/// cancellation, a stored hit); the static rendering rules are checked through
/// the reflected view trees, reading the strings a Mirror walk reaches and the
/// nodes a composed screen holds.
@MainActor
@Suite("LookupView")
struct LookupViewTests {

    // MARK: - The input screen

    /// The input view's own body: the editable field and the visible submit
    /// button carry their identifiers, the button is visibly labelled, and the
    /// field's submit label is the search key — the keyboard half of AC3's one
    /// submission path.
    @Test("The input view carries the field, the submit button and the search label")
    func inputViewCarriesTheFieldAndSubmitIdentifiers() {
        let input = PhraseInputView(phrase: .constant("")) {}
        let strings = collectedStrings(in: input)
        #expect(strings.contains("lookup.input"), "the field must be identified")
        #expect(strings.contains("lookup.submit"), "the submit button must be identified")
        #expect(strings.contains("Look up"), "the submit control must be visibly labelled")
        #expect(strings.contains("Russian phrase"), "the field must carry its placeholder")
        // The submit label is a modifier value, so it is read out of the
        // describing output rather than the string walk.
        #expect(rendered(input).contains("search"),
                "the field must use submitLabel(.search)")
    }

    /// AC1's structural half: the idle screen is the input view over an idle
    /// result surface — rendering it starts nothing, the client is never asked
    /// for a stream, and no working control (Cancel) is on screen.
    @Test("The idle lookup screen composes the input and starts nothing")
    func idleScreenComposesTheInputAndStartsNothing() async throws {
        let client = GatedLookupClient()
        let coordinator = LookupCoordinator(client: client, store: TestCardStore())
        let screen = LookupView(coordinator: coordinator, targets: .both, onEdit: { _ in })

        #expect(!descendants(ofType: PhraseInputView.self, in: screen).isEmpty,
                "the screen must compose the phrase input")
        let strings = collectedStrings(in: screen)
        #expect(!strings.contains("Cancel"), "an idle screen has nothing to cancel")
        #expect(!strings.contains("Try again"), "an idle screen has no failure to retry")
        #expect(client.streamCount == 0, "rendering the screen must not start a lookup")
    }

    // MARK: - AC4: cancellation

    /// AC4, end to end through the coordinator: while a submission is in
    /// flight — and while a provisional result streams — the screen exposes the
    /// Cancel control, and cancelling retires the request: the control goes
    /// away, the display ends at idle, and the stream's late frames land
    /// nowhere.
    @Test("An active lookup exposes Cancel and cancelling retires it")
    func activeLookupExposesCancelAndCancellingRetiresIt() async throws {
        let client = GatedLookupClient()
        let store = TestCardStore()
        let coordinator = LookupCoordinator(client: client, store: store)
        coordinator.submit(phrase: "делать из мухи слона")

        try await waitUntil("the client to be asked for a stream") { client.streamCount > 0 }
        try await waitUntil("the submission to report progress") {
            isSubmitting(coordinator.state)
        }

        let working = collectedStrings(in: LookupView(coordinator: coordinator,
                                                      targets: .both, onEdit: { _ in }))
        #expect(working.contains("lookup.cancel"), "an in-flight lookup must expose Cancel")
        #expect(working.contains("Cancel"), "the cancel control must be visibly labelled")

        // A provisional result is still active work.
        client.yield(.preview(previewEvent()))
        try await waitUntil("the preview to land") {
            if case .provisional = coordinator.state.lookup { return true }
            return false
        }
        let provisional = collectedStrings(in: LookupView(coordinator: coordinator,
                                                          targets: .both, onEdit: { _ in }))
        #expect(provisional.contains("lookup.cancel"),
                "a provisional result must expose Cancel")

        // Cancel — the same call the control makes — ends the active display.
        coordinator.cancel()
        #expect(isIdle(coordinator.state),
                "cancelling an in-flight lookup ends it at idle")

        let cancelled = collectedStrings(in: LookupView(coordinator: coordinator,
                                                        targets: .both, onEdit: { _ in }))
        #expect(!cancelled.contains("lookup.cancel"),
                "a cancelled lookup has nothing to cancel")

        // The retired request's late frames land nowhere.
        client.yield(.complete(completeEvent()))
        await settle()
        #expect(isIdle(coordinator.state),
                "a retired request must not repaint the screen")
    }

    // MARK: - AC5: a stored hit needs no preview

    /// AC5: a delivery that goes straight to `complete` — a stored hit — ends
    /// at the completed card without passing through a preview, and the
    /// completed state renders the card with no preview beside it.
    @Test("A stored hit displays the complete card without a preview")
    func storedHitShowsCompleteCardWithoutPreview() async throws {
        let client = GatedLookupClient()
        let coordinator = LookupCoordinator(client: client, store: TestCardStore())
        coordinator.submit(phrase: "делать из мухи слона")

        try await waitUntil("the client to be asked for a stream") { client.streamCount > 0 }
        client.yield(.complete(completeEvent()))
        try await waitUntil("the completion to land") {
            if case .complete = coordinator.state.lookup { return true }
            return false
        }
        #expect(isComplete(coordinator.state), "the stored hit ends at the completed card")

        // The rendered completed state: the card, the editor action, and no
        // preview the screen had to wait for.
        let strings = collectedStrings(in: LookupResultView(
            state: coordinator.state, targets: .both,
            onRetry: { }, onEdit: { _ in }))
        #expect(strings.contains("lookup.complete"), "the completed card must be visible")
        #expect(!strings.contains("lookup.preview"), "a stored hit needs no preview")
        #expect(!strings.contains("Cancel"), "a completed lookup has nothing to cancel")
    }

    // MARK: - AC6: the editor belongs to completed cards only

    /// AC6: the `card.edit` control exists for a completed card and for nothing
    /// else — not a provisional preview, not a cached snapshot, not an idle or
    /// working screen.
    @Test("Only a completed card offers the editor action")
    func onlyCompletedCardOffersEditor() {
        let cached = card(id: UUID(uuidString: "BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")!,
                          meaning: "Ein gespeicherter Zwischenspeicher.")

        let complete = collectedStrings(in: LookupResultView(
            state: screenState(.complete(completeEvent())),
            targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(complete.contains("card.edit"),
                "a completed card must offer the editor action")

        let provisional = collectedStrings(in: LookupResultView(
            state: screenState(.provisional(previewEvent())),
            targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(!provisional.contains("card.edit"),
                "a provisional card must not open the editor")

        // An offline-only result: the cached snapshot on an idle screen.
        let offlineOnly = collectedStrings(in: LookupResultView(
            state: screenState(.idle, cachedCard: cached),
            targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(offlineOnly.contains("lookup.cached"), "the cached snapshot must be readable")
        #expect(!offlineOnly.contains("card.edit"),
                "an offline-only result must not open the editor")

        let idle = collectedStrings(in: LookupResultView(
            state: screenState(.idle), targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(!idle.contains("card.edit"), "an idle screen has no card to edit")
    }

    // MARK: - AC7: the cached snapshot stays readable

    /// AC7: the scope's snapshot remains on screen — identified as the saved
    /// copy, its own content readable — while a refresh runs, and after a
    /// failure, beside the delivery's own state.
    @Test("A cached snapshot remains readable during refresh and after failure")
    func cachedSnapshotRemainsReadableDuringRefreshAndAfterFailure() {
        let cached = card(id: UUID(uuidString: "CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")!,
                          meaning: "Ein gespeicherter Zwischenspeicher.")

        let refreshing = collectedStrings(in: LookupResultView(
            state: screenState(.submitting, cachedCard: cached, isRefreshing: true),
            targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(refreshing.contains("lookup.cached"), "the snapshot must stay during a refresh")
        #expect(refreshing.contains("Ein gespeicherter Zwischenspeicher."),
                "the snapshot's own content must stay readable")
        #expect(refreshing.contains("lookup.progress"), "the refresh must still show progress")

        let failed = collectedStrings(in: LookupResultView(
            state: screenState(.failed(LookupFailure(code: "offline", message: "", retryable: true)),
                               cachedCard: cached, failure: .offline),
            targets: .both, onRetry: { }, onEdit: { _ in }))
        #expect(failed.contains("lookup.cached"), "the snapshot must survive a failure")
        #expect(failed.contains("Ein gespeicherter Zwischenspeicher."),
                "the failed refresh must keep the snapshot readable")
    }

    /// A completion does not render the same card twice: the snapshot the
    /// delivery completed *is* the card on screen.
    @Test("A completed card does not duplicate its snapshot beside itself")
    func completedCardDoesNotDuplicateItsSnapshot() {
        let completed = card()
        let strings = collectedStrings(in: LookupResultView(
            state: screenState(.complete(completeEvent(card: completed)), cachedCard: completed),
            targets: .both, onRetry: nil, onEdit: { _ in }))
        #expect(strings.contains("lookup.complete"), "the completed card must be visible")
        #expect(!strings.contains("lookup.cached"),
                "the snapshot the delivery completed must not render a second time")
    }

    // MARK: - AC8: retry only where it is real

    /// AC8: the retry decision is `LookupResultView`'s, made from
    /// `MobileFailure.isRetryable` — the `FailureView` it composes carries the
    /// caller's retry closure only for a retryable failure, and no closure at
    /// all otherwise. The closure a composed view holds *is* the rendered
    /// control's action, so reading the node reads the decision.
    @Test("Retry is absent for non-retryable failures and present for retryable ones")
    func retryFollowsRetryability() {
        // The composed `FailureView` node is reachable through more than one
        // reflection path of the same tree, so the assertions read every copy:
        // they all carry the failure itself, and they all carry — or all drop —
        // the retry closure exactly as `isRetryable` decides.
        let nonRetryable: [MobileFailure] = [.invalidInput, .notConfigured, .invalidResponse]
        for failure in nonRetryable {
            let composed = descendants(ofType: FailureView.self, in: LookupResultView(
                state: screenState(.failed(LookupFailure(code: "x", message: "", retryable: false)),
                                   failure: failure),
                targets: .both, onRetry: { }, onEdit: nil))
            #expect(!composed.isEmpty, "the failure must be presented")
            #expect(composed.allSatisfy { $0.failure == failure },
                    "the failure must be itself")
            #expect(composed.allSatisfy { $0.onRetry == nil },
                    "a non-retryable failure must offer no retry even with a closure on hand")
        }

        let retryable = descendants(ofType: FailureView.self, in: LookupResultView(
            state: screenState(.failed(LookupFailure(code: "timeout", message: "", retryable: true)),
                               failure: .timeout),
            targets: .both, onRetry: { }, onEdit: nil))
        #expect(!retryable.isEmpty)
        #expect(retryable.allSatisfy { $0.onRetry != nil },
                "a retryable failure must offer a retry")
    }

    /// The same decision read off the control itself: the retry button exists
    /// exactly when a retry closure was handed to `FailureView`.
    @Test("The retry control exists exactly when a retry closure exists")
    func retryControlFollowsTheClosure() {
        let withoutRetry = collectedStrings(in: FailureView(failure: .invalidInput, onRetry: nil))
        #expect(!withoutRetry.contains("lookup.retry"),
                "a failure with no retry closure must show no retry")
        #expect(withoutRetry.contains(FailureView.message(for: .invalidInput)),
                "the failure must be explained")

        let withRetry = collectedStrings(in: FailureView(failure: .timeout, onRetry: { }))
        #expect(withRetry.contains("lookup.retry"), "a retryable failure must offer a retry")
        #expect(withRetry.contains("Try again"), "the retry must be visibly labelled")
    }

    // MARK: - Storage failure beside a completed card

    /// A storage failure is a warning beside the card, never instead of it: the
    /// lookup succeeded, the device's copy did not land.
    @Test("A storage failure warns beside the completed card")
    func storageFailureWarnsBesideCompletedCard() {
        let completed = card()
        let screen = LookupResultView(
            state: screenState(.complete(completeEvent(card: completed)), failure: .storage),
            targets: .both, onRetry: { }, onEdit: { _ in })
        let strings = collectedStrings(in: screen)
        #expect(strings.contains("lookup.complete"), "the delivered card must stay on screen")
        #expect(strings.contains(completed.content.meaning), "the card must stay readable")

        let composed = descendants(ofType: FailureView.self, in: screen)
        #expect(composed.first?.failure == .storage,
                "the warning must be the storage failure itself")
        #expect(composed.first?.onRetry != nil,
                "a storage failure is retryable: the save may come off next time")
        #expect(hasText(collectedStrings(in: FailureView(failure: .storage, onRetry: nil)),
                        "could not be saved on this device"),
                "the warning must say the save failed, not the lookup")
    }

    // MARK: - AC11: identifiers are stable across target languages

    /// AC11: every specified identifier is present for every state, under every
    /// target-language visibility — the identifiers are literals the visibility
    /// filter never touches.
    @Test("The specified identifiers are stable across target-language visibilities")
    func identifiersAreStableAcrossVisibilities() {
        let cached = card(id: UUID(uuidString: "DDDDDDDD-DDDD-DDDD-DDDD-DDDDDDDDDDDD")!,
                          meaning: "Ein gespeicherter Zwischenspeicher.")

        for visibility in [TargetVisibility.both, .german, .english] {
            let progress = collectedStrings(in: LookupResultView(
                state: screenState(.submitting), targets: visibility,
                onRetry: nil, onEdit: { _ in }))
            #expect(progress.contains("lookup.progress"), "progress under \(visibility)")

            let preview = collectedStrings(in: LookupResultView(
                state: screenState(.provisional(previewEvent())), targets: visibility,
                onRetry: nil, onEdit: { _ in }))
            #expect(preview.contains("lookup.preview"), "preview under \(visibility)")

            let complete = collectedStrings(in: LookupResultView(
                state: screenState(.complete(completeEvent()), cachedCard: cached),
                targets: visibility, onRetry: nil, onEdit: { _ in }))
            #expect(complete.contains("lookup.complete"), "complete under \(visibility)")
            #expect(complete.contains("card.edit"), "editor under \(visibility)")
            #expect(complete.contains("lookup.cached"), "cached snapshot under \(visibility)")

            let failed = descendants(ofType: FailureView.self, in: LookupResultView(
                state: screenState(.failed(LookupFailure(code: "timeout", message: "",
                                                         retryable: true)),
                                   failure: .timeout),
                targets: visibility, onRetry: { }, onEdit: nil))
            #expect(failed.first?.onRetry != nil, "retry under \(visibility)")
        }

        // The input identifiers are visibility-independent: the input view
        // takes no visibility, and the working screen composes it unchanged.
        let working = collectedStrings(in: LookupView(
            coordinator: LookupCoordinator(client: GatedLookupClient(), store: TestCardStore()),
            targets: .english, onEdit: { _ in }))
        #expect(!descendants(ofType: PhraseInputView.self, in: LookupView(
            coordinator: LookupCoordinator(client: GatedLookupClient(), store: TestCardStore()),
            targets: .english, onEdit: { _ in })).isEmpty,
            "the input is composed under every language setting")
        #expect(!working.contains("Cancel"), "an idle screen under any visibility")
    }

    // MARK: - AC10: the unconfigured installation

    /// AC10: with no session the root shows the unconfigured explanation and
    /// the Settings action, and constructs no fallback backend — no lookup
    /// screen exists to talk to one.
    @Test("The unconfigured root shows the explanation and Settings, with no lookup")
    func unconfiguredRootShowsSettingsAndNoLookup() throws {
        let model = AppModel(storage: makeStorageLocations())
        // A Debug simulator build defaults to the loopback development backend,
        // so the unconfigured state is stated explicitly: a cleared address is
        // the stored shape a device that never had one is in.
        try model.apply(AppSettings(baseURL: nil, targets: .both))
        #expect(model.session == nil, "a cleared address must leave no session")

        let screen = RootView(model: model)
        let strings = collectedStrings(in: screen)
        #expect(strings.contains("unconfigured.message"), "the explanation must be identified")
        #expect(strings.contains("settings.action"), "the Settings action must be identified")
        #expect(strings.contains("No backend configured"), "the explanation must be visible")
        #expect(descendants(ofType: LookupView.self, in: screen).isEmpty,
                "an unconfigured install has no lookup screen")
    }

    /// With a configured backend the same root shows the lookup screen, and
    /// the Settings route stays available beside it.
    @Test("A configured root shows the lookup screen with the Settings route")
    func configuredRootShowsLookupScreen() throws {
        let model = AppModel(storage: makeStorageLocations())
        try model.apply(AppSettings(baseURL: "http://127.0.0.1:1", targets: .both))
        #expect(model.session != nil, "a loopback address must configure a session on a simulator")

        let screen = RootView(model: model)
        let strings = collectedStrings(in: screen)
        #expect(strings.contains("settings.action"), "the Settings route must stay available")
        #expect(!descendants(ofType: LookupView.self, in: screen).isEmpty,
                "a configured install must show the lookup screen")
        // The composed lookup screen is the input view over the session's
        // coordinator: a nested custom view's body is not a stored property of
        // its parent, so the input is read out of the lookup screen node the
        // root holds. Its identifiers are pinned by the input view's own test.
        let lookupScreens = descendants(ofType: LookupView.self, in: screen)
        #expect(!lookupScreens.isEmpty, "a configured install must show the lookup screen")
        #expect(lookupScreens.contains {
            !descendants(ofType: PhraseInputView.self, in: $0).isEmpty
        }, "the lookup screen must compose the phrase input")
    }

    // MARK: - The coordinator lifecycle RootView owns

    /// The same session keeps the same coordinator across a rebuild — which is
    /// what a target-visibility change, the only change that keeps the session,
    /// does to the screen — and a replaced session gets a fresh one.
    @Test("The coordinator survives visibility changes and is rebuilt for a new backend")
    func coordinatorSurvivesVisibilityChangesAndIsRebuiltForNewBackend() throws {
        let model = AppModel(storage: makeStorageLocations())
        try model.apply(AppSettings(baseURL: "http://127.0.0.1:1", targets: .both))
        let sessionA = try #require(model.session)

        let holder = CoordinatorHolder()
        let first = RootView.rebuildCoordinatorIfNeeded(sessionA, in: holder)
        #expect(RootView.rebuildCoordinatorIfNeeded(sessionA, in: holder) === first,
                "the same session must keep its coordinator")

        // A language-visibility change keeps the session — and therefore the
        // coordinator its running lookup belongs to.
        try model.apply(AppSettings(baseURL: "http://127.0.0.1:1", targets: .german))
        let sameSession = try #require(model.session)
        #expect(sameSession === sessionA, "a visibility-only change must keep the session")
        #expect(RootView.rebuildCoordinatorIfNeeded(sameSession, in: holder) === first,
                "a visibility-only change must keep the coordinator")

        // A genuine backend change replaces the session, and the holder keys on
        // that identity: the new backend gets a fresh coordinator.
        try model.apply(AppSettings(baseURL: "http://127.0.0.1:2", targets: .both))
        let sessionB = try #require(model.session)
        #expect(sessionB !== sessionA, "a different address must replace the session")
        #expect(RootView.rebuildCoordinatorIfNeeded(sessionB, in: holder) !== first,
                "a replaced backend must get a fresh coordinator")
    }

    /// Registering the coordinator with the session is what makes replacing
    /// the backend stop its lookup: retiring the session runs the cancellation,
    /// and the retired request's late frames — here an immediate connection
    /// refusal — land nowhere.
    @Test("Retiring the session cancels the registered lookup")
    func retiringTheSessionCancelsTheRegisteredLookup() async throws {
        let model = AppModel(storage: makeStorageLocations())
        try model.apply(AppSettings(baseURL: "http://127.0.0.1:1", targets: .both))
        let session = try #require(model.session)

        let holder = CoordinatorHolder()
        let coordinator = RootView.rebuildCoordinatorIfNeeded(session, in: holder)
        coordinator.submit(phrase: "делать из мухи слона")
        #expect(isSubmitting(coordinator.state),
                "a valid submission starts the lookup synchronously")

        // What `AppModel.apply` does to a replaced backend.
        session.cancel()
        #expect(isIdle(coordinator.state),
                "retiring the session must cancel the registered lookup")

        // The stream to the dead port fails afterwards; the retired identity
        // keeps that failure off the screen.
        await settle()
        #expect(isIdle(coordinator.state),
                "a retired request's late failure must not repaint the screen")
    }
}