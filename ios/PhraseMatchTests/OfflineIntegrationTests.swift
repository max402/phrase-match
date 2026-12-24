#if DEBUG
import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - The suite

/// The offline half of the shared lookup vectors over the real components
/// (GH-73): a known-offline submission, the transport's own offline verdict, and
/// a relaunch that reads the device's own copy back through a reopened store —
/// all of it against the Debug fixture transport installed with the offline
/// override, so every request that *should* fail as offline really does fail as
/// one, and every request that should never be made provably is not.
///
/// The suite runs serialized: the installed fixture and its trace are process
/// state, for the reason `FixtureURLProtocolTests` states.
@MainActor
@Suite("OfflineIntegration", .serialized)
struct OfflineIntegrationTests {

    // MARK: The offline vectors, known-offline

    /// The `offline-hit` and `offline-miss` vectors: a submission made while the
    /// device is known offline sends nothing at all — the installed offline
    /// fixture's trace stays empty, which is the proof — ends at the vectors'
    /// failure (`failureCode: null`, retryable) beside the scope's snapshot when
    /// it has one and with no snapshot when it has none, and writes nothing: the
    /// history rows and the cached card are exactly what the seed left.
    @Test("A known-offline submission ends at the vectors' failure and reaches no transport")
    func knownOfflineSubmissionsEndAtTheVectorsFailure() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated", offline: true)
        defer { FixtureURLProtocol.reset() }

        let published = try generatedFixtureCard()

        // offline-hit: the scope already holds the phrase's snapshot.
        let hitContainer = newScenarioContainer("offline-hit")
        defer { try? FileManager.default.removeItem(at: hitContainer) }
        let hitURL = try DatabaseLocation.databaseURL(containerURL: hitContainer)
        let hitStore = try SQLiteCardStore(databaseURL: hitURL,
                                           backendKey: "https://fixture.invalid")
        try await hitStore.recordCompletion(card: published,
                                            submittedPhrase: "делать из мухи слона",
                                            completedAt: Date(timeIntervalSince1970: 1_700_000_000))

        let hit = try runOfflineSubmission(store: hitStore, phrase: "делать из мухи слона")
        try await waitUntil("the offline hit to fail") { hit.coordinator.state.failure == .offline }
        await settle()
        #expect(hit.log.stateNames == ["submitting", "failed"],
                "the offline hit reported \(hit.log.stateNames)")
        #expect(hit.coordinator.state.failure == .offline,
                "the offline hit reported \(String(describing: hit.coordinator.state.failure))")
        #expect(hit.coordinator.state.failure?.isRetryable == true,
                "the offline failure is not retryable")
        #expect(hit.coordinator.state.cachedCard == published,
                "the offline hit did not show the device's snapshot")
        #expect(FixtureURLProtocol.trace.isEmpty,
                "a known-offline submission reached the transport: \(FixtureURLProtocol.trace)")
        #expect(try await hitStore.deviceHistory().count == 1,
                "the offline run wrote a history row")
        #expect(try await hitStore.card(phrase: "делать из мухи слона") == published,
                "the offline run changed the cached card")

        // offline-miss: the scope holds nothing for the phrase.
        let missContainer = newScenarioContainer("offline-miss")
        defer { try? FileManager.default.removeItem(at: missContainer) }
        let missURL = try DatabaseLocation.databaseURL(containerURL: missContainer)
        let missStore = try SQLiteCardStore(databaseURL: missURL,
                                            backendKey: "https://fixture.invalid")

        let miss = try runOfflineSubmission(store: missStore, phrase: "делать из мухи слона")
        try await waitUntil("the offline miss to fail") { miss.coordinator.state.failure == .offline }
        await settle()
        #expect(miss.log.stateNames == ["submitting", "failed"],
                "the offline miss reported \(miss.log.stateNames)")
        #expect(miss.coordinator.state.failure == .offline,
                "the offline miss reported \(String(describing: miss.coordinator.state.failure))")
        #expect(miss.coordinator.state.cachedCard == nil,
                "the offline miss invented a snapshot")
        #expect(FixtureURLProtocol.trace.isEmpty,
                "a known-offline miss reached the transport: \(FixtureURLProtocol.trace)")
        #expect(try await missStore.deviceHistory().isEmpty, "the offline miss wrote history")
    }

    // MARK: The offline vectors, transport-decided

    /// The offline verdict the transport itself makes: the device believed it was
    /// reachable when the submission went out, the request failed at the offline
    /// fixture, and the client's typed offline failure — not the stale flag —
    /// decides the screen. The snapshot stays beside the failure, the failure is
    /// retryable, and an explicit retry re-sends the same phrase to the same
    /// offline wall — one more request, and nothing before the tap.
    @Test("The transport's offline failure decides the screen and only a tap replays it")
    func transportOfflineFailureIsAuthoritative() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated", offline: true)
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("transport-offline")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "https://fixture.invalid")
        // A seed the submission reads: an upsert, so the history stays empty and
        // the run's write counts stay the vector's.
        try await store.upsert(cachedSnapshot())

        let log = OfflineLog()
        let coordinator = LookupCoordinator(client: try fixtureClient(), store: store,
                                            isOffline: { false }, emitLog: log.append)
        defer { coordinator.cancel() }

        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the transport's offline failure") {
            FixtureURLProtocol.trace.contains("fail offline")
        }
        try await waitUntil("the screen's offline failure") {
            coordinator.state.failure == .offline
        }
        try await waitUntil("the cached snapshot beside it") {
            coordinator.state.cachedCard != nil
        }
        await settle()

        #expect(log.stateNames == ["submitting", "failed"],
                "the transport-offline run reported \(log.stateNames)")
        #expect(coordinator.state.failure == .offline,
                "the transport's offline failure was rewritten: \(String(describing: coordinator.state.failure))")
        #expect(coordinator.state.failure?.isRetryable == true,
                "the transport's offline failure is not retryable")
        #expect(coordinator.state.cachedCard == cachedSnapshot(),
                "the offline failure dropped the device's snapshot")
        #expect(try await store.deviceHistory().isEmpty, "a failed refresh wrote history")

        // Nothing replays by itself; only the explicit retry sends again.
        await settle()
        #expect(FixtureURLProtocol.trace.filter { $0.hasPrefix("request") }.count == 1,
                "the offline failure replayed itself")
        coordinator.retry()
        try await waitUntil("the retry to reach the transport") {
            FixtureURLProtocol.trace.filter { $0.hasPrefix("request") }.count == 2
        }
        try await waitUntil("the retry's offline failure") {
            FixtureURLProtocol.trace.filter { $0.contains("fail offline") }.count == 2
        }
        await settle()
        #expect(coordinator.state.failure == .offline,
                "the retry did not fail the same way")
    }

    // MARK: AC3's unit half — the relaunch through a reopened store

    /// What the offline relaunch reads, without a process and without a transport:
    /// one completed lookup and one merged server page, then a second store
    /// instance over the same file — the relaunch — reads the card back by id and
    /// by the phrase as submitted, the single device-history row with the phrase
    /// exactly as typed, and the server rows newest first with their ids as the
    /// wire's exact decimal strings.
    @Test("A relaunch reads the card, the history row and the server page back through a reopened store")
    func relaunchReadsBackThroughAReopenedStore() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        let page = try WireCoding.makeDecoder().decode(
            HistoryPage.self, from: FixtureLoader.data("wire/history-page.json"))

        let container = newScenarioContainer("relaunch")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let backendKey = "https://fixture.invalid"

        // The first process: one completed lookup and one merged server page.
        let published = try generatedFixtureCard()
        let first = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)
        try await first.recordCompletion(card: published,
                                         submittedPhrase: "делать из мухи слона",
                                         completedAt: Date(timeIntervalSince1970: 1_700_000_000))
        try await first.mergeServerHistory(page)

        // The relaunch: no fixture installed and no client built — a request here
        // would have nowhere to go — and every read comes out of the file.
        FixtureURLProtocol.reset()
        let relaunched = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)

        #expect(try await relaunched.card(id: published.id) == published,
                "the relaunch cannot read the card back by id")
        #expect(try await relaunched.card(phrase: "делать из мухи слона") == published,
                "the relaunch cannot read the card back by the phrase as submitted")

        let history = try await relaunched.deviceHistory()
        #expect(history.count == 1, "the relaunch holds \(history.count) device-history rows")
        #expect(history.first?.phrase == "делать из мухи слона",
                "the row does not show the phrase as submitted")
        #expect(history.first?.cardID == published.id,
                "the row does not point at the completed card")

        let serverRows = try await relaunched.serverHistory()
        #expect(serverRows.map(\.id) == ["9007199254740997", "9007199254740993"],
                "the relaunch's server rows are not the fixture's page, newest first")
    }

    // MARK: - Helpers

    /// One known-offline submission and everything it left behind.
    @MainActor
    private struct OfflineRun {
        let coordinator: LookupCoordinator
        let log: OfflineLog
    }

    private func runOfflineSubmission(store: SQLiteCardStore, phrase: String) throws -> OfflineRun {
        let log = OfflineLog()
        let coordinator = LookupCoordinator(client: try fixtureClient(), store: store,
                                            isOffline: { true }, emitLog: log.append)
        coordinator.submit(phrase: phrase)
        return OfflineRun(coordinator: coordinator, log: log)
    }

    /// The generated fixture's card, decoded out of the fixture itself.
    private func generatedFixtureCard() throws -> CardEnvelope {
        for event in try decodeWireEvents("wire/generated.sse") {
            if case let .complete(complete) = event { return complete.card }
        }
        throw OfflineFixtureProblem(reason: "wire/generated.sse carries no complete frame")
    }

    private struct OfflineFixtureProblem: Error, CustomStringConvertible {
        let reason: String
        var description: String { reason }
    }
}

// MARK: - File-local helpers

/// The semantic events one wire fixture carries, decoded through the production
/// parser — the same `SSEParser` and `ServerEvent` the client runs.
private func decodeWireEvents(_ relativePath: String) throws -> [ServerEvent] {
    var parser = SSEParser()
    let frames = parser.feed(Array(try FixtureLoader.data(relativePath)))
    parser.finish()
    return try frames.map { try ServerEvent(frame: $0) }
}

/// A snapshot unmistakably not the card the wire fixtures deliver: another id,
/// another revision, its own wording in both targets.
private func cachedSnapshot() -> CardEnvelope {
    CardEnvelope(
        id: UUID(uuidString: "11111111-2222-3333-4444-555555555555")!,
        revision: 4,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
        provenance: CardProvenance(origin: .seed),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: "Снимок, который этот телефон уже сохранил.",
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "cached snapshot variant",
                                                  register: "neutral",
                                                  closenessNote: "cached closeness note",
                                                  example: "A cached example sentence.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "cached english variant",
                                                  register: "neutral",
                                                  closenessNote: "cached english note",
                                                  example: "Cached english example.")],
                           warnings: []),
            ],
            usageNotes: ["A cached usage note."],
            origin: CardOrigin(status: "imagery", note: "A cached origin note.")))
}

/// A private container for one test's database, removed when the test finishes.
private func newScenarioContainer(_ label: String) -> URL {
    let container = FileManager.default.temporaryDirectory
        .appendingPathComponent("offline-integration-\(label)-\(UUID().uuidString)",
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

/// The coordinator's logged delivery-state sequence, in order.
private final class OfflineLog: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [String] = []

    func append(_ line: String) {
        lock.lock()
        recorded.append(line)
        lock.unlock()
    }

    var stateNames: [String] {
        lock.lock()
        defer { lock.unlock() }
        return recorded.compactMap { line in
            guard line.hasPrefix("lookup state -> ") else { return nil }
            let rest = line.dropFirst("lookup state -> ".count)
            let name = rest.split(separator: " ").first ?? ""
            return name.isEmpty ? nil : String(name)
        }
    }
}
#endif