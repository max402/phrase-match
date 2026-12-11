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

@MainActor
private func waitForFetchCall(_ client: GatedCardEditClient, count: Int) async -> Bool {
    await waitUntil { client.fetchCallCount >= count }
}

@MainActor
private func waitForSaveCall(_ client: GatedCardEditClient, count: Int) async -> Bool {
    await waitUntil { client.saveCallCount >= count }
}

/// Open the editor for `cardID` and wait until the fetched card arrives.
@MainActor
private func openAndAwait(_ model: CardEditViewModel,
                          client: GatedCardEditClient,
                          cardID: UUID,
                          revision: Int) async throws -> CardContent {
    model.open(cardID: cardID)
    #expect(await waitForFetchCall(client, count: 1))
    #expect(client.fetchCalls.last == cardID)
    let fetched = makeFetchedCard(id: cardID, revision: revision)
    client.completeFetch(fetched)
    #expect(await waitUntil { model.state.phase == .editing })
    await model.runningTask?.value
    return try #require(model.state.draft)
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
    }

    /// Duplicate normalized phrases within a target's variants are
    /// rejected using the canonical normalization (NFC, collapsed Unicode
    /// whitespace including NBSP, root-lowercased — plan §3), and a
    /// warning that duplicates a ranked variant is rejected too.
    @Test func duplicateDetectionUsesCanonicalNormalization() async throws {
        let client = GatedCardEditClient()
        let model = CardEditViewModel(client: client)
        let original = try await openAndAwait(model, client: client,
                                               cardID: cardID, revision: 1)

        // NBSP between the words and different case/spacing: the same
        // normalized phrase as the existing variant.
        var duplicate = original
        duplicate.targets[0].variants.append(
            CardVariant(phrase: "Aus einer \u{00A0}Mücke einen  elefanten machen",
                        register: "colloquial",
                        closenessNote: "Duplicate.",
                        example: "Another example."))
        model.save(draft: duplicate)
        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0)
        #expect(model.state.validationErrors.contains {
            $0.contains("Duplicate") && $0.contains("German")
        })

        // A warning duplicating a ranked variant is rejected.
        var warningClash = original
        warningClash.targets[1].warnings.append(
            CardWarning(phrase: "  To Make a MOUNTAIN out of a MOLEHILL ",
                        note: "Duplicates the ranked variant."))
        model.save(draft: warningClash)
        #expect(model.state.phase == .invalid)
        #expect(client.saveCallCount == 0)
        #expect(model.state.validationErrors.contains {
            $0.contains("duplicates a variant") && $0.contains("English")
        })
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

        // A save attempt while blocked issues no request.
        model.save(draft: draft)
        try? await Task.sleep(nanoseconds: 20_000_000)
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
        // continuation first, then await the task's exit.
        client.completeSave(makeFetchedCard(id: cardID, revision: 5,
                                            content: draft))
        await inFlight?.value
        try? await Task.sleep(nanoseconds: 50_000_000)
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
            $0.contains("source")
        })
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

    /// The canonical normalization follows plan §3: NFC, trimmed, Unicode
    /// whitespace collapsed (NBSP included), root-lowercased — while
    /// accents and е/ё distinctions survive.
    @Test func normalizationIsCanonical() {
        #expect(CardContentValidator.normalize("  Aus einer \u{00A0}Mücke  Elefanten machen ".precomposedStringWithCanonicalMapping)
                == "aus einer mücke elefanten machen")
        // ё is not folded to е (plan §3: keep the е/ё distinction).
        #expect(CardContentValidator.normalize("ЁЖ") != CardContentValidator.normalize("ЕЖ"))
    }
}
