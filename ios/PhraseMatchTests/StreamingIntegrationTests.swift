#if DEBUG
import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - A scripted card backend for the conflict modes

/// One staged card-route answer: a status, headers and a body.
private struct CardReply {
    let status: Int
    let headers: [String: String]
    let body: Data
}

/// The transport the conflict modes run over: a real `URLSession` far end that
/// answers each card request with the next staged ``CardReply`` and records every
/// request it was handed.
///
/// The four edit vectors need a far end that can stage a stale PUT and then make
/// its single automatic re-read succeed, fail, or come back with a diverged
/// structure — outcomes the Debug fixture transport models as one fixed story.
/// Everything between the test and these staged replies stays real:
/// `PhraseMatchClient` builds the requests and runs the 412 re-read itself, so
/// the exchange the vectors describe is checked against the requests on record.
private final class ScriptedCardFeed: URLProtocol {
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var bodies: [Data] = []
    nonisolated(unsafe) static var replies: [CardReply] = []

    static func reset(replies newReplies: [CardReply]) {
        requests = []
        bodies = []
        replies = newReplies
    }

    override class func canInit(with request: URLRequest) -> Bool {
        let scheme = request.url?.scheme
        return scheme == "http" || scheme == "https"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        ScriptedCardFeed.requests.append(request)
        ScriptedCardFeed.bodies.append(Self.bodyData(of: request))
        let reply = ScriptedCardFeed.replies.isEmpty
            ? CardReply(status: 204, headers: [:], body: Data())
            : ScriptedCardFeed.replies.removeFirst()

        let url = request.url ?? URL(string: "https://fixture.invalid")!
        let response = HTTPURLResponse(url: url, statusCode: reply.status,
                                       httpVersion: "HTTP/1.1", headerFields: reply.headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: reply.body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}

    private static func bodyData(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 8192)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { break }
            data.append(contentsOf: buffer[0..<count])
        }
        return data
    }
}

// MARK: - The fixture-transport lease

/// The cooperation between the suites that share the Debug fixture transport's
/// process state (GH-73).
///
/// The installed fixture, both gates, the trace and the served bytes are one set
/// of process globals, and the test runner runs the suites' tests concurrently:
/// a test in one suite can reset the state another test is mid-way through —
/// an install between a release and the drain's next pass closes the gate again,
/// and a cancellation's `stop` line lands in the middle of another test's exact
/// trace. A test in this suite or the offline suite therefore takes this lease
/// for the length of its run; the fixture transport's own suite waits the lease
/// out before it installs, through `FixtureTransportLease.waitUntilFree()`.
///
/// The lease flips only on the main actor, and each side's "wait, then take" is
/// one synchronous step on that actor, so no test can install between another
/// suite's check and its take. Both waits are bounded: a run that never ends is
/// worse than one brief overlap.
@MainActor
enum FixtureTransportLease {
    private static var held = false

    /// Whether a GH-73 test is running on the transport right now.
    static var isHeld: Bool { held }

    /// Wait for the transport to be idle and the lease to be free, then take the
    /// lease. `FixtureURLProtocol.isInstalled` is the other suites' signal that
    /// one of their tests is mid-run; the lease is this suites' own signal.
    static func acquire() async {
        for _ in 0..<15_000 {
            if !held, !FixtureURLProtocol.isInstalled {
                held = true
                return
            }
            try? await Task.sleep(nanoseconds: 2_000_000)
        }
        // The budget ran out — another suite's test is wedged or still going.
        // Take the lease anyway rather than end the run without a result.
        held = true
    }

    /// Give the lease back.
    static func release() { held = false }

    /// Wait for the lease to be free — what the fixture transport's own suite
    /// does before it installs, so its run never starts under a GH-73 test.
    static func waitUntilFree() async {
        var rounds = 0
        while held, rounds < 15_000 {
            try? await Task.sleep(nanoseconds: 2_000_000)
            rounds += 1
        }
    }
}

// MARK: - Shared pieces

/// The card the `generated` fixture completes with: the only card the Debug
/// fixture transport answers for, and the card the revision-and-reopen run saves.
private let fixtureCardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

/// The card the conflict modes open: another id, so a run of one can never read
/// the other's stored state.
private let conflictCardID = UUID(uuidString: "0B1E0000-0000-4000-8000-000000000073")!

/// A real client over the Debug fixture transport. Internal, because the offline
/// suite builds the same composition.
@MainActor
func fixtureClient() throws -> PhraseMatchClient {
    let session = URLSession(configuration: BackendSession.fixtureSessionConfiguration())
    return try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: "https://fixture.invalid",
                                           policy: .mobile,
                                           lookupDeadline: 30,
                                           requestDeadline: 10),
        session: session)
}

/// A real client over a session whose only transport is `ScriptedCardFeed`.
@MainActor
private func scriptedCardClient() throws -> PhraseMatchClient {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedCardFeed.self]
    let session = URLSession(configuration: configuration)
    return try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: "https://fixture.invalid",
                                           policy: .mobile,
                                           lookupDeadline: 30,
                                           requestDeadline: 10),
        session: session)
}

/// The card the conflict modes open, in the shape the editor's own tests use:
/// valid, editable, one German and a countable number of English variants.
private func conflictCard(revision: Int, englishVariantCount: Int = 1,
                          meaning: String = "The stored meaning.") -> CardEnvelope {
    CardEnvelope(
        id: conflictCardID,
        revision: revision,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000 + Double(revision)),
        provenance: CardProvenance(origin: .generated, provider: "fake",
                                   model: "fake-deterministic", promptVersion: "poc-1"),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "German variant 1",
                                                  register: "neutral",
                                                  closenessNote: "German closeness 1",
                                                  example: "German example 1.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: (1...englishVariantCount).map {
                               CardVariant(phrase: "English variant \($0)",
                                           register: "neutral",
                                           closenessNote: "English closeness \($0)",
                                           example: "English example \($0).")
                           },
                           warnings: []),
            ],
            usageNotes: [],
            origin: CardOrigin(status: "imagery", note: "An origin note.")))
}

private func cardJSON(_ card: CardEnvelope) throws -> Data {
    try WireCoding.makeEncoder().encode(card)
}

/// The generated fixture's card, decoded out of the fixture itself.
private func generatedFixtureCard() throws -> CardEnvelope {
    for event in try decodeWireEvents("wire/generated.sse") {
        if case let .complete(complete) = event { return complete.card }
    }
    throw FixtureInstallProblem(reason: "wire/generated.sse carries no complete frame")
}

private struct FixtureInstallProblem: Error, CustomStringConvertible {
    let reason: String
    var description: String { reason }
}

/// The semantic events one wire fixture carries, decoded through the production
/// parser — the same `SSEParser` and `ServerEvent` the client runs.
private func decodeWireEvents(_ relativePath: String) throws -> [ServerEvent] {
    var parser = SSEParser()
    let frames = parser.feed(Array(try FixtureLoader.data(relativePath)))
    parser.finish()
    return try frames.map { try ServerEvent(frame: $0) }
}

/// A private container for one test's database, removed when the test finishes.
private func newScenarioContainer(_ label: String) -> URL {
    let container = FileManager.default.temporaryDirectory
        .appendingPathComponent("streaming-integration-\(label)-\(UUID().uuidString)",
                                isDirectory: true)
    try? FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
    return container
}

/// Run the main actor until `condition` holds, by yielding rather than sleeping a
/// fixed time, and fail the test when the bounded budget runs out.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 2000,
                       _ condition: @MainActor () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what)")
}

/// Let everything already queued on the main actor run, so a callback the harness
/// queued behind the current turn has landed before the test reads what it changed.
@MainActor
private func settle(rounds: Int = 24) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// Thread-safe collection of what one lookup stream produced.
private final class EventCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var events: [ServerEvent] = []
    private var failure: (any Error)?
    private var stopped = false

    func append(_ event: ServerEvent) {
        lock.lock(); events.append(event); lock.unlock()
    }

    func fail(_ error: any Error) {
        lock.lock(); failure = error; stopped = true; lock.unlock()
    }

    func finish() {
        lock.lock(); stopped = true; lock.unlock()
    }

    var all: [ServerEvent] {
        lock.lock(); defer { lock.unlock() }; return events
    }

    var lastFailure: (any Error)? {
        lock.lock(); defer { lock.unlock() }; return failure
    }

    var isStopped: Bool {
        lock.lock(); defer { lock.unlock() }; return stopped
    }
}

/// Consume `stream` in the background, so the test releases the stages in the
/// order it wants rather than the order the bytes happen to arrive in.
@MainActor
private func consume(_ stream: LookupStream) -> (Task<Void, Never>, EventCollector) {
    let events = EventCollector()
    let task = Task {
        do {
            for try await event in stream { events.append(event) }
        } catch {
            events.fail(error)
        }
        events.finish()
    }
    return (task, events)
}

@MainActor
private func stop(_ task: Task<Void, Never>) async {
    task.cancel()
    await task.value
}

// MARK: - The suite

/// The injected fixture session and the real store, exercised together (GH-73):
/// controlled stream chunking and cancellation over the Debug fixture transport,
/// revision and reopen behaviour over a real `SQLiteCardStore`, and the four
/// shared conflict modes through the editor's own test seam over the real client.
///
/// The suite runs serialized: the installed fixture, its gates and its trace are
/// process state, for the reason `FixtureURLProtocolTests` states.
@MainActor
@Suite("StreamingIntegration", .serialized)
struct StreamingIntegrationTests {

    // MARK: Task 2 — controlled chunking through the injected fixture session

    /// The injected fixture session holds each stage until the test releases it,
    /// and a write pause holds a frame even after its gate is open: `accepted`
    /// arrives at once, the preview crosses the armed pause only when the pause
    /// is resumed, the terminal frame only after its own release — and once every
    /// frame has gone, the bytes the transport served are the fixture's own bytes,
    /// compared byte for byte against `FixtureLoader`'s copy.
    @Test("The fixture session chunks the stream at its gates and at an armed write pause")
    func controlledChunkingHoldsEveryStage() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let client = try fixtureClient()
        let (task, events) = consume(client.lookup(phrase: "делать из мухи слона"))
        defer { task.cancel() }

        try await waitUntil("the accepted event") { events.all.count == 1 }
        #expect(FixtureURLProtocol.trace == ["request POST /api/v1/lookups", "respond 200",
                                             "deliver accepted"],
                "the stream must stop after accepted until a gate is released")

        // The preview's gate opens, but an armed write pause holds the frame even
        // so: the drain parks on the pause and nothing crosses it.
        let resume = FixtureURLProtocol.armWritePause(at: .beforeCommit)
        FixtureURLProtocol.releasePreview()
        try await waitUntil("the drain to park on the armed pause") {
            FixtureURLProtocol.trace.contains("pause preview")
        }
        await settle()
        #expect(events.all.count == 1, "the preview crossed the armed pause")
        #expect(!FixtureURLProtocol.trace.contains("deliver preview"),
                "the preview was delivered before the pause was resumed")

        resume()
        try await waitUntil("the preview after the pause is resumed") { events.all.count == 2 }
        guard events.all.count > 1 else { return }
        guard case .preview = events.all[1] else {
            Issue.record("expected the preview second, got \(events.all)")
            return
        }

        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the terminal event") { events.isStopped }
        #expect(events.lastFailure == nil,
                "a released stream must end without a failure, got \(String(describing: events.lastFailure))")
        #expect(events.all.count == 3, "the released stream carried \(events.all.count) events")
        guard events.all.count > 2 else { return }
        guard case .complete = events.all[2] else {
            Issue.record("expected complete last, got \(events.all)")
            return
        }

        // Byte for byte: every byte the transport served since the install is the
        // fixture file's own bytes, in the fixture's order.
        let fixtureBytes = try FixtureLoader.data("wire/generated.sse")
        #expect(FixtureURLProtocol.servedBytes == fixtureBytes,
                "the served bytes differ from the fixture the contract tests read")

        await stop(task)
    }

    // MARK: Task 2 — cancellation through the injected fixture session

    /// Cancelling a lookup whose terminal frame is still gated stops the stream at
    /// the transport, ends the screen at `idle` with no failure, and writes
    /// nothing to the real store — and the next install starts with both gates
    /// closed again, which the completed follow-up run proves.
    @Test("Cancelling a held stream stops the transport and the store keeps nothing")
    func cancellationStopsTheHeldStreamAndWritesNothing() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("cancel")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "https://fixture.invalid")

        let client = try fixtureClient()
        let coordinator = LookupCoordinator(client: client, store: store,
                                            isOffline: { false }, emitLog: { _ in })
        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the accepted frame") {
            FixtureURLProtocol.trace.contains("deliver accepted")
        }
        // Open one gate before the cancellation, so the follow-up run proves the
        // install reset it: the cancelled stream delivered its preview and never
        // its terminal frame.
        FixtureURLProtocol.releasePreview()
        try await waitUntil("the preview of the cancelled run") {
            FixtureURLProtocol.trace.contains("deliver preview")
        }

        coordinator.cancel()
        try await waitUntil("the transport's stop") {
            FixtureURLProtocol.trace.contains("stop")
        }
        await settle()

        #expect(coordinator.state.lookup == .idle,
                "a cancelled lookup did not end at idle: \(coordinator.state.lookup)")
        #expect(coordinator.state.failure == nil, "a cancellation reported a failure")
        #expect(try await store.deviceHistory().isEmpty, "a cancelled lookup wrote history")
        #expect(try await store.card(phrase: "делать из мухи слона") == nil,
                "a cancelled lookup wrote a cache snapshot")
        #expect(!FixtureURLProtocol.trace.contains("deliver complete"),
                "a cancelled lookup delivered its terminal frame")

        // The follow-up run: a fresh install of the same fixture starts with both
        // gates closed — the preview gate the cancelled run opened does not carry
        // over — and a released lookup completes and writes exactly once.
        try FixtureURLProtocol.install(fixture: "generated")
        let followUp = LookupCoordinator(client: try fixtureClient(), store: store,
                                         isOffline: { false }, emitLog: { _ in })
        followUp.submit(phrase: "делать из мухи слона")
        try await waitUntil("the second run's accepted frame") {
            FixtureURLProtocol.trace.contains("deliver accepted")
        }
        #expect(FixtureURLProtocol.trace == ["request POST /api/v1/lookups", "respond 200",
                                             "deliver accepted"],
                "a fresh install must start with both gates closed, got \(FixtureURLProtocol.trace)")
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the completion to land in the database") {
            (try await store.deviceHistory()).count == 1
        }
        await settle()
        let published = try generatedFixtureCard()
        #expect(try await store.card(phrase: "делать из мухи слона") == published,
                "the completed lookup did not cache the fixture's card")
        followUp.cancel()
    }

    // MARK: Task 2 — revision and reopen through the real SQLite store

    /// One completed lookup over the fixture session writes revision one and one
    /// history row into a real `SQLiteCardStore`; a second store instance over the
    /// same file reads both back. An editor save over the same session moves the
    /// served card to revision two, the save upserts the corrected snapshot, a
    /// reopened store reads revision two back, and the correction adds no history
    /// row — the revision rule and the reopen rule of ADR 0001 items 9–11, over
    /// the real transport, the real client and the real database.
    @Test("A completion writes revision one, a save moves it to two, and a reopened store reads both back")
    func revisionAndReopenThroughTheRealStore() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("reopen")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let backendKey = "https://fixture.invalid"
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)

        // The completed lookup.
        let published = try generatedFixtureCard()
        let client = try fixtureClient()
        let coordinator = LookupCoordinator(client: client, store: store,
                                            isOffline: { false }, emitLog: { _ in })
        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the accepted frame") {
            FixtureURLProtocol.trace.contains("deliver accepted")
        }
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the completion to land in the database") {
            (try await store.deviceHistory()).count == 1
        }
        await settle()
        coordinator.cancel()

        // The reopen: a second store over the same file reads the snapshot and the
        // history row back, unchanged.
        let reopened = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)
        #expect(try await reopened.card(id: fixtureCardID) == published,
                "a reopened store did not read the completed card back")
        let history = try await reopened.deviceHistory()
        #expect(history.count == 1, "a reopened store holds \(history.count) history rows")
        #expect(history.first?.cardID == fixtureCardID,
                "the history row does not point at the completed card")
        #expect(history.first?.phrase == "делать из мухи слона",
                "the history row does not show the phrase as submitted")

        // The editor save over the same fixture session: the card the transport
        // serves is revision one, the save comes back at revision two, and the
        // corrected snapshot replaces it in the store.
        let editor = CardEditorCoordinator(
            client: try fixtureClient(), store: store,
            onSaved: { _ in })
        editor.open(cardID: fixtureCardID)
        try await waitUntil("the editor to open the served card") {
            editor.state.phase == .editing
        }
        var edited = editor.draft ?? published.content
        edited.meaning = "My correction."
        editor.draft = edited
        editor.save()
        try await waitUntil("the save to succeed at the next revision") {
            editor.state.phase == .saved
        }
        #expect(editor.state.saved?.card.revision == 2,
                "the fixture transport did not advance the revision: \(String(describing: editor.state.saved?.card.revision))")
        #expect(editor.state.saved?.card.content.meaning == "My correction.",
                "the saved card does not carry the edit")

        try await waitUntil("the corrected snapshot to replace the stored one") {
            (try await store.card(id: fixtureCardID))?.revision == 2
        }
        editor.cancel()

        // The reopen after the save reads revision two back, and the correction
        // wrote no history row of its own.
        let reopenedAfterSave = try SQLiteCardStore(databaseURL: databaseURL,
                                                    backendKey: backendKey)
        let corrected = try await reopenedAfterSave.card(id: fixtureCardID)
        #expect(corrected?.revision == 2, "a reopened store did not read the corrected revision")
        #expect(corrected?.content.meaning == "My correction.",
                "a reopened store did not read the corrected content")
        #expect((try await reopenedAfterSave.deviceHistory()).count == 1,
                "the correction wrote a history row")
    }

    // MARK: Task 2 — the four conflict modes through the editor's seam

    /// All four rows of `mobile/edit-scenarios.json`, through the real client's
    /// own 412 re-read and the real `CardEditorCoordinator` over a real store:
    /// a successful save adopts the returned revision, a stale save with a
    /// successful re-read conflicts onto the re-read card, a stale save whose
    /// re-read failed holds no card for review, and a stale save onto a diverged
    /// structure blocks resubmission — with the draft retained and the exchange
    /// on the wire exactly the requests the contract describes.
    @Test("The four edit vectors run through the real client, the editor seam and the real store")
    func conflictModesRunThroughTheRealClientAndStore() async throws {
        let scenarios = try loadEditScenarioVectors()
        #expect(scenarios.map(\.id) == [
            "successful-save",
            "stale-save-reread-succeeded",
            "stale-save-reread-failed",
            "stale-save-structure-changed",
        ], "the edit vectors are not the four rows the contract pins")

        for scenario in scenarios {
            try await driveEditScenario(scenario)
        }
    }

    @MainActor
    private func driveEditScenario(_ scenario: EditScenarioVector) async throws {
        let original = conflictCard(revision: scenario.baseRevision)
        var edited = original.content
        edited.meaning = "My correction."

        let container = newScenarioContainer("edit-\(scenario.id)")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "https://fixture.invalid")

        var replies: [CardReply] = [
            CardReply(status: 200,
                      headers: ["Content-Type": "application/json",
                                "ETag": "\"\(scenario.baseRevision)\""],
                      body: try cardJSON(original)),
        ]
        switch (scenario.putStatus, scenario.currentRevision) {
        case (200, let advanced?):
            // The save succeeds and returns the card at the next revision, with
            // content distinct from the submitted edit, so "the draft adopts the
            // returned content" cannot pass by the editor never re-seeding.
            let saved = conflictCard(revision: advanced,
                                     meaning: "Saved elsewhere: \(edited.meaning)")
            replies.append(CardReply(status: 200,
                                     headers: ["Content-Type": "application/json",
                                               "ETag": "\"\(advanced)\""],
                                     body: try cardJSON(saved)))
        case (412, let current?):
            // The client's one automatic re-read finds the current card; the
            // diverged-structure row is the one whose re-read carries a second
            // English variant.
            let reRead = conflictCard(revision: current,
                                      englishVariantCount: scenario.structureMatches ? 1 : 2,
                                      meaning: "Someone else rewrote it.")
            replies.append(CardReply(status: 412,
                                     headers: ["Content-Type": "application/json"],
                                     body: Data(#"{"code":"stale_revision","message":"stale","retryable":true}"#.utf8)))
            replies.append(CardReply(status: 200,
                                     headers: ["Content-Type": "application/json",
                                               "ETag": "\"\(current)\""],
                                     body: try cardJSON(reRead)))
        case (412, nil):
            // The conflict is real and the re-read itself fails: the client's
            // typed conflict carries no card.
            replies.append(CardReply(status: 412,
                                     headers: ["Content-Type": "application/json"],
                                     body: Data(#"{"code":"stale_revision","message":"stale","retryable":true}"#.utf8)))
            replies.append(CardReply(status: 500,
                                     headers: ["Content-Type": "application/json"],
                                     body: Data(#"{"code":"storage_failure","message":"gone","retryable":true}"#.utf8)))
        default:
            Issue.record("scenario \(scenario.id): unhandled putStatus \(scenario.putStatus)")
            return
        }

        ScriptedCardFeed.reset(replies: replies)
        let editor = CardEditorCoordinator(
            client: try scriptedCardClient(), store: store,
            onSaved: { _ in })
        defer { editor.cancel() }

        editor.open(cardID: conflictCardID)
        try await waitUntil("scenario \(scenario.id) to reach editing") {
            editor.state.phase == .editing
        }
        editor.draft = edited
        editor.save()

        switch scenario.putStatus {
        case 200:
            try await waitUntil("scenario \(scenario.id) to save") {
                editor.state.phase == .saved
            }
            await settle()
            #expect(editor.draft?.meaning == "Saved elsewhere: \(edited.meaning)",
                    "scenario \(scenario.id): the saved card did not re-seed the draft")
            #expect(editor.state.submitRevision == scenario.currentRevision,
                    "scenario \(scenario.id): the revision did not advance")
            #expect(editor.state.persistedForReview == nil,
                    "scenario \(scenario.id): a save left a card on review")
            #expect(try await store.card(id: conflictCardID)?.revision == scenario.currentRevision,
                    "scenario \(scenario.id): the corrected snapshot did not reach the store")
            #expect((try await store.deviceHistory()).isEmpty,
                    "scenario \(scenario.id): the correction wrote history")
        case 412:
            try await waitUntil("scenario \(scenario.id) to conflict") {
                editor.state.phase == .conflict
            }
            await settle()
            #expect(editor.draft == edited,
                    "scenario \(scenario.id): the conflict did not keep the draft")
            #expect(editor.structureMatchesPersisted == scenario.structureMatches,
                    "scenario \(scenario.id): the structure verdict is wrong")
            if let current = scenario.currentRevision {
                #expect(editor.state.persistedForReview?.revision == current,
                        "scenario \(scenario.id): the re-read card is not on review")
                #expect(editor.state.submitRevision == current,
                        "scenario \(scenario.id): the submission revision did not follow the re-read")
            } else {
                #expect(editor.state.persistedForReview == nil,
                        "scenario \(scenario.id): a failed re-read put a card on review")
                #expect(editor.state.submitRevision == scenario.baseRevision,
                        "scenario \(scenario.id): the submission revision moved without a re-read")
                #expect(editor.canReload,
                        "scenario \(scenario.id): a failed re-read offered no reload")
            }
            #expect(editor.canSubmit == scenario.canResubmit,
                    "scenario \(scenario.id): canSubmit is \(editor.canSubmit), the vector says \(scenario.canResubmit)")
        default:
            break
        }

        // The vector's draft-retention verdict, and the exchange on the wire:
        // one open GET and one PUT, plus the client's one re-read GET on a 412.
        #expect((editor.draft == edited) == scenario.draftRetained,
                "scenario \(scenario.id): the draft-retention verdict is wrong")
        let methods = ScriptedCardFeed.requests.map { $0.httpMethod ?? "none" }
        let wantedMethods = scenario.putStatus == 200 ? ["GET", "PUT"] : ["GET", "PUT", "GET"]
        #expect(methods == wantedMethods,
                "scenario \(scenario.id): the exchange sent \(methods)")
        if let putIndex = methods.firstIndex(of: "PUT") {
            #expect(ScriptedCardFeed.requests[putIndex].value(forHTTPHeaderField: "If-Match")
                        == "\"\(scenario.baseRevision)\"",
                    "scenario \(scenario.id): the PUT did not carry the base revision")
            let sent = try WireCoding.makeDecoder()
                .decode(CardContent.self, from: ScriptedCardFeed.bodies[putIndex])
            #expect(sent == edited, "scenario \(scenario.id): the PUT did not carry the draft")
        }

        SharedScenarioLedger.record(scenario.id)
    }
}
#endif