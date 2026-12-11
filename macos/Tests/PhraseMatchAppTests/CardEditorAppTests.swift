import AppKit
import Foundation
@testable import PhraseMatchCore
import Testing

@testable import PhraseMatchApp

// MARK: - T-014 review round 1 regressions (AppKit paths)

/// Offscreen regression checks for the card-correction editor's
/// AppKit-only paths (T-014 review round 1 MUST_FIX 1 + 2 + 6): the
/// save-routing between the lookup and history states, and the sheet
/// lifecycle. The core tests (`CardEditViewModelTests`) cover the view
/// model; these cover the wiring that only exists in `RootView` and
/// `CardEditorView`:
///
/// 1. A successful save applies to the state that holds the corrected
///    card — the open history card — and leaves an unrelated lookup
///    result alone (it used to repaint the lookup surface over whatever
///    it showed, and leave the history card stale).
/// 2. A save of the card the lookup surface retains updates that state,
///    so a return from History restores the *saved* revision instead of
///    the pre-save one.
/// 3. Dismissing the sheet pairs `beginSheet` with `endSheet`: the
///    parent is released, and the editor reopens as a sheet again.
///
/// The tests build the real `RootView`/`CardEditorView` stack inside an
/// offscreen `LookupPanel` (the same pattern as `PanelLayoutTests`) and
/// drive it through the view model and the controls, never showing a
/// window on screen.
@MainActor
@Suite struct CardEditorAppTests {

    /// Regression (MUST_FIX 1): saving a correction from the History card
    /// page updates the open history card to the saved revision, and the
    /// retained lookup result — a *different* card — is not replaced by
    /// the edited one.
    @Test func saveFromHistoryUpdatesHistoryCardAndLeavesLookupResultAlone()
    async throws {
        let cardIDA = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let cardIDB = UUID(uuidString: "8b7a6c5d-4e3f-2a1b-9c8d-7e6f5a4b3c2d")!
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)

        let cardA = Self.makeCard(id: cardIDA, revision: 1,
                                  meaning: "Lookup meaning A.")
        let cardB = Self.makeCard(id: cardIDB, revision: 1,
                                  meaning: "History meaning B.")
        let savedB = Self.makeCard(id: cardIDB, revision: 2,
                                   meaning: "Corrected meaning B.")

        let lookupVM = LookupViewModel(
            client: ImmediateCompleteLookupClient(card: cardA))
        let historyClient = ScriptedHistoryClient(
            historyResults: [.success(HistoryPage(
                items: [HistoryItem(id: "77", cardId: cardIDB,
                                    phrase: "выражение",
                                    sourceLanguage: "ru",
                                    lookedUpAt: epoch)],
                nextBefore: nil))],
            card: FetchedCard(card: cardB, etag: "\"1\""))
        let historyVM = HistoryViewModel(client: historyClient)
        let editClient = ScriptedCardEditClient(
            fetchResults: [.success(FetchedCard(card: cardB, etag: "\"1\""))],
            saveResults: [.success(FetchedCard(card: savedB, etag: "\"2\""))])
        let editVM = CardEditViewModel(client: editClient)

        let panel = Self.makePanel(
            with: RootView(viewModel: lookupVM,
                           historyViewModel: historyVM,
                           cardEditViewModel: editVM))

        // The lookup completes card A and keeps it.
        lookupVM.submit(phrase: "выражение а")
        await lookupVM.lookupTask?.value
        guard case .complete = lookupVM.state else {
            Issue.record("expected the fake lookup to complete, got \(lookupVM.state)")
            return
        }

        // Open History and select the card B row.
        panel.contentView?.layoutSubtreeIfNeeded()
        let rootView = try #require(panel.contentView as? RootView)
        rootView.historyButton.performClick(nil)
        await historyVM.runningListTask?.value
        let row = try #require(
            rootView.historyView.rowStack.arrangedSubviews.first as? NSButton)
        row.performClick(nil)
        await historyVM.runningCardTask?.value
        guard case .loaded(let selectedID, let selectedCard) = historyVM.cardState
        else {
            Issue.record("expected the selected card to load, got \(historyVM.cardState)")
            return
        }
        #expect(selectedID == cardIDB)

        // Edit card B from the history card page and save the correction.
        rootView.openCardEditor(for: selectedCard)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        var draft = try #require(editVM.state.draft)
        draft.meaning = "Corrected meaning B."
        editVM.save(draft: draft)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .saved)

        // The open history card now shows the saved revision (MUST_FIX
        // 1): it was stale before — the save only repainted the lookup
        // surface.
        guard case .loaded(let historyCardID, let historyCard) = historyVM.cardState
        else {
            Issue.record("expected the history card to stay loaded, got \(historyVM.cardState)")
            return
        }
        #expect(historyCardID == cardIDB)
        #expect(historyCard == savedB)

        // The lookup result — a different card — is untouched: saving
        // from History must not replace an unrelated lookup result.
        guard case .complete(let complete) = lookupVM.state else {
            Issue.record("expected the lookup to keep its card, got \(lookupVM.state)")
            return
        }
        #expect(complete.card == cardA)

        // Done dismisses the sheet and releases the parent window.
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        editorView.cancelButton.performClick(nil)
        #expect(panel.attachedSheet == nil,
                "Done should release the parent window")
    }

    /// Regression (MUST_FIX 1): saving the card the lookup surface
    /// retains updates the lookup *state*, so the current view shows the
    /// saved text and a return from History (`showLookupPage` re-renders
    /// `viewModel.state`) restores the saved revision instead of the
    /// pre-save one.
    @Test func saveUpdatesTheRetainedLookupResult() async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let cardA = Self.makeCard(id: cardID, revision: 1,
                                  meaning: "Original lookup meaning.")
        let savedA = Self.makeCard(id: cardID, revision: 2,
                                   meaning: "Corrected lookup meaning.")

        let lookupVM = LookupViewModel(
            client: ImmediateCompleteLookupClient(card: cardA))
        let editClient = ScriptedCardEditClient(
            fetchResults: [.success(FetchedCard(card: cardA, etag: "\"1\""))],
            saveResults: [.success(FetchedCard(card: savedA, etag: "\"2\""))])
        let editVM = CardEditViewModel(client: editClient)

        let panel = Self.makePanel(
            with: RootView(viewModel: lookupVM,
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: editVM))
        let rootView = try #require(panel.contentView as? RootView)

        lookupVM.submit(phrase: "выражение")
        await lookupVM.lookupTask?.value

        // Edit the retained card from the lookup surface and save.
        rootView.openCardEditor(for: cardA)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        var draft = try #require(editVM.state.draft)
        draft.meaning = "Corrected lookup meaning."
        editVM.save(draft: draft)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .saved)

        // The lookup state carries the saved revision at the saved
        // content — the state a return from History restores.
        guard case .complete(let complete) = lookupVM.state else {
            Issue.record("expected the lookup to complete, got \(lookupVM.state)")
            return
        }
        #expect(complete.card == savedA)
        #expect(complete.servedFrom == .stored)

        // Done dismisses the sheet.
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        editorView.cancelButton.performClick(nil)
        #expect(panel.attachedSheet == nil)
    }

    /// Regression (MUST_FIX 2 + 6): Cancel releases the parent window —
    /// `beginSheet` is paired with `endSheet` — and the editor can reopen
    /// as a sheet again, fetching the card anew. An `orderOut` alone left
    /// the parent holding the sheet.
    @Test func dismissingTheSheetReleasesTheParentAndAllowsReopen() async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let card = Self.makeCard(id: cardID, revision: 1,
                                 meaning: "Original meaning.")

        let editClient = ScriptedCardEditClient(
            fetchResults: [.success(FetchedCard(card: card, etag: "\"1\""))],
            saveResults: [.success(FetchedCard(card: card, etag: "\"1\""))])
        let editVM = CardEditViewModel(client: editClient)

        let panel = Self.makePanel(
            with: RootView(viewModel: LookupViewModel(client: nil),
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: editVM))
        let rootView = try #require(panel.contentView as? RootView)

        // Open: the editor attaches to the panel as a sheet.
        rootView.openCardEditor(for: card)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        let firstSheet = try #require(panel.attachedSheet,
                                      "the editor should attach as a sheet")
        #expect(firstSheet.contentView is CardEditorView)

        // Cancel releases the parent window.
        let editorView = try #require(firstSheet.contentView as? CardEditorView)
        editorView.cancelButton.performClick(nil)
        #expect(panel.attachedSheet == nil,
                "Cancel should release the parent window")
        #expect(editVM.state.phase == .idle)

        // The editor reopens as a sheet again, fetching the card anew.
        rootView.openCardEditor(for: card)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        #expect(panel.attachedSheet != nil,
                "the editor should reopen after being dismissed")
        #expect(editClient.fetchCallCount == 2,
                "reopening should re-fetch the card and its ETag")
    }
}

// MARK: - Fixtures and fakes

extension CardEditorAppTests {
    /// An offscreen panel hosting `rootView`, the same construction
    /// `PanelController.ensurePanel` applies. The window is never ordered
    /// on screen; the sheet bookkeeping is exercised offscreen.
    static func makePanel(with rootView: RootView) -> LookupPanel {
        let panel = LookupPanel(
            contentRect: NSRect(x: 0, y: 0, width: 360, height: 120),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        panel.contentView = rootView
        return panel
    }

    /// A card fixture that passes the client-side content validation:
    /// de/en targets, one ranked variant each, a warning on the German
    /// target, one usage note, and imagery origin.
    static func makeCard(id: UUID, revision: Int, meaning: String) -> CardEnvelope {
        CardEnvelope(
            id: id,
            revision: revision,
            updatedAt: Date(timeIntervalSince1970: 1_765_446_300),
            provenance: CardProvenance(origin: .generated,
                                       provider: "fake",
                                       model: "fake-deterministic",
                                       promptVersion: "poc-1"),
            content: CardContent(
                source: CardSource(phrase: "делать из мухи слона", language: "ru"),
                meaning: meaning,
                targets: [
                    CardTarget(language: "de",
                               variants: [CardVariant(
                                   phrase: "aus einer Mücke einen Elefanten machen",
                                   register: "idiomatic",
                                   closenessNote: "Closest counterpart.",
                                   example: "Ein Beispiel.")],
                               warnings: [CardWarning(phrase: "aus nichts etwas machen",
                                                      note: "Less idiomatic.")]),
                    CardTarget(language: "en",
                               variants: [CardVariant(
                                   phrase: "to make a mountain out of a molehill",
                                   register: "idiomatic",
                                   closenessNote: "Standard equivalent.",
                                   example: "An example.")],
                               warnings: []),
                ],
                usageNotes: ["Common in both languages."],
                origin: CardOrigin(status: "imagery",
                                   note: "Shared tall-tale imagery.")
            )
        )
    }
}

/// A `CardEditClient` that resolves every call immediately from a
/// scripted result list (the pattern `ScriptedHistoryClient` uses for
/// history), so the offscreen editor tests reach a settled state without
/// run-loop gates. Once the script runs out, the last entry repeats.
final class ScriptedCardEditClient: CardEditClient, @unchecked Sendable {
    private let lock = NSLock()
    private var fetchResults: [Result<FetchedCard, any Error>]
    private var saveResults: [Result<FetchedCard, any Error>]
    private var recordedFetchCalls: [UUID] = []
    private var recordedSaveCalls: [(id: UUID, revision: Int, content: CardContent)] = []
    private var nextFetch = 0
    private var nextSave = 0

    init(fetchResults: [Result<FetchedCard, any Error>],
         saveResults: [Result<FetchedCard, any Error>]) {
        precondition(!fetchResults.isEmpty && !saveResults.isEmpty)
        self.fetchResults = fetchResults
        self.saveResults = saveResults
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        let index = recordFetch(id)
        return try fetchResults[index].get()
    }

    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        let index = recordSave(id: id, revision: revision, content: content)
        return try saveResults[index].get()
    }

    private func recordFetch(_ id: UUID) -> Int {
        lock.lock()
        recordedFetchCalls.append(id)
        let index = min(nextFetch, fetchResults.count - 1)
        nextFetch += 1
        lock.unlock()
        return index
    }

    private func recordSave(id: UUID, revision: Int, content: CardContent) -> Int {
        lock.lock()
        recordedSaveCalls.append((id, revision, content))
        let index = min(nextSave, saveResults.count - 1)
        nextSave += 1
        lock.unlock()
        return index
    }

    var fetchCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedFetchCalls.count
    }

    var saveCalls: [(id: UUID, revision: Int, content: CardContent)] {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls
    }
}

/// A `LookupClient` that delivers one fixed `complete` event immediately
/// and ends the stream (the pattern `PanelLayoutTests` uses), so the
/// lookup surface holds a real card in an offscreen test without a server.
private final class ImmediateCompleteLookupClient: LookupClient {
    private let event: ServerEvent

    init(card: CardEnvelope) {
        event = .complete(CompleteEvent(card: card, servedFrom: .generated))
    }

    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            continuation.yield(event)
            continuation.finish()
        }
    }
}