import Foundation
@testable import PhraseMatchCore
import Testing

// MARK: - Gated fake client

/// A `CardEditClient` whose responses are controlled call by call: each
/// `fetchCard`/`saveCard` call registers its continuation, and the test
/// decides which card — or which failure — each call receives, and when.
/// This is the gate that makes the open, save, conflict, and reload paths
/// deterministic.
private final class GatedCardEditClient: CardEditClient, @unchecked Sendable {
    private let lock = NSLock()
    private var fetchContinuations: [CheckedContinuation<FetchedCard, any Error>] = []
    private var saveContinuations: [CheckedContinuation<FetchedCard, any Error>] = []
    private var recordedFetchCalls: [UUID] = []
    private var recordedSaveCalls: [(id: UUID, revision: Int, content: CardContent)] = []

    func fetchCard(id: UUID) async throws -> FetchedCard {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedFetchCalls.append(id)
            self.fetchContinuations.append(continuation)
            self.lock.unlock()
        }
    }

    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedSaveCalls.append((id, revision, content))
            self.saveContinuations.append(continuation)
            self.lock.unlock()
        }
    }

    /// The card IDs every `fetchCard` call requested, in call order.
    var fetchCalls: [UUID] {
        lock.lock(); defer { lock.unlock() }
        return recordedFetchCalls
    }

    /// The `(id, revision, content)` arguments of every `saveCard` call,
    /// in call order.
    var saveCalls: [(id: UUID, revision: Int, content: CardContent)] {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls
    }

    var fetchCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedFetchCalls.count
    }

    var saveCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls.count
    }

    /// The absolute call index stays stable: continuations are never
    /// removed, and a resumed index is skipped rather than resumed twice.
    private var resumedFetches: Set<Int> = []
    private var resumedSaves: Set<Int> = []

    func completeFetch(_ card: FetchedCard, call index: Int = 0) {
        if let continuation = takeFetch(at: index) {
            continuation.resume(returning: card)
        }
    }

    func failFetch(_ error: any Error, call index: Int = 0) {
        if let continuation = takeFetch(at: index) {
            continuation.resume(throwing: error)
        }
    }

    func completeSave(_ card: FetchedCard, call index: Int = 0) {
        if let continuation = takeSave(at: index) {
            continuation.resume(returning: card)
        }
    }

    func failSave(_ error: any Error, call index: Int = 0) {
        if let continuation = takeSave(at: index) {
            continuation.resume(throwing: error)
        }
    }

    private func takeFetch(
        at index: Int
    ) -> CheckedContinuation<FetchedCard, any Error>? {
        lock.lock(); defer { lock.unlock() }
        guard fetchContinuations.indices.contains(index),
              !resumedFetches.contains(index)
        else { return nil }
        resumedFetches.insert(index)
        return fetchContinuations[index]
    }

    private func takeSave(
        at index: Int
    ) -> CheckedContinuation<FetchedCard, any Error>? {
        lock.lock(); defer { lock.unlock() }
        guard saveContinuations.indices.contains(index),
              !resumedSaves.contains(index)
        else { return nil }
        resumedSaves.insert(index)
        return saveContinuations[index]
    }

    /// Resume every continuation that is still gated, with `card`
    /// (T-014 review round 1, nice-to-have): no fake request outlives its
    /// test, so a test that ends with a fetch or save still suspended
    /// cannot leak the view model's task into the next one. Callers
    /// still `await model.runningTask?.value` afterwards — awaiting the
    /// operation provides the synchronization instead of a fixed sleep.
    func drainRemainingGates(with card: FetchedCard) {
        lock.lock()
        var pending: [CheckedContinuation<FetchedCard, any Error>] = []
        for (index, continuation) in fetchContinuations.enumerated()
        where !resumedFetches.contains(index) {
            resumedFetches.insert(index)
            pending.append(continuation)
        }
        for (index, continuation) in saveContinuations.enumerated()
        where !resumedSaves.contains(index) {
            resumedSaves.insert(index)
            pending.append(continuation)
        }
        lock.unlock()
        // Resume outside the lock: a resumed task must not re-enter the
        // fake while it is held.
        for continuation in pending {
            continuation.resume(returning: card)
        }
    }
}

// MARK: - Fixture helpers

private let epoch: Date = Date(timeIntervalSince1970: 1_765_446_300)

private func makeContent(meaning: String = "To blow up a trivial matter.",
                         deExample: String = "Ein Beispiel.",
                         enExample: String = "An example.") -> CardContent {
    CardContent(
        source: CardSource(phrase: "делать из мухи слона", language: "ru"),
        meaning: meaning,
        targets: [
            CardTarget(language: "de",
                       variants: [CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                              register: "idiomatic",
                                              closenessNote: "Closest counterpart.",
                                              example: deExample)],
                       warnings: [CardWarning(phrase: "aus nichts etwas machen",
                                              note: "Less idiomatic.")]),
            CardTarget(language: "en",
                       variants: [CardVariant(phrase: "to make a mountain out of a molehill",
                                              register: "idiomatic",
                                              closenessNote: "Standard equivalent.",
                                              example: enExample)],
                       warnings: []),
        ],
        usageNotes: ["Common in both languages."],
        origin: CardOrigin(status: "imagery", note: "Shared tall-tale imagery.")
    )
}

/// The same invariants as `makeContent()`, with room in the editable lists:
/// two variants and two warnings per target, and four usage notes.
///
/// A phrase comparison has to be exercised by rewriting an *existing* entry
/// rather than appending one: a save refuses any draft whose list counts
/// differ from the card it replaces (PR 23 review finding 1), and a test about
/// duplicate phrases has to reach the request path — the rule is the backend's
/// (PR 23 review round 2 P1) — instead of stopping at that guard.
private func makeWideContent() -> CardContent {
    CardContent(
        source: CardSource(phrase: "делать из мухи слона", language: "ru"),
        meaning: "To blow up a trivial matter.",
        targets: [
            CardTarget(language: "de",
                       variants: [
                           CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                       register: "idiomatic",
                                       closenessNote: "Closest counterpart.",
                                       example: "Ein Beispiel."),
                           CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                                       register: "colloquial",
                                       closenessNote: "Vivid but regional.",
                                       example: "Er blies eine Fliege auf."),
                       ],
                       warnings: [
                           CardWarning(phrase: "aus nichts etwas machen",
                                       note: "Less idiomatic."),
                           CardWarning(phrase: "etwas aufbauschen",
                                       note: "Regional wording."),
                       ]),
            CardTarget(language: "en",
                       variants: [
                           CardVariant(phrase: "to make a mountain out of a molehill",
                                       register: "idiomatic",
                                       closenessNote: "Standard equivalent.",
                                       example: "An example."),
                           CardVariant(phrase: "to make a big deal out of nothing",
                                       register: "neutral",
                                       closenessNote: "Plainer, not idiomatic.",
                                       example: "She made a big deal out of nothing."),
                       ],
                       warnings: [
                           CardWarning(phrase: "to blow something out of proportion",
                                       note: "Stronger than the source."),
                           CardWarning(phrase: "to make a fuss about nothing",
                                       note: "British wording."),
                       ]),
        ],
        usageNotes: [
            "Common in both languages.",
            "The imagery is comic, not neutral.",
            "Formal writing prefers a plain paraphrase.",
            "Regional variants carry extra connotation.",
        ],
        origin: CardOrigin(status: "imagery", note: "Shared tall-tale imagery.")
    )
}

private func makeFetchedCard(id: UUID, revision: Int,
                             content: CardContent = makeContent()) -> FetchedCard {
    FetchedCard(
        card: CardEnvelope(
            id: id,
            revision: revision,
            updatedAt: epoch.addingTimeInterval(60),
            provenance: CardProvenance(origin: .generated,
                                       provider: "fake",
                                       model: "fake-deterministic",
                                       promptVersion: "poc-1"),
            content: content
        ),
        etag: "\"\(revision)\""
    )
}

/// A copy of `content` with one field corrected — the shape of a real
/// edit: same source, same structure, changed text.
private func edited(_ content: CardContent, meaning: String) -> CardContent {
    var copy = content
    copy.meaning = meaning
    return copy
}

// MARK: - Test support

/// Poll `condition` on the main actor until it holds or the timeout
/// expires. The view model's tasks are main-actor isolated too, so
/// suspending here lets them process the gated responses.
@MainActor
private func waitUntil(
    _ condition: @MainActor () -> Bool,
    timeout: Duration = .seconds(5)
) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while !condition() {
        if ContinuousClock.now >= deadline { return false }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return true
}

// A loaded CI runner may delay scheduling the view model's task, so the
// gated fake records the call some seconds after `open`/`save` returns.
// These two helpers poll with an explicit 30-second ceiling — the timeout
// bounds the wait, it does not add one: `waitUntil` still returns as soon
// as the call count is observed, and only gives up `false` if the count
// never reaches it within 30 seconds.
@MainActor
private func waitForFetchCall(_ client: GatedCardEditClient, count: Int) async -> Bool {
    await waitUntil({ client.fetchCallCount >= count }, timeout: .seconds(30))
}

@MainActor
private func waitForSaveCall(_ client: GatedCardEditClient, count: Int) async -> Bool {
    await waitUntil({ client.saveCallCount >= count }, timeout: .seconds(30))
}

/// Open the editor for `cardID` and wait until the fetched card arrives.
@MainActor
private func openAndAwait(_ model: CardEditViewModel,
                          client: GatedCardEditClient,
                          cardID: UUID,
                          revision: Int,
                          content: CardContent = makeContent()) async throws -> CardContent {
    model.open(cardID: cardID)
    #expect(await waitForFetchCall(client, count: 1))
    #expect(client.fetchCalls.last == cardID)
    let fetched = makeFetchedCard(id: cardID, revision: revision, content: content)
    client.completeFetch(fetched)
    #expect(await waitUntil { model.state.phase == .editing })
    await model.runningTask?.value
    return try #require(model.state.draft)
}

/// Open `stored` at revision 1, change only its meaning, and assert that the
/// editor submits: the stored card must pass client-side validation, and one
/// PUT must carry the full edited content at revision 1 — the revision the
/// editor opened with. `label` names the fixture in the failure messages, and
/// the response is drained so no fake request outlives the test.
@MainActor
private func assertMeaningOnlyEditIsSubmitted(_ stored: CardContent,
                                              label: String) async throws {
    let client = GatedCardEditClient()
    let model = CardEditViewModel(client: client)
    let opened = try await openAndAwait(model, client: client,
                                        cardID: cardID, revision: 1,
                                        content: stored)

    // Nothing else about this content is wrong, so a phrase rule alone would
    // have decided the outcome — and no phrase rule applies here any more.
    #expect(CardContentValidator.validate(opened,
                                         originalSource: opened.source).isEmpty,
            "\(label): the stored card must validate cleanly")

    var draft = opened
    draft.meaning = "Corrected meaning."
    model.save(draft: draft)
    #expect(model.state.phase == .saving, "\(label): the edit must reach the request path")
    #expect(await waitForSaveCall(client, count: 1),
            "\(label): the edit must issue one PUT")
    let call = try #require(client.saveCalls.first)
    #expect(client.saveCallCount == 1,
            "\(label): one PUT, and no automatic resubmission")
    #expect(call.id == cardID)
    #expect(call.revision == 1, "the PUT must carry the revision the editor opened with")
    #expect(call.content == draft, "the PUT must carry the full edited content")

    client.drainRemainingGates(
        with: makeFetchedCard(id: cardID, revision: 2, content: draft))
    await model.runningTask?.value
}

// MARK: - Tests

private let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

@Suite(.serialized) @MainActor
struct CardEditViewModelTests {

    // MARK: Open

    /// Opening fetches the card *and its ETag together* before editing
    /// (T-013 architect note), so even an older entry opens against the
    /// newest persisted revision: the draft is the fetched content and the
    /// submit revision is the fetched revision.
    @Test func openFetchesTheCurrentCardBeforeEditing() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)

        model.open(cardID: cardID)
        #expect(model.state.phase == .loading)
        #expect(model.state.cardID == cardID)
        #expect(await waitForFetchCall(client, count: 1))
        #expect(client.fetchCalls == [cardID])

        client.completeFetch(makeFetchedCard(id: cardID, revision: 5))
        #expect(await waitUntil { model.state.phase == .editing })
        await model.runningTask?.value

        #expect(model.state.draft == makeContent())
        #expect(model.state.submitRevision == 5)
        #expect(model.canSubmit)
    }

    /// A failed initial fetch is a configuration-shaped failure: the
    /// editor does not crash and no save is possible.
    @Test func openFailureIsTypedAndBlocksSaving() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)

        model.open(cardID: cardID)
        #expect(await waitForFetchCall(client, count: 1))
        client.failFetch(PhraseMatchClientError.http(
            status: 404,
            error: ErrorEnvelope(code: "not_found",
                                 message: "No such card.",
                                 retryable: false)
        ))
        #expect(await waitUntil { model.state.phase == .loadingFailed })
        await model.runningTask?.value

        let failure = try #require(model.state.failure)
        #expect(failure.code == "not_found")
        #expect(!failure.retryable)
        #expect(!model.canSubmit)
    }

    /// Regression (T-014 review round 1 MUST_FIX 3): a failed *initial*
    /// fetch retries through the open path. `retryOpen` re-runs the fetch
    /// that populates the draft, so the success lands in `.editing` with
    /// the requested card's content — and Save stays disabled until then.
    /// The reload path is not offered for a failed initial open: there is
    /// no draft to retain, and it used to land in `.reloaded` with a nil
    /// draft while the reused view could still show the previous card.
    @Test func failedInitialFetchRetriesThroughTheOpenPath() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)

        model.open(cardID: cardID)
        #expect(await waitForFetchCall(client, count: 1))
        client.failFetch(PhraseMatchClientError.timeout)
        #expect(await waitUntil { model.state.phase == .loadingFailed })
        await model.runningTask?.value

        // No draft, so Save is disabled — and the reload path is not
        // offered: a reload would retain no draft and review nothing.
        #expect(model.state.draft == nil)
        #expect(!model.canSubmit)
        #expect(!model.canReload)
        model.reloadCurrent()
        #expect(model.state.phase == .loadingFailed)
        #expect(client.fetchCallCount == 1)

        // The retry re-enters the open path: a second fetch for the same
        // card, and the success populates the draft at its revision.
        model.retryOpen()
        #expect(model.state.phase == .loading)
        #expect(await waitForFetchCall(client, count: 2))
        #expect(client.fetchCalls == [cardID, cardID])
        client.completeFetch(makeFetchedCard(id: cardID, revision: 8),
                             call: 1)
        #expect(await waitUntil { model.state.phase == .editing })
        await model.runningTask?.value

        #expect(model.state.draft == makeContent())
        #expect(model.state.submitRevision == 8)
        #expect(model.canSubmit)
    }

    /// An invalid backend base URL (nil client) fails the open with a
    /// configuration error instead of crashing the editor.
    @Test func missingClientFailsWithConfigurationError() async throws {
        let model = CardEditViewModel(client: nil)

        model.open(cardID: cardID)
        #expect(model.state.phase == .loadingFailed)
        let failure = try #require(model.state.failure)
        #expect(failure.code == "not_configured")
        #expect(!failure.retryable)
        #expect(!model.canSubmit)
    }

    // MARK: Save

    /// Save submits the *full* edited content with the current revision
    /// and adopts the returned revision: the success state carries the
    /// new revision, and a further edit saves against it (T-014
    /// acceptance: "Save returns the new revision").
    @Test func saveSubmitsFullDraftAtCurrentRevisionAndAdoptsNewRevision() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 3)

        let draft = edited(original, meaning: "To make a big deal of a trifle.")
        var draftWithExample = draft
        draftWithExample.targets[1].variants[0].example = "A new example."
        model.save(draft: draftWithExample)

        #expect(model.state.phase == .saving)
        #expect(await waitForSaveCall(client, count: 1))
        let call = try #require(client.saveCalls.first)
        #expect(call.id == cardID)
        #expect(call.revision == 3)
        // The complete edited content, source verbatim, structure intact.
        #expect(call.content == draftWithExample)
        #expect(call.content.source == original.source)
        #expect(call.content.targets.count == 2)

        let saved = makeFetchedCard(id: cardID, revision: 4,
                                    content: draftWithExample)
        client.completeSave(saved)
        #expect(await waitUntil { model.state.phase == .saved })
        await model.runningTask?.value

        #expect(model.state.saved == saved)
        #expect(model.state.saved?.card.revision == 4)
        #expect(model.state.submitRevision == 4)
        #expect(model.state.draft == draftWithExample)
        #expect(model.canSubmit)

        // A further explicit edit saves against the *new* revision.
        var nextDraft = draftWithExample
        nextDraft.meaning = "Third revision text."
        model.save(draft: nextDraft)
        #expect(await waitForSaveCall(client, count: 2))
        let secondCall = try #require(client.saveCalls.last)
        #expect(secondCall.revision == 4)
        #expect(secondCall.content == nextDraft)

        // Resolve the last gated request before the test exits and await
        // the operation's exit (T-014 review round 1, nice-to-have).
        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 5, content: nextDraft))
        await model.runningTask?.value
    }

    /// Validation errors preserve the unsaved input and issue no request;
    /// fixing the draft and saving again succeeds (T-014 acceptance:
    /// "Validation errors and connectivity failures preserve unsaved
    /// input").
    @Test func validationErrorsPreserveDraftAndMakeNoRequest() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 2)

        var bad = original
        bad.meaning = "   " // whitespace-only
        bad.targets[0].variants[0].example = ""
        model.save(draft: bad)

        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0)
        // The unsaved input is preserved in the state.
        #expect(model.state.draft == bad)
        let errors = model.state.validationErrors
        #expect(!errors.isEmpty)
        #expect(errors.contains { $0.contains("Meaning") })
        #expect(model.canSubmit) // fix and retry is allowed

        // Fixed draft submits normally against the same revision.
        let fixed = edited(original, meaning: "Corrected meaning.")
        model.save(draft: fixed)
        #expect(await waitForSaveCall(client, count: 1))
        let call = try #require(client.saveCalls.first)
        #expect(call.revision == 2)
        #expect(call.content == fixed)

        // Resolve the last gated request before the test exits and await
        // the operation's exit (T-014 review round 1, nice-to-have).
        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 3, content: fixed))
        await model.runningTask?.value
    }

    /// Regression (PR 23 review round 2 P1): the editor does not decide whether
    /// two phrases duplicate each other. That rule is the backend's
    /// `CardContentValidator.invariantViolations`, applied with the backend's
    /// `PhraseNormalization`, and this client cannot reproduce that
    /// normalization — the two runtimes build theirs on different Unicode
    /// versions, so a pair one side folds together the other side keeps apart.
    /// Judging such a pair locally rejected an edit of an unrelated field, the
    /// meaning, and the card holding it became uneditable.
    ///
    /// Both fixtures are such a pair, and each is first asserted to still be
    /// one: `CardContentValidator.normalize` must still collide the two
    /// spellings, while the backend's pinned JDK 21 keeps them apart. Probed
    /// side by side on 2026-12-12 with swift 6.4.2 and OpenJDK 21.0.11:
    /// Foundation lowercases CYRILLIC CAPITAL LETTER TJE (U+1C89) to CYRILLIC
    /// SMALL LETTER TJE (U+1C8A), and knows both code points, whereas the
    /// pinned JDK knows neither — they are unassigned there, so it maps neither
    /// and they stay distinct. POSIX lowercasing likewise maps "Α-Σ" to "α-σ"
    /// while the backend's `Locale.ROOT` lowercasing applies its final-sigma
    /// rule and maps it to "α-ς" (`Normalization.kt:46`).
    ///
    /// The pair is placed in both shapes the rule covers — two variants of one
    /// target, and a warning against a ranked variant of one — and each time the
    /// writer changes only the **meaning**: the stored card validates cleanly,
    /// one PUT carries the full edited content at the revision the editor opened
    /// with, and the backend decides whether the pair collides.
    @Test func storedPairsTheBackendKeepsApartAreNotJudgedLocally() async throws {
        let pairs: [(label: String, first: String, second: String)] = [
            ("U+1C89 / U+1C8A", "\u{1C89}", "\u{1C8A}"),
            ("Α-Σ / α-σ", "\u{0391}-\u{03A3}", "\u{03B1}-\u{03C3}"),
        ]
        for pair in pairs {
            // A fixture is only worth having while it reproduces the
            // disagreement this client cannot settle.
            #expect(CardContentValidator.normalize(pair.first)
                        == CardContentValidator.normalize(pair.second),
                    "\(pair.label) must still collide under this runtime's normalization")

            // Two variants of one target, as a stored target may hold them.
            var variants = makeWideContent()
            variants.targets[0].variants[0].phrase = pair.first
            variants.targets[0].variants[1].phrase = pair.second
            try await assertMeaningOnlyEditIsSubmitted(variants, label: pair.label)

            // The other shape the rule covers: a warning spelling what a ranked
            // variant spells.
            var warning = makeWideContent()
            warning.targets[1].variants[0].phrase = pair.first
            warning.targets[1].warnings[1].phrase = pair.second
            try await assertMeaningOnlyEditIsSubmitted(warning, label: pair.label)
        }
    }

    /// Where a deferred comparison lands when the pair really is a duplicate:
    /// the backend rejects the body with `400 invalid_request`, and that verdict
    /// is the same kind of problem the client's own checks report, so it arrives
    /// as a validation error rather than a save failure — the backend's message
    /// in full, with the draft, the revision it submits against, and Save all
    /// retained so the writer can fix the phrase the backend named and save
    /// again (PR 23 review round 2 P1).
    ///
    /// This pair is one the two runtimes *do* agree on — case, NBSP, and extra
    /// spacing only — so the editor used to reject it without a round trip. It
    /// is the control for the deferred path: an ordinary duplicate travels to
    /// the backend and back, and the answer lands in the validation report the
    /// editor already renders.
    @Test func backendDuplicateRejectionBecomesAValidationError() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 1,
                                               content: makeWideContent())

        var duplicate = original
        duplicate.targets[0].variants[1] = CardVariant(
            phrase: "Aus einer \u{00A0}Mücke einen  elefanten machen",
            register: "colloquial",
            closenessNote: "Rewritten to duplicate variant 1.",
            example: "Another example.")
        duplicate.meaning = "Corrected meaning."
        model.save(draft: duplicate)
        // No local duplicate rule stopped it: the pair went out as submitted.
        #expect(model.state.phase == .saving)
        #expect(await waitForSaveCall(client, count: 1))
        let call = try #require(client.saveCalls.first)
        #expect(call.id == cardID)
        #expect(call.revision == 1)
        #expect(call.content == duplicate, "the PUT must carry the full draft")

        // The backend's verdict on that body: `CardController` reports the
        // violations of `CardContentValidator.invariantViolations` as one
        // `400 invalid_request` message naming the entries that collide.
        let message = "the card content does not satisfy the contract: "
            + "targets[0]: variants[1] duplicates the normalized phrase of variants[0]"
        client.failSave(PhraseMatchClientError.http(
            status: 400,
            error: ErrorEnvelope(code: "invalid_request",
                                 message: message,
                                 retryable: false)))
        #expect(await waitUntil { model.state.phase == .invalid })
        await model.runningTask?.value

        // The backend's own words, in full, in the report the editor shows
        // above the draft — not recast as a save failure.
        #expect(model.state.validationErrors == [message],
                "the report must carry the backend's full message")
        #expect(model.state.failure == nil,
                "a rejected body is a validation problem, not a failed save")
        #expect(model.state.draft == duplicate, "the rejected draft must stay editable")
        #expect(model.state.submitRevision == 1,
                "the retry carries the revision the rejected one submitted against")
        #expect(model.state.persistedForReview == nil,
                "a rejected body is not a conflict, so nothing new goes on review")
        #expect(client.saveCallCount == 1, "the rejection must not resubmit on its own")
        #expect(model.canSubmit,
                "fixing the phrase the backend named and saving again stays open")

        // The retry, against the same revision, with a phrase that does not
        // collide with variant 1.
        var fixed = duplicate
        fixed.targets[0].variants[1].phrase = "eine Fliege zum Elefanten aufblasen"
        model.save(draft: fixed)
        #expect(await waitForSaveCall(client, count: 2))
        let retry = try #require(client.saveCalls.last)
        #expect(retry.revision == 1)
        #expect(retry.content == fixed)

        // The rejection resumed save continuation 0; the retry's is index 1.
        client.completeSave(makeFetchedCard(id: cardID, revision: 2, content: fixed),
                            call: 1)
        #expect(await waitUntil { model.state.phase == .saved })
        await model.runningTask?.value
    }

    /// A connectivity failure preserves the draft and the submit revision;
    /// an explicit retry resubmits against the same revision and succeeds.
    @Test func connectivityFailurePreservesDraftAndRetryResubmits() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 6)

        let draft = edited(original, meaning: "Offline-safe meaning.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))
        client.failSave(PhraseMatchClientError.transport("boom"))
        #expect(await waitUntil { model.state.phase == .failed })
        await model.runningTask?.value

        // The unsaved input survives the failure.
        #expect(model.state.draft == draft)
        let failure = try #require(model.state.failure)
        #expect(failure.code == "transport")
        #expect(failure.retryable)
        #expect(model.state.submitRevision == 6)
        #expect(model.canSubmit)

        // The retry carries the same revision and the same draft.
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let retry = try #require(client.saveCalls.last)
        #expect(retry.revision == 6)
        #expect(retry.content == draft)
        // The first save's continuation (index 0) was already resumed by
        // `failSave`; the retry's is index 1.
        client.completeSave(makeFetchedCard(id: cardID, revision: 7, content: draft),
                            call: 1)
        #expect(await waitUntil { model.state.phase == .saved })
        await model.runningTask?.value
        #expect(model.state.submitRevision == 7)
    }

    /// The two network conditions the typed client names for mobile (ticket
    /// #62) keep the editor's promise unchanged — the draft and the submit
    /// revision survive, the failure is retryable, a retry resubmits both —
    /// under their own codes, and an address that does not answer during the
    /// open fails the open path with the same advice.
    @Test func offlineAndUnreachableFailuresKeepDraftAndRetry() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 6)

        let draft = edited(original, meaning: "Offline-safe meaning.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))
        client.failSave(PhraseMatchClientError.offline)
        #expect(await waitUntil { model.state.phase == .failed })
        await model.runningTask?.value

        #expect(model.state.draft == draft)
        let failure = try #require(model.state.failure)
        #expect(failure == LookupFailure(
            code: "offline",
            message: "You appear to be offline. Reconnect, then try again.",
            retryable: true
        ))
        #expect(model.state.submitRevision == 6)
        #expect(model.canSubmit)

        // The retry is an ordinary retry: same draft, same revision.
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let retry = try #require(client.saveCalls.last)
        #expect(retry.revision == 6)
        #expect(retry.content == draft)
        client.completeSave(makeFetchedCard(id: cardID, revision: 7, content: draft),
                            call: 1)
        #expect(await waitUntil { model.state.phase == .saved })
        await model.runningTask?.value

        // An address that does not answer during the *open* names the address
        // too, on the open path's own failed phase.
        let client2 = GatedCardEditClient()
        let model2 = CardEditViewModel(client: client2)
        model2.open(cardID: cardID)
        #expect(await waitForFetchCall(client2, count: 1))
        client2.failFetch(PhraseMatchClientError.unreachable)
        #expect(await waitUntil { model2.state.phase == .loadingFailed })
        await model2.runningTask?.value
        #expect(model2.state.failure == LookupFailure(
            code: "unreachable",
            message: "Could not find the PhraseMatch backend at its address. "
                + "Check the address, then try again.",
            retryable: true
        ))
        // The failed open is retryable in the UI sense too: the open path's
        // retry re-runs the fetch.
        model2.retryOpen()
        #expect(model2.state.phase == .loading)
        #expect(await waitForFetchCall(client2, count: 2))
        // The retried fetch is answered rather than left gated (index 1: the
        // failed open took index 0), so no fake request and no task holding
        // the model outlive the test.
        client2.completeFetch(makeFetchedCard(id: cardID, revision: 6, content: original),
                              call: 1)
        #expect(await waitUntil { model2.state.phase == .editing })
        await model2.runningTask?.value
    }

    /// Regression (PR 23 review finding 3, the editor's half of it): the
    /// typed client refuses a PUT body over the 32 KiB request cap before any
    /// request — asserted at the transport in
    /// `oversizedCardBodyIsRefusedBeforeTheRequest` — and the editor turns
    /// that into an understandable failure with the writer's input intact, the
    /// same promise it makes for a lost connection plus the advice that the
    /// fix is to shorten the text rather than try again.
    @Test func oversizedDraftFailsWithTheLimitNamedAndTheDraftKept() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                              cardID: cardID, revision: 1,
                                              content: makeOversizedContent())

        var huge = original
        huge.meaning = "A slightly corrected meaning."
        let body = try WireCoding.makeEncoder().encode(huge)
        // A card that breaks no field rule of §3 and is still unsendable.
        #expect(CardContentValidator.validate(huge,
                                              originalSource: original.source).isEmpty)
        #expect(body.count > PhraseMatchClient.maxRequestBodyBytes)

        model.save(draft: huge)
        #expect(model.state.phase == .saving)
        #expect(await waitForSaveCall(client, count: 1))
        // The client's rejection of the exact body it had just encoded.
        client.failSave(PhraseMatchClientError.requestBodyTooLarge(
            byteCount: body.count, limit: PhraseMatchClient.maxRequestBodyBytes))
        #expect(await waitUntil { model.state.phase == .failed })
        await model.runningTask?.value

        // The draft survives, and the message names the limit and the fix.
        #expect(model.state.draft == huge)
        #expect(model.state.submitRevision == 1)
        let failure = try #require(model.state.failure)
        #expect(failure.code == "payload_too_large")
        #expect(!failure.retryable,
                "resubmitting the same body would be refused the same way")
        #expect(failure.message.contains("32 KiB"),
                "the message must name the limit: \(failure.message)")
        #expect(failure.message.contains("draft is kept"),
                "the message must say the draft survives: \(failure.message)")
        // Save stays available so a shortened draft can be submitted.
        #expect(model.canSubmit)

        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 2, content: huge))
        await model.runningTask?.value
    }

    // MARK: Stale revision

    /// A stale revision does not replace the stored card and does not
    /// auto-resubmit: the conflict keeps the draft, offers the re-read
    /// current card for review, and the next submission is *explicit* —
    /// against the current revision (T-011 architect note, T-014
    /// acceptance).
    @Test func staleRevisionKeepsDraftAndRequiresExplicitResubmit() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 3)

        let draft = edited(original, meaning: "My corrected meaning.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))

        // The PUT hit a stale revision; the client re-read the current
        // card (now at revision 5) and throws the typed conflict.
        let current = makeFetchedCard(id: cardID, revision: 5,
                                      content: edited(original,
                                                      meaning: "Someone else's save."))
        client.failSave(PhraseMatchClientError.conflict(current: current.card))
        #expect(await waitUntil { model.state.phase == .conflict })
        await model.runningTask?.value

        // The draft is intact and the current card is offered for review.
        #expect(model.state.draft == draft)
        #expect(model.state.persistedForReview == current.card)
        #expect(model.state.submitRevision == 5)
        #expect(model.canSubmit)
        // No automatic resubmission: exactly one save call so far.
        #expect(client.saveCallCount == 1)

        // The explicit resubmission carries the draft against revision 5.
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let resubmit = try #require(client.saveCalls.last)
        #expect(resubmit.revision == 5)
        #expect(resubmit.content == draft)
        // The conflict resumed save continuation 0; the resubmission's is
        // index 1.
        client.completeSave(makeFetchedCard(id: cardID, revision: 6, content: draft),
                            call: 1)
        #expect(await waitUntil { model.state.phase == .saved })
        await model.runningTask?.value
        #expect(model.state.submitRevision == 6)
    }

    /// Regression (T-014 review round 1 MUST_FIX 4): a conflict whose
    /// re-read current card has *different list counts* (here: an extra
    /// German variant, then an extra usage note) blocks resubmission —
    /// the next PUT replaces the full content and the form cannot add,
    /// remove, or reorder entries — while the draft stays intact for
    /// manual recovery. A reload whose card matches the draft's structure
    /// unblocks the resubmission against its revision.
    @Test func conflictWithChangedListCountsBlocksResubmissionAndKeepsDraft()
    async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 3)

        let draft = edited(original, meaning: "My draft meaning.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))

        // The re-read current card carries a second German variant.
        var expanded = makeContent(meaning: "Someone else's expanded card.")
        expanded.targets[0].variants.append(
            CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                        register: "colloquial",
                        closenessNote: "Vivid but regional.",
                        example: "Er blies eine Fliege auf."))
        client.failSave(PhraseMatchClientError.conflict(
            current: makeFetchedCard(id: cardID, revision: 5,
                                     content: expanded).card))
        #expect(await waitUntil { model.state.phase == .conflict })
        await model.runningTask?.value

        // The draft is preserved for manual recovery and the changed card
        // is offered for review, but resubmission is blocked.
        #expect(model.state.draft == draft)
        #expect(model.state.persistedForReview?.revision == 5)
        #expect(model.state.submitRevision == 5)
        #expect(!model.structureMatchesPersisted)
        #expect(!model.canSubmit)

        // A blocked resubmission issues no request. The guard is
        // synchronous, so the call count is deterministic.
        model.save(draft: draft)
        #expect(client.saveCallCount == 1)

        // A reload whose card differs in *usage-note* count also blocks.
        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 2))
        var extraNote = edited(original, meaning: "Current text.")
        extraNote.usageNotes.append("A second usage note appeared.")
        client.completeFetch(makeFetchedCard(id: cardID, revision: 6,
                                             content: extraNote),
                             call: 1)
        #expect(await waitUntil { model.state.phase == .reloaded })
        await model.runningTask?.value
        #expect(!model.structureMatchesPersisted)
        #expect(!model.canSubmit)
        model.save(draft: draft)
        #expect(client.saveCallCount == 1)

        // A reload whose structure matches the draft's unblocks the
        // resubmission against the reloaded revision.
        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 3))
        client.completeFetch(
            makeFetchedCard(id: cardID, revision: 7,
                            content: edited(original,
                                            meaning: "Current text.")),
            call: 2)
        #expect(await waitUntil { model.state.phase == .reloaded })
        await model.runningTask?.value
        #expect(model.state.draft == draft)
        #expect(model.structureMatchesPersisted)
        #expect(model.canSubmit)

        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let resubmit = try #require(client.saveCalls.last)
        #expect(resubmit.revision == 7)
        #expect(resubmit.content == draft)

        // Resolve the last gated request before the test exits.
        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 8, content: draft))
        await model.runningTask?.value
    }

    /// Regression (T-014 review round 2 MUST_FIX 2, extended by round 3
    /// MUST_FIX 1): the list-count guard validates the *submitted* draft,
    /// not the previous `state.draft` — `canSubmit` alone checks the
    /// previous draft, so the first conflict retry could otherwise send a
    /// structurally changed draft and overwrite the stored card. A
    /// structurally different draft therefore issues **zero** additional
    /// PUTs while a comparison is on review, in `.conflict` and in
    /// `.failed` alike, while a text-only retry against the comparison's
    /// revision still goes through. A reload whose card matches the
    /// draft's structure re-enables submission against its revision.
    @Test func structureGuardStaysActiveAfterAFailedResubmission() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                              cardID: cardID, revision: 3)

        let draft = edited(original, meaning: "My draft meaning.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))

        // The conflict's re-read matches the draft's structure: a
        // text-only resubmission is allowed against its revision.
        let current = makeFetchedCard(id: cardID, revision: 5)
        client.failSave(PhraseMatchClientError.conflict(current: current.card))
        #expect(await waitUntil { model.state.phase == .conflict })
        await model.runningTask?.value
        #expect(model.state.persistedForReview != nil)
        #expect(model.canSubmit)

        // A structurally different draft is blocked *before* the PUT even
        // though the previous `state.draft` matched the comparison
        // (round 3 MUST_FIX 1): zero additional requests, and neither the
        // draft nor the phase changes.
        var expanded = draft
        expanded.targets[0].variants.append(
            CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                        register: "colloquial",
                        closenessNote: "Vivid but regional.",
                        example: "Er blies eine Fliege auf."))
        model.save(draft: expanded)
        #expect(client.saveCallCount == 1,
                "a structurally changed draft must not issue a PUT")
        #expect(model.state.draft == draft)
        #expect(model.state.phase == .conflict)

        // A text-only retry against the comparison's revision still works.
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let retry = try #require(client.saveCalls.last)
        #expect(retry.revision == 5)
        #expect(retry.content == draft)

        // The retry loses connectivity: `.failed` with the comparison
        // still on review and the draft retained.
        client.failSave(PhraseMatchClientError.transport("boom"), call: 1)
        #expect(await waitUntil { model.state.phase == .failed })
        await model.runningTask?.value
        #expect(model.state.persistedForReview == current.card)
        #expect(model.state.draft == draft)
        #expect(model.canSubmit)

        // The guard is still active in `.failed`: the structurally
        // different draft issues no further PUT.
        model.save(draft: expanded)
        #expect(client.saveCallCount == 2,
                "a structurally changed draft must not issue a PUT in .failed")

        // A reload whose card matches the draft's structure re-enables
        // submission against its revision.
        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 2))
        client.completeFetch(
            makeFetchedCard(id: cardID, revision: 6, content: draft),
            call: 1)
        #expect(await waitUntil { model.state.phase == .reloaded })
        await model.runningTask?.value
        #expect(model.state.draft == draft)
        #expect(model.canSubmit)

        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 3))
        let resubmit = try #require(client.saveCalls.last)
        #expect(resubmit.revision == 6)
        #expect(resubmit.content == draft)

        // Resolve the last gated request before the test exits.
        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 7, content: draft))
        await model.runningTask?.value
    }

    /// Regression (PR 23 review finding 1): the list-count guard is not a
    /// conflict-retry feature. On the *first* save nothing has been put on
    /// review — `persistedForReview` is nil — yet the PUT is still a complete
    /// replacement of the opened card, so appending a well-formed variant
    /// used to pass every client-side check and the backend accepted a
    /// structure the form cannot represent. Zero PUTs, and the draft is left
    /// exactly as it was.
    @Test func firstSaveRefusesADraftThatAddsAnEntryToTheOpenedCard() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                              cardID: cardID, revision: 1)

        var expanded = original
        expanded.targets[0].variants.append(
            CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                        register: "colloquial",
                        closenessNote: "Vivid but regional.",
                        example: "Er blies eine Fliege auf."))
        // Every *content* rule is satisfied: the appended entry is well
        // formed, unique, and within its caps, so validation alone would
        // have let this through — which is exactly what it used to.
        #expect(CardContentValidator.validate(expanded,
                                              originalSource: original.source).isEmpty)
        #expect(model.state.phase == .editing)

        model.save(draft: expanded)
        #expect(client.saveCallCount == 0,
                "a draft that adds an entry must not issue a PUT")
        #expect(model.state.phase == .editing,
                "the blocked draft must not change the editor's phase")
        #expect(model.state.draft == original,
                "the blocked draft must not replace the state's draft")
        #expect(model.state.submitRevision == 1)

        // Control: the same wording *rewritten into* the entry the opened
        // card already has — same counts, so the PUT still replaces exactly
        // the card the editor opened — is submitted against its revision.
        var rewritten = original
        rewritten.targets[0].variants[0].phrase = "eine Fliege zum Elefanten aufblasen"
        model.save(draft: rewritten)
        #expect(await waitForSaveCall(client, count: 1))
        let call = try #require(client.saveCalls.first)
        #expect(call.id == cardID)
        #expect(call.revision == 1)
        #expect(call.content == rewritten)

        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 2, content: rewritten))
        await model.runningTask?.value
    }

    /// `.conflict(current: nil)` (the re-read itself failed) keeps the
    /// draft but blocks submission until an *explicit* reload succeeds;
    /// the reloaded revision then carries the resubmission while the draft
    /// stays visible throughout (T-011 architect note, T-014 acceptance).
    @Test func conflictWithoutCurrentRequiresExplicitReloadBeforeResubmit() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 2)

        let draft = edited(original, meaning: "Draft that must survive.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))
        client.failSave(PhraseMatchClientError.conflict(current: nil))
        #expect(await waitUntil { model.state.phase == .conflict })
        await model.runningTask?.value

        // The draft survives; nothing is known about the current card, so
        // submission is blocked until an explicit reload.
        #expect(model.state.draft == draft)
        #expect(model.state.persistedForReview == nil)
        #expect(!model.canSubmit)
        #expect(model.canReload)

        // A save attempt while blocked issues no request. The guard is
        // synchronous — `save` returns without creating a task — so the
        // call count is deterministic without a fixed sleep (T-014
        // review round 1, nice-to-have).
        model.save(draft: draft)
        #expect(client.saveCallCount == 1)

        // The explicit reload fetches the current card (card and ETag
        // together) and keeps the draft visible.
        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 2))
        let reloaded = makeFetchedCard(id: cardID, revision: 7,
                                       content: edited(original,
                                                       meaning: "Current text."))
        client.completeFetch(reloaded, call: 1)
        #expect(await waitUntil { model.state.phase == .reloaded })
        await model.runningTask?.value

        #expect(model.state.draft == draft)
        #expect(model.state.persistedForReview == reloaded.card)
        #expect(model.state.submitRevision == 7)
        #expect(model.canSubmit)

        // The explicit resubmission carries the draft against the reloaded
        // revision.
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 2))
        let resubmit = try #require(client.saveCalls.last)
        #expect(resubmit.revision == 7)
        #expect(resubmit.content == draft)

        // Resolve the last gated request before the test exits and await
        // the operation's exit (T-014 review round 1, nice-to-have).
        client.drainRemainingGates(
            with: makeFetchedCard(id: cardID, revision: 8, content: draft))
        await model.runningTask?.value
    }

    /// A failed explicit reload keeps the draft and offers the reload
    /// again; the save stays blocked until a reload succeeds.
    @Test func reloadFailureKeepsDraftAndOffersRetry() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 1)

        let draft = edited(original, meaning: "Surviving draft.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))
        client.failSave(PhraseMatchClientError.conflict(current: nil))
        #expect(await waitUntil { model.state.phase == .conflict })

        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 2))
        client.failFetch(PhraseMatchClientError.timeout, call: 1)
        #expect(await waitUntil { model.state.phase == .reloadFailed })
        await model.runningTask?.value

        #expect(model.state.draft == draft)
        #expect(!model.canSubmit)
        let failure = try #require(model.state.failure)
        #expect(failure.code == "timeout")
        #expect(failure.retryable)

        // The reload can be retried and then unblocks the resubmission.
        model.reloadCurrent()
        #expect(await waitForFetchCall(client, count: 3))
        client.completeFetch(makeFetchedCard(id: cardID, revision: 9), call: 2)
        #expect(await waitUntil { model.state.phase == .reloaded })
        await model.runningTask?.value
        #expect(model.state.draft == draft)
        #expect(model.state.submitRevision == 9)
        #expect(model.canSubmit)
    }

    // MARK: Cancel

    /// Cancel leaves the persisted card alone: no save is issued, the
    /// state resets to idle, and a late result of an in-flight save cannot
    /// repaint (T-014 acceptance: "Cancel leaves the persisted card
    /// alone").
    @Test func cancelLeavesPersistedCardAlone() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 4)

        let draft = edited(original, meaning: "Unsaved correction.")
        model.save(draft: draft)
        #expect(await waitForSaveCall(client, count: 1))
        let inFlight = model.runningTask

        model.cancel()
        #expect(model.state.phase == .idle)
        #expect(model.state.draft == nil)

        // The gated save's late *success* lands after the cancel (the fake
        // does not observe Task cancellation) and must not repaint: the
        // state stays idle and no further request was made. Resume the
        // continuation first, then await the task's exit — awaiting the
        // operation provides the synchronization; `runSave`'s cancellation
        // guard runs before the task finishes (T-014 review round 1,
        // nice-to-have: no fixed sleep).
        client.completeSave(makeFetchedCard(id: cardID, revision: 5,
                                            content: draft))
        await inFlight?.value
        #expect(model.state.phase == .idle)
        #expect(client.saveCallCount == 1)
    }

    /// Cancelling a plain edit (no save in flight) issues no request at
    /// all.
    @Test func cancelWithoutSaveIssuesNoRequest() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        _ = try await openAndAwait(model, client: client,
                                   cardID: cardID, revision: 1)

        model.cancel()
        #expect(model.state.phase == .idle)
        #expect(client.saveCallCount == 0)
        #expect(client.fetchCallCount == 1)
    }

    // MARK: Call-count waits

    /// Ticket #103: the gated-client call-count waits poll the fake with a
    /// 30-second ceiling, and a shrunken ceiling is invisible to every
    /// other test — a promptly-recorded call returns `true` and a missing
    /// one `false` under a five-second timeout too. This test measures both
    /// wrappers so it fails if either timeout drops below 30 seconds: the
    /// client is never handed a request, so neither count is reached, and
    /// each wrapper must return `false` only after at least 30 seconds of
    /// its own measured wait. The two expiry waits run concurrently, so the
    /// test spends a single 30-second interval, and the request-free client
    /// leaves nothing gated to drain at cleanup.
    @Test func callCountWaitsCheckFirstAndExpireAtTheirMeasuredCeiling() async throws {
        let client = GatedCardEditClient()
        let clock = ContinuousClock()

        // The condition is checked before the first poll delay: an already
        // satisfied count returns `true` at once, not after the ceiling.
        let satisfied = clock.now
        #expect(await waitForFetchCall(client, count: 0))
        #expect(await waitForSaveCall(client, count: 0))
        #expect(clock.now - satisfied < .seconds(1))

        // Each task measures its own wait from just before the wrapper
        // call, so a wrapper whose timeout regressed below the ceiling
        // expires too early for its own elapsed assertion even while the
        // other wrapper still times out. MainActor isolation makes the two
        // waits share the interval: both suspend on `waitUntil`'s poll
        // sleep, so the wall clock advances only one ceiling.
        let fetchWait = Task<(Bool, Duration), Never> { @MainActor in
            let start = clock.now
            let reached = await waitForFetchCall(client, count: 1)
            return (reached, clock.now - start)
        }
        let saveWait = Task<(Bool, Duration), Never> { @MainActor in
            let start = clock.now
            let reached = await waitForSaveCall(client, count: 1)
            return (reached, clock.now - start)
        }

        let (fetchReached, fetchElapsed) = await fetchWait.value
        let (saveReached, saveElapsed) = await saveWait.value
        #expect(!fetchReached, "a fetch that is never recorded must expire, not hang")
        #expect(!saveReached, "a save that is never recorded must expire, not hang")
        #expect(fetchElapsed >= .seconds(30),
                "waitForFetchCall must keep polling to its 30-second ceiling")
        #expect(saveElapsed >= .seconds(30),
                "waitForSaveCall must keep polling to its 30-second ceiling")
    }

    // MARK: Validator

    /// The source travels verbatim: an edit that changes the source phrase
    /// or language is rejected (plan §3).
    @Test func sourceMustTravelVerbatim() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 1)

        var tampered = original
        tampered.source.phrase = "другая фраза"
        model.save(draft: tampered)
        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0)
        #expect(model.state.validationErrors.contains {
            $0.contains("source phrase")
        })
    }

    /// Regression (PR 23 review finding 4): "the source travels verbatim"
    /// means the *stored code points*, not a canonically equivalent spelling
    /// of them. Swift's string equality is Unicode canonical equivalence, so
    /// it calls the precomposed `ё` (U+0451) equal to `е` followed by a
    /// combining diaeresis (U+0435 U+0308) — while the backend compares the
    /// source phrase character for character, with normalization playing no
    /// role, and rejects the rewrite. Phrase and language are two separate
    /// rules there, so they are compared separately here too.
    @Test func canonicallyEquivalentSourceSpellingIsRejectedAsAnEdit() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        var stored = makeContent()
        stored.source.phrase = "\u{0451}жик в тумане"
        let original = try await openAndAwait(model, client: client,
                                              cardID: cardID, revision: 1,
                                              content: stored)

        // Swift's own equality is the one the guard must not rely on.
        #expect("е\u{0308}" == "\u{0451}")
        var decomposed = original
        decomposed.source.phrase = "е\u{0308}жик в тумане"
        #expect(decomposed.source == original.source,
                "the fixture depends on canonical equivalence hiding the rewrite")
        #expect(Array(decomposed.source.phrase.utf8) != Array(original.source.phrase.utf8),
                "the two spellings must differ in bytes")

        model.save(draft: decomposed)
        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0,
                "a rewritten source spelling must not reach the backend")
        #expect(model.state.validationErrors.contains {
            $0.contains("source phrase")
        })
        // The draft survives the rejection so the writer can undo the edit.
        #expect(model.state.draft == decomposed)

        // The other verbatim rule, reported on its own while the phrase
        // stays exactly as stored.
        var wrongLanguage = original
        wrongLanguage.source.language = "de"
        model.save(draft: wrongLanguage)
        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0)
        #expect(model.state.validationErrors.contains {
            $0.contains("source language")
        })
        #expect(!model.state.validationErrors.contains {
            $0.contains("source phrase")
        }, "a language change must not be reported as a phrase change")

        // Control: the stored spelling, unchanged, validates cleanly.
        #expect(CardContentValidator.validate(original,
                                              originalSource: original.source).isEmpty)
    }

    /// Control characters in single-line fields (phrase, register) are
    /// rejected; whitespace-only notes are rejected (plan §3).
    @Test func controlCharactersAndBlankNotesAreRejected() {
        var content = makeContent()
        content.targets[0].variants[0].register = "idi\nomatic"
        content.targets[1].variants[0].closenessNote = "\u{00A0} \n"
        let errors = CardContentValidator.validate(content,
                                                   originalSource: content.source)
        #expect(errors.contains { $0.contains("register") && $0.contains("control") })
        #expect(errors.contains { $0.contains("closeness note") && $0.contains("required") })

        // The same content without the defects validates cleanly.
        #expect(CardContentValidator.validate(makeContent(),
                                              originalSource: makeContent().source)
                .isEmpty)
    }

    /// Regression (T-014 review round 1 MUST_FIX 5): length limits count
    /// Unicode code points, not grapheme clusters. 160 combining sequences
    /// are 320 code points — the backend's unit ("above 160 Unicode
    /// characters", §4) — and exceed the 160-code-point phrase cap even
    /// though `String.count` would call them 160 characters.
    @Test func lengthLimitsCountCodePointsNotGraphemeClusters() {
        let phrase = String(repeating: "e\u{0301}", count: 160)
        #expect(phrase.count == 160) // grapheme clusters
        #expect(phrase.unicodeScalars.count == 320) // code points

        var overCap = makeContent()
        overCap.targets[1].variants[0].phrase = phrase
        let errors = CardContentValidator.validate(overCap,
                                                   originalSource: overCap.source)
        #expect(errors.contains {
            $0.contains("English variant 1 phrase") && $0.contains("at most 160")
        })

        // Exactly 160 code points is within the cap.
        var atCap = makeContent()
        atCap.targets[1].variants[0].phrase = String(repeating: "a", count: 160)
        #expect(!CardContentValidator.validate(atCap,
                                               originalSource: atCap.source)
            .contains { $0.contains("at most 160") })
    }

    /// Regression (T-014 review round 1 MUST_FIX 5): notes and examples
    /// are single-line fields for the backend too, and a control character
    /// in them is rejected locally instead of failing an identical round
    /// trip. U+0085 NEL is category Cc *and* White_Space, so the
    /// empty-after-normalization check alone would miss it in otherwise
    /// valid text.
    @Test func notesAndExamplesRejectControlCharacters() {
        var content = makeContent()
        content.meaning = "To blow up\u{0085} a trivial matter."
        content.targets[0].variants[0].example = "Ein Beispiel.\u{0007}"
        let errors = CardContentValidator.validate(content,
                                                   originalSource: content.source)
        #expect(errors.contains {
            $0.contains("Meaning") && $0.contains("control")
        })
        #expect(errors.contains {
            $0.contains("German variant 1 example") && $0.contains("control")
        })
    }

    /// Regression (T-014 review round 1 MUST_FIX 5): a stored source may
    /// legitimately carry a format character (Cf). The backend rejects
    /// only category Cc, so the verbatim-source check must not reject a
    /// valid stored source as uneditable.
    @Test func storedSourceWithFormatCharacterIsAccepted() {
        var content = makeContent()
        // ZWSP (U+200B), category Cf: allowed by the backend, and the
        // draft carries the stored source verbatim.
        content.source.phrase = "делать\u{200B} из мухи слона"
        let errors = CardContentValidator.validate(content,
                                                   originalSource: content.source)
        #expect(errors.isEmpty, "unexpected validation errors: \(errors)")
    }

    /// Regression (T-014 review round 2 MUST_FIX 3): whitespace is
    /// collapsed by Unicode scalars and the final NFC is applied after
    /// lowercasing, so a combining mark attached to a space survives —
    /// the backend preserves the mark. The character-based split dropped
    /// the mark together with the separator, which made "a \u{0301}b" and
    /// "a b" normalize alike: the test's name records that collision, which
    /// is what the mark's survival prevents. Whether two phrases are
    /// duplicates is the backend's verdict now, so nothing here asserts one.
    @Test func combiningMarkAttachedToSpaceIsNotADuplicate() {
        let marked = CardContentValidator.normalize("a \u{0301}b")
        let plain = CardContentValidator.normalize("a b")
        #expect(marked != plain)
        #expect(marked.unicodeScalars.contains("\u{0301}"),
                "the combining mark was dropped by normalization")
    }

    /// The canonical normalization follows plan §3 and the backend's
    /// documented sequence — NFC, collapsed Unicode whitespace (NBSP
    /// included), trimmed, root-lowercased, then NFC again: accents and
    /// е/ё distinctions survive while case and incidental whitespace do
    /// not.
    @Test func normalizationIsCanonical() {
        #expect(CardContentValidator.normalize("  Aus einer \u{00A0}Mücke  Elefanten machen ".precomposedStringWithCanonicalMapping)
                == "aus einer mücke elefanten machen")
        // ё is not folded to е (plan §3: keep the е/ё distinction).
        #expect(CardContentValidator.normalize("ЁЖ") != CardContentValidator.normalize("ЕЖ"))

        // T-014 review round 3 NICE_TO_HAVE: lowercasing `J` + combining
        // caron leaves `j` + U+030C decomposed — there is no composed
        // uppercase form — and only the final NFC pass composes it to
        // U+01F0 `ǰ`, exactly as the backend's `PhraseNormalization`
        // documents. Assert at the scalar level: one scalar, U+01F0.
        let composed = CardContentValidator.normalize("J\u{030C}")
        #expect(composed.unicodeScalars.map(\.value) == [0x01F0],
                "J + caron must normalize to the composed ǰ (U+01F0)")
        // Idempotence (the backend's documented property): the composed
        // result re-normalizes to itself.
        #expect(CardContentValidator.normalize(composed) == composed)
    }
}
