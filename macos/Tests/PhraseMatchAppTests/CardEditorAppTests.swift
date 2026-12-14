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
/// Serialized like the core suites: the offscreen AppKit tests each own
/// a panel, a sheet, and main-actor view-model tasks, and concurrent
/// runs of this suite intermittently stalled a test's `await` on its
/// view-model task while the runner exited without reporting it (T-014
/// review round 2, observed on the CLT swift-testing 2403 toolchain).
///
/// The whole suite no longer depends on its declaration order (T-014
/// review round 3 MUST_FIX 3, extended suite-wide by T-011d): every test
/// dispatches the controls' configured AppKit actions with
/// `sendAction(_:to:)` instead of `performClick` — no offscreen click
/// loop, no residue that stalls the *next* test's view-model awaits —
/// and releases the sheet on every exit path via `defer`, so an early
/// `#require` return cannot leave one attached either.
@MainActor
@Suite(.serialized) struct CardEditorAppTests {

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

        // Open History and select the card B row. Every control is driven
        // through its configured AppKit action (no offscreen click loop),
        // and the sheet — once attached — is released on *every* exit
        // path, so an early `#require` return cannot leave residue for
        // the next test.
        panel.contentView?.layoutSubtreeIfNeeded()
        let rootView = try #require(panel.contentView as? RootView)
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }
        #expect(Self.dispatchAction(of: rootView.historyButton))
        await historyVM.runningListTask?.value
        let row = try #require(
            rootView.historyView.rowStack.arrangedSubviews.first as? NSButton)
        #expect(Self.dispatchAction(of: row))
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

        // The correction the app actually submitted (PR 23 review finding
        // 5): the fake answers with the scripted corrected card whatever the
        // request holds, so asserting the recorded call — card B's ID, the
        // revision it was opened at, and the full edited content — is what
        // keeps the saved-revision assertions below from passing on the
        // original text.
        var submitted = cardB.content
        submitted.meaning = "Corrected meaning B."
        let saveCalls = editClient.saveCalls
        #expect(saveCalls.count == 1,
                "one Save, one PUT: \(saveCalls.count)")
        let call = try #require(saveCalls.first)
        #expect(call.id == cardIDB)
        #expect(call.revision == 1)
        #expect(call.content == submitted)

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

        // Done dismisses the sheet through its configured action and
        // releases the parent window; the `defer` above is the safety net
        // for every other exit path.
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        #expect(Self.dispatchAction(of: editorView.cancelButton))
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
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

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

        // The body the correction actually went out with (PR 23 review
        // finding 5): the fake answers with `savedA` whatever it is handed,
        // so the recorded call is what proves the edit was submitted rather
        // than the card that was already stored.
        var submitted = cardA.content
        submitted.meaning = "Corrected lookup meaning."
        let saveCalls = editClient.saveCalls
        #expect(saveCalls.count == 1,
                "one Save, one PUT: \(saveCalls.count)")
        let call = try #require(saveCalls.first)
        #expect(call.id == cardID)
        #expect(call.revision == 1)
        #expect(call.content == submitted)

        // The lookup state carries the saved revision at the saved
        // content — the state a return from History restores.
        guard case .complete(let complete) = lookupVM.state else {
            Issue.record("expected the lookup to complete, got \(lookupVM.state)")
            return
        }
        #expect(complete.card == savedA)
        #expect(complete.servedFrom == .stored)

        // Done dismisses the sheet through its configured action; the
        // `defer` above is the safety net for every other exit path.
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        #expect(Self.dispatchAction(of: editorView.cancelButton))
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
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

        // Open: the editor attaches to the panel as a sheet.
        rootView.openCardEditor(for: card)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        let firstSheet = try #require(panel.attachedSheet,
                                      "the editor should attach as a sheet")
        #expect(firstSheet.contentView is CardEditorView)

        // Cancel releases the parent window, through the control's
        // configured action; the `defer` above covers every other exit
        // path, including the reopened sheet left attached at the end.
        let editorView = try #require(firstSheet.contentView as? CardEditorView)
        #expect(Self.dispatchAction(of: editorView.cancelButton))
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

    // MARK: - T-014 review round 2 regressions

    /// Regression (T-014 review round 2 MUST_FIX 2): a conflict
    /// resubmission that fails validation (`.invalid`) or loses
    /// connectivity (`.failed`) keeps the persisted comparison visible
    /// below the form, and the draft stays visible in the form fields.
    /// The view used to hide the review outside `.conflict`/`.reloaded`,
    /// losing the very values the user is resubmitting against.
    @Test func failedConflictRetryKeepsDraftAndComparisonVisible() async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let original = Self.makeCard(id: cardID, revision: 1,
                                     meaning: "Original meaning.")
        let current = Self.makeCard(id: cardID, revision: 2,
                                    meaning: "Someone else's save.")

        let editClient = ScriptedCardEditClient(
            fetchResults: [.success(FetchedCard(card: original, etag: "\"1\""))],
            saveResults: [
                .failure(PhraseMatchClientError.conflict(current: current)),
                .failure(PhraseMatchClientError.transport("boom")),
            ])
        let editVM = CardEditViewModel(client: editClient)
        let panel = Self.makePanel(
            with: RootView(viewModel: LookupViewModel(client: nil),
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: editVM))
        let rootView = try #require(panel.contentView as? RootView)
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

        rootView.openCardEditor(for: original)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        let meaningField = try #require(editorView.meaningField)

        // The retries are driven through the view model, with the form
        // field kept in sync: `realEditAndSaveButtonsDriveTheCorrection`
        // is the test that drives the real **Save** button. An in-sheet
        // `performClick` that leaves the sheet open intermittently froze
        // the *next* test's click-dispatched editor open on this
        // toolchain (observed on the CLT swift-testing 2403 runtime), so
        // this test avoids that click while keeping the form's visible
        // draft identical to the submitted one.
        func submitFromForm(_ meaning: String) async throws {
            meaningField.stringValue = meaning
            var draft = try #require(editVM.state.draft)
            draft.meaning = meaning
            editVM.save(draft: draft)
            await editVM.runningTask?.value
        }

        // The first resubmission hits a stale revision: the comparison is
        // on review below the form.
        try await submitFromForm("My corrected meaning.")
        #expect(editVM.state.phase == .conflict)
        #expect(!editorView.reviewStack.isHidden)

        func assertDraftAndComparisonVisible(expectedDraft: String) {
            #expect(!editorView.reviewStack.isHidden,
                    "the persisted comparison disappeared after the failed retry")
            let reviewTexts = editorView.reviewStack.arrangedSubviews.compactMap {
                ($0 as? NSTextField)?.stringValue
            }
            #expect(reviewTexts.contains { $0.contains("Someone else's save.") },
                    "the review no longer shows the persisted meaning: \(reviewTexts)")
            #expect(meaningField.stringValue == expectedDraft,
                    "the draft disappeared from the form")
        }

        // The retry fails validation: the comparison and the draft stay
        // visible.
        try await submitFromForm("   ")
        #expect(editVM.state.phase == .invalid)
        assertDraftAndComparisonVisible(expectedDraft: "   ")

        // A retry that loses connectivity keeps both visible too.
        try await submitFromForm("Back to a valid draft.")
        #expect(editVM.state.phase == .failed)
        assertDraftAndComparisonVisible(expectedDraft: "Back to a valid draft.")

        // Done dismisses the sheet through its configured action; the
        // `defer` above is the safety net for every other exit path.
        #expect(Self.dispatchAction(of: editorView.cancelButton))
        #expect(panel.attachedSheet == nil)
    }

    /// A provisional result exposes no edit action (T-014 acceptance: no
    /// editor opens for a preview). The completed-card surface in
    /// `realEditAndSaveButtonsDriveTheCorrection` is the control that
    /// makes this assertion non-vacuous: the same lookup surface does
    /// expose the **Edit…** button once a card completes.
    @Test func provisionalResultExposesNoEditAction() async throws {
        let lookupVM = LookupViewModel(client: PreviewOnlyLookupClient())
        let panel = Self.makePanel(
            with: RootView(viewModel: lookupVM,
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: CardEditViewModel(client: nil)))
        let rootView = try #require(panel.contentView as? RootView)

        lookupVM.submit(phrase: "выражение")
        var settled = false
        let deadline = ContinuousClock.now + .seconds(5)
        while ContinuousClock.now < deadline {
            if case .provisional = lookupVM.state { settled = true; break }
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        #expect(settled, "the fake lookup should reach its provisional state")

        #expect(Self.findButton(in: rootView.resultCardView, title: "Edit…") == nil,
                "a provisional result must not expose an edit action")

        lookupVM.cancel()
    }

    /// Regression (T-014 review round 2 nice-to-have, extended by PR 23
    /// review finding 2): a long validation report must not hide a problem
    /// the writer has to fix. The short line beside **Save** is bounded, the
    /// form's scroll viewport keeps a usable height instead of being squeezed
    /// away by the status area, and every problem — the last one included —
    /// is a line of the report inside the scrollable form that scrolls into
    /// view. Before the fix the whole report was the capped label beside
    /// **Save**, so every problem past that cap was clipped out of existence:
    /// unreachable by any amount of scrolling.
    @Test func longValidationErrorListKeepsTheFormScrollable() async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let card = Self.makeRoomyCard(id: cardID, revision: 1,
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
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

        rootView.openCardEditor(for: card)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)

        // A draft with a defect in every text field and none in any count:
        // meaning, every phrase, register, note, example, usage note, and the
        // origin note. The card's lists are already full enough
        // (`makeRoomyCard`) because adding an entry would stop at the
        // structure guard instead of reaching validation (PR 23 review
        // finding 1).
        var bad = try #require(editVM.state.draft)
        bad.meaning = ""
        bad.usageNotes = Array(repeating: "", count: bad.usageNotes.count)
        for index in bad.targets.indices {
            var target = bad.targets[index]
            for variantIndex in target.variants.indices {
                target.variants[variantIndex].phrase = ""
                target.variants[variantIndex].register = ""
                target.variants[variantIndex].closenessNote = ""
                target.variants[variantIndex].example = ""
            }
            for warningIndex in target.warnings.indices {
                target.warnings[warningIndex].phrase = ""
                target.warnings[warningIndex].note = ""
            }
            bad.targets[index] = target
        }
        bad.origin.note = ""
        editVM.save(draft: bad)
        #expect(editVM.state.phase == .invalid)
        let errors = editVM.state.validationErrors
        #expect(errors.count >= 20,
                "the fixture should produce a long error list, got \(errors.count)")

        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        panel.displayIfNeeded()
        editorWindow.layoutIfNeeded()
        editorView.layoutSubtreeIfNeeded()

        // Beside **Save**: the short pointer, bounded so the viewport keeps
        // its height.
        #expect(!editorView.validationLabel.isHidden,
                "the validation errors are not shown")
        #expect(editorView.validationLabel.stringValue
                == CardEditorView.validationSummary(problemCount: errors.count),
                "the note beside Save is not the short summary: \(editorView.validationLabel.stringValue)")
        #expect(editorView.validationLabel.frame.height
                <= CardEditorView.maximumStatusMessageHeight + 0.5,
                "the validation area is unbounded: \(editorView.validationLabel.frame.height)")
        // The form keeps a usable, scrollable viewport: the status area
        // did not squeeze it away.
        #expect(editorView.scrollView.frame.height >= 100,
                "the status area squeezed the form's viewport: \(editorView.scrollView.frame.height)")

        // In the scrollable form: the report in full, one line per problem.
        #expect(!editorView.validationReportStack.isHidden,
                "the full report is not shown in the form")
        let reportTexts = editorView.validationReportStack.arrangedSubviews.compactMap {
            ($0 as? NSTextField)?.stringValue
        }
        for problem in errors {
            #expect(reportTexts.contains("• \(problem)"),
                    "the report does not carry every problem: missing \(problem)")
        }

        // And the final problem is reachable. The document is taller than
        // the viewport, so the whole report cannot show at once; scrolling
        // has to bring its last line in.
        let clip = editorView.scrollView.contentView
        let document = try #require(editorView.scrollView.documentView)
        #expect(document.frame.height > clip.bounds.height + 0.5,
                "the fixture should overflow the viewport: document \(document.frame.height), viewport \(clip.bounds.height)")
        let lastProblem = try #require(errors.last)
        let lastLine = try #require(
            editorView.validationReportStack.arrangedSubviews
                .compactMap { $0 as? NSTextField }
                .first { $0.stringValue == "• \(lastProblem)" },
            "the final problem has no line of its own in the report")
        let lineInDocument = lastLine.convert(lastLine.bounds, to: document)
        #expect(lineInDocument.height > 0,
                "the final problem's line collapsed: \(lineInDocument)")
        // Start at the top of the form, where a rejected save leaves the
        // viewport: the final problem has to be below the fold there, so
        // reaching it really does take the scrolling the fix offers rather
        // than being already in view.
        clip.scroll(to: NSPoint(x: 0, y: 0))
        editorView.layoutSubtreeIfNeeded()
        let atTopOfForm = lastLine.convert(lastLine.bounds, to: clip)
        #expect(atTopOfForm.minY >= clip.bounds.maxY - 0.5,
                "the final problem should start below the fold at the top of the form: line \(atTopOfForm), viewport \(clip.bounds)")
        clip.scroll(to: NSPoint(x: 0,
                                y: lineInDocument.midY - clip.bounds.height / 2))
        editorView.layoutSubtreeIfNeeded()
        let lineInViewport = lastLine.convert(lastLine.bounds, to: clip)
        #expect(lineInViewport.intersects(clip.bounds),
                "the final problem is unreachable in the viewport: line \(lineInViewport), viewport \(clip.bounds)")
    }

    /// Regression (T-014 review round 2, nice-to-have): the real controls
    /// drive the correction — the History card page's **Edit…** button
    /// opens the editor for the selected card, and the editor's **Save**
    /// button submits the form's current values. The earlier tests drove
    /// the view model directly and bypassed both buttons.
    ///
    /// Order-independent (T-014 review round 3 MUST_FIX 3): the controls'
    /// configured AppKit actions are dispatched with `sendAction(_:to:)`
    /// — the offscreen `performClick` loop left
    /// a residue on the CLT swift-testing 2403 toolchain under which the
    /// *next* test's view-model awaits stalled and the process exited
    /// without reporting it — and the sheet is released on every exit
    /// path, so an early `#require` return cannot leave one attached.
    @Test func realEditAndSaveButtonsDriveTheCorrection() async throws {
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
        lookupVM.submit(phrase: "выражение")
        await lookupVM.lookupTask?.value
        guard case .complete = lookupVM.state else {
            Issue.record("expected the fake lookup to complete, got \(lookupVM.state)")
            return
        }

        // Open History and select the card B row. Every control is driven
        // through its configured AppKit action (no offscreen click loop),
        // and the sheet — once attached — is released on *every* exit
        // path, so an early `#require` return cannot leave residue for
        // the next test (T-014 review round 3 MUST_FIX 3).
        panel.contentView?.layoutSubtreeIfNeeded()
        let rootView = try #require(panel.contentView as? RootView)
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }
        #expect(Self.dispatchAction(of: rootView.historyButton))
        await historyVM.runningListTask?.value
        let row = try #require(
            rootView.historyView.rowStack.arrangedSubviews.first as? NSButton)
        #expect(Self.dispatchAction(of: row))
        await historyVM.runningCardTask?.value
        guard case .loaded(let selectedID, let selectedCard) = historyVM.cardState
        else {
            Issue.record("expected the selected card to load, got \(historyVM.cardState)")
            return
        }
        #expect(selectedID == cardIDB)

        // The History card page's real **Edit…** button opens the editor
        // for the selected card.
        let editButton = try #require(
            Self.findButton(in: rootView.historyView.resultCardView, title: "Edit…"),
            "the history card page should expose an Edit… control")
        #expect(Self.dispatchAction(of: editButton),
                "the Edit… control should dispatch its configured action")
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        #expect(editVM.state.draft == selectedCard.content)

        // The editor's real **Save** button submits the form's current
        // values: correct the meaning through the form field, then
        // dispatch the button's configured action.
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        let meaningField = try #require(editorView.meaningField)
        meaningField.stringValue = "Corrected meaning B."
        #expect(editorView.saveButton.isEnabled)
        #expect(Self.dispatchAction(of: editorView.saveButton),
                "the Save control should dispatch its configured action")
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .saved)

        // What the **Save** button actually put on the wire (PR 23 review
        // finding 5): the fake returns the scripted corrected card whatever
        // the request body holds, so without this assertion the test would
        // still pass if the button had submitted the *original* text. Exactly
        // one call, against card B at the revision the editor opened it at,
        // carrying the form's complete edited content.
        var submitted = cardB.content
        submitted.meaning = "Corrected meaning B."
        let saveCalls = editClient.saveCalls
        #expect(saveCalls.count == 1,
                "one Save, one PUT: \(saveCalls.count)")
        let call = try #require(saveCalls.first)
        #expect(call.id == cardIDB)
        #expect(call.revision == 1)
        #expect(call.content == submitted,
                "the PUT body is not the form's edited content")
        #expect(call.content.meaning == "Corrected meaning B.")

        // The save applied through the real controls: the open history
        // card shows the saved revision.
        guard case .loaded(_, let historyCard) = historyVM.cardState else {
            Issue.record("expected the history card to stay loaded, got \(historyVM.cardState)")
            return
        }
        #expect(historyCard == savedB)

        // Done dismisses the sheet through its configured action; the
        // `defer` above is the safety net for every other exit path.
        #expect(Self.dispatchAction(of: editorView.cancelButton))
        #expect(panel.attachedSheet == nil)
    }

    // MARK: - T-014 review round 3 regressions

    /// Regression (T-014 review round 3 MUST_FIX 2): the entry-count
    /// warning appears only when the persisted comparison's list
    /// structure *actually* mismatches the draft. A failed reload with
    /// matching counts used to show it too — advising the user to close
    /// the editor and abandon a draft that was fine — because the check
    /// was `!canSubmit`, and `.reloadFailed` disables Save regardless of
    /// structure.
    @Test func failedReloadWithMatchingStructureDoesNotAdviseReopening()
    async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let original = Self.makeCard(id: cardID, revision: 1,
                                     meaning: "Original meaning.")
        let current = Self.makeCard(id: cardID, revision: 2,
                                    meaning: "Someone else's save.")

        let editClient = ScriptedCardEditClient(
            fetchResults: [
                .success(FetchedCard(card: original, etag: "\"1\"")),
                .failure(PhraseMatchClientError.transport("reload boom")),
            ],
            saveResults: [
                .failure(PhraseMatchClientError.conflict(current: current)),
            ])
        let editVM = CardEditViewModel(client: editClient)
        let panel = Self.makePanel(
            with: RootView(viewModel: LookupViewModel(client: nil),
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: editVM))
        let rootView = try #require(panel.contentView as? RootView)
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

        rootView.openCardEditor(for: original)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)

        // A text-only edit hits a stale revision; the comparison is on
        // review with counts that match the draft's.
        var draft = try #require(editVM.state.draft)
        draft.meaning = "My corrected meaning."
        editVM.save(draft: draft)
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .conflict)
        #expect(editVM.structureMatchesPersisted)

        // The explicit reload fails; the counts still match and Save is
        // disabled by the *phase*, not by a structure mismatch.
        editVM.reloadCurrent()
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .reloadFailed)
        #expect(editVM.structureMatchesPersisted)
        #expect(!editVM.canSubmit)

        // The failure is shown — without the entry-count warning, whose
        // "close the editor and reopen" advice would be wrong here.
        #expect(!editorView.errorLabel.isHidden)
        #expect(editorView.errorLabel.stringValue
                .contains("Could not reach the PhraseMatch backend"),
                "the reload failure is not shown: \(editorView.errorLabel.stringValue)")
        #expect(!editorView.errorLabel.stringValue
                .contains(CardEditorView.structureMismatchNote),
                "the mismatch warning must not appear when the counts match")

        // Control: with a genuinely mismatched comparison, the same
        // failure *does* carry the warning — the condition is the actual
        // structure mismatch, not every `!canSubmit`.
        var expanded = Self.makeCard(id: cardID, revision: 2,
                                     meaning: "Someone else's expanded card.")
        expanded.content.targets[0].variants.append(
            CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                        register: "colloquial",
                        closenessNote: "Vivid but regional.",
                        example: "Er blies eine Fliege auf."))
        let mismatchClient = ScriptedCardEditClient(
            fetchResults: [
                .success(FetchedCard(card: original, etag: "\"1\"")),
                .failure(PhraseMatchClientError.transport("reload boom")),
            ],
            saveResults: [
                .failure(PhraseMatchClientError.conflict(current: expanded)),
            ])
        let mismatchVM = CardEditViewModel(client: mismatchClient)
        let mismatchPanel = Self.makePanel(
            with: RootView(viewModel: LookupViewModel(client: nil),
                           historyViewModel: HistoryViewModel(client: nil),
                           cardEditViewModel: mismatchVM))
        let mismatchRoot = try #require(mismatchPanel.contentView as? RootView)
        defer {
            if mismatchPanel.attachedSheet != nil {
                mismatchRoot.dismissCardEditor()
            }
        }
        mismatchRoot.openCardEditor(for: original)
        await mismatchVM.runningTask?.value
        #expect(mismatchVM.state.phase == .editing)
        let mismatchWindow = try #require(mismatchPanel.attachedSheet)
        let mismatchEditor = try #require(
            mismatchWindow.contentView as? CardEditorView)

        var mismatchDraft = try #require(mismatchVM.state.draft)
        mismatchDraft.meaning = "My corrected meaning."
        mismatchVM.save(draft: mismatchDraft)
        await mismatchVM.runningTask?.value
        #expect(mismatchVM.state.phase == .conflict)
        #expect(!mismatchVM.structureMatchesPersisted)

        mismatchVM.reloadCurrent()
        await mismatchVM.runningTask?.value
        #expect(mismatchVM.state.phase == .reloadFailed)
        #expect(!mismatchEditor.errorLabel.isHidden)
        #expect(mismatchEditor.errorLabel.stringValue
                .contains(CardEditorView.structureMismatchNote),
                "a genuine mismatch must still show the warning: \(mismatchEditor.errorLabel.stringValue)")
    }

    // MARK: - PR 23 review round 1 regression (the reads after a save)

    /// Regression (PR 23 review round 1, AC5): a correction has to reach the
    /// *reads*, not only the surface that submitted it. Every other save test
    /// here asserts against cards its fakes scripted independently of the
    /// request — the lookup and history fakes return fixed cards whatever the
    /// save did — so a regression that answered a later lookup, or a reopened
    /// history row, with the **original** revision passed them all.
    ///
    /// One in-memory store sits behind all three clients here, so the second
    /// lookup of the phrase and a fresh selection of the original history row
    /// can only report revision 2 if the save actually persisted it: `saveCard`
    /// checks the card ID and the expected revision, stores the submitted
    /// content at the next revision, and returns the stored card, and both reads
    /// return the store's current state. The controls are driven as everywhere
    /// in this suite — `sendAction(_:to:)` — and the sheet is released on every
    /// exit path with `defer`.
    @Test func saveUpdatesFreshLookupAndReopenedHistory() async throws {
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let phrase = "выражение"
        let original = Self.makeCard(id: cardID, revision: 1,
                                     meaning: "Original meaning.")

        // Revision 1, and the submission that references it.
        let store = SharedCardStore(
            seed: original,
            page: HistoryPage(
                items: [HistoryItem(id: "77", cardId: cardID, phrase: phrase,
                                    sourceLanguage: "ru", lookedUpAt: epoch)],
                nextBefore: nil))

        let lookupVM = LookupViewModel(client: store)
        let historyVM = HistoryViewModel(client: store)
        let editVM = CardEditViewModel(client: store)

        let panel = Self.makePanel(
            with: RootView(viewModel: lookupVM,
                           historyViewModel: historyVM,
                           cardEditViewModel: editVM))
        panel.contentView?.layoutSubtreeIfNeeded()
        let rootView = try #require(panel.contentView as? RootView)
        defer {
            if panel.attachedSheet != nil {
                rootView.dismissCardEditor()
            }
        }

        // The first lookup serves the seeded revision.
        lookupVM.submit(phrase: phrase)
        await lookupVM.lookupTask?.value
        guard case .complete(let first) = lookupVM.state else {
            Issue.record("expected the seeded card, got \(lookupVM.state)")
            return
        }
        #expect(first.card.id == cardID)
        #expect(first.card.revision == 1)
        #expect(first.card.content.meaning == "Original meaning.")

        // History, then the seeded row: the card page opens at revision 1.
        #expect(Self.dispatchAction(of: rootView.historyButton))
        await historyVM.runningListTask?.value
        let row = try #require(
            rootView.historyView.rowStack.arrangedSubviews.first as? NSButton)
        #expect(Self.dispatchAction(of: row))
        await historyVM.runningCardTask?.value
        guard case .loaded(let selectedID, let selectedCard) = historyVM.cardState
        else {
            Issue.record("expected the selected card to load, got \(historyVM.cardState)")
            return
        }
        #expect(selectedID == cardID)
        #expect(selectedCard.revision == 1)

        // The real Edit… and Save controls make the correction.
        let editButton = try #require(
            Self.findButton(in: rootView.historyView.resultCardView, title: "Edit…"),
            "the history card page should expose an Edit… control")
        #expect(Self.dispatchAction(of: editButton),
                "the Edit… control should dispatch its configured action")
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .editing)
        #expect(editVM.state.submitRevision == 1)
        let editorWindow = try #require(panel.attachedSheet)
        let editorView = try #require(editorWindow.contentView as? CardEditorView)
        let meaningField = try #require(editorView.meaningField)
        meaningField.stringValue = "Corrected meaning."
        #expect(editorView.saveButton.isEnabled)
        #expect(Self.dispatchAction(of: editorView.saveButton),
                "the Save control should dispatch its configured action")
        await editVM.runningTask?.value
        #expect(editVM.state.phase == .saved)

        // What the store was asked to do, and what it ended up holding: one PUT,
        // the card's ID at the revision the editor opened it at, the form's
        // edited text, and the store carrying that text one revision on.
        let saveCalls = store.saveCalls
        #expect(saveCalls.count == 1, "one Save, one PUT: \(saveCalls.count)")
        let call = try #require(saveCalls.first)
        #expect(call.id == cardID)
        #expect(call.revision == 1)
        #expect(call.content.meaning == "Corrected meaning.")
        #expect(store.storedCard.revision == 2)
        #expect(store.storedCard.content.meaning == "Corrected meaning.")

        // Done dismisses the sheet through its configured action; the `defer`
        // above is the safety net for every other exit path.
        #expect(Self.dispatchAction(of: editorView.cancelButton))
        #expect(panel.attachedSheet == nil)

        // Back to the lookup page and the *same phrase again*: a later lookup of
        // the key now serves the saved revision and the saved text.
        #expect(Self.dispatchAction(of: rootView.historyView.backButton))
        lookupVM.submit(phrase: phrase)
        await lookupVM.lookupTask?.value
        guard case .complete(let repeated) = lookupVM.state else {
            Issue.record("expected the repeated lookup to complete, got \(lookupVM.state)")
            return
        }
        #expect(repeated.card.id == cardID)
        #expect(repeated.card.revision == 2,
                "a later lookup of the key must serve the saved revision")
        #expect(repeated.card.content.meaning == "Corrected meaning.")

        // The same through the history path: reopening History and selecting the
        // original row resolves it to the saved revision rather than the revision
        // the submission happened at.
        #expect(Self.dispatchAction(of: rootView.historyButton))
        await historyVM.runningListTask?.value
        let reopenedRow = try #require(
            rootView.historyView.rowStack.arrangedSubviews.first as? NSButton)
        #expect(Self.dispatchAction(of: reopenedRow))
        await historyVM.runningCardTask?.value
        guard case .loaded(_, let reopenedCard) = historyVM.cardState else {
            Issue.record("expected the reopened card to load, got \(historyVM.cardState)")
            return
        }
        #expect(reopenedCard.id == cardID)
        #expect(reopenedCard.revision == 2,
                "the reopened history row must resolve to the saved revision")
        #expect(reopenedCard.content.meaning == "Corrected meaning.")

        // The fake really does enforce the precondition it mirrors — otherwise
        // the assertions above would pass on a fake that ignored what it was
        // handed. The revision the successful save superseded is stale, so a
        // save against it is a typed conflict that leaves the stored card alone.
        var stale: (any Error)?
        do {
            _ = try await store.saveCard(id: cardID, revision: 1,
                                         content: original.content)
        } catch {
            stale = error
        }
        if case PhraseMatchClientError.conflict(let current)? = stale {
            #expect(current?.revision == 2, "a stale save must report the winning card")
            #expect(current?.content.meaning == "Corrected meaning.")
        } else {
            // One interpolated literal, not a `+` continuation: a comment
            // string built by `+` does not convert to `Comment`.
            let outcome = String(describing: stale)
            Issue.record("a stale save must be a typed conflict, got \(outcome)")
        }
        #expect(store.storedCard.revision == 2,
                "a rejected save must leave the stored card intact")
    }
}

// MARK: - Fixtures and fakes

extension CardEditorAppTests {
    /// The first button with the given title in `view`'s subtree, or nil:
    /// the real controls (**Edit…**, **Save**) are located by title and
    /// activated with `dispatchAction(of:)`, the way the tests drive them.
    static func findButton(in view: NSView, title: String) -> NSButton? {
        for subview in view.subviews {
            if let button = subview as? NSButton, button.title == title {
                return button
            }
            if let found = findButton(in: subview, title: title) {
                return found
            }
        }
        return nil
    }

    /// Dispatch a control's configured AppKit action directly (T-014
    /// review round 3 MUST_FIX 3): `sendAction(_:to:)` delivers the
    /// action to its target — with the control as the sender — without
    /// the offscreen `performClick` loop, whose residue could stall the
    /// *next* test's view-model awaits on the CLT swift-testing 2403
    /// toolchain and leave the process exiting without reporting it. The
    /// return value says whether the action was delivered.
    static func dispatchAction(of button: NSButton) -> Bool {
        button.sendAction(button.action, to: button.target)
    }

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

    /// A card whose editable lists already hold everything the form can
    /// show: two variants and two warnings per target, and four usage notes.
    ///
    /// The long-validation-report layout regression builds its error list by
    /// emptying existing fields, which changes no list count. It cannot add
    /// entries to get a longer list either: a save refuses a draft whose
    /// counts differ from the card it replaces (PR 23 review finding 1), so
    /// the fixture has to start with the room instead.
    static func makeRoomyCard(id: UUID, revision: Int, meaning: String) -> CardEnvelope {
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
                               variants: [
                                   CardVariant(
                                       phrase: "aus einer Mücke einen Elefanten machen",
                                       register: "idiomatic",
                                       closenessNote: "Closest counterpart.",
                                       example: "Ein Beispiel."),
                                   CardVariant(
                                       phrase: "eine Fliege zum Elefanten aufblasen",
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
                                   CardVariant(
                                       phrase: "to make a mountain out of a molehill",
                                       register: "idiomatic",
                                       closenessNote: "Standard equivalent.",
                                       example: "An example."),
                                   CardVariant(
                                       phrase: "to make a big deal out of nothing",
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

/// One in-memory card behind *all three* clients the panel uses
/// (`LookupClient`, `HistoryClient`, `CardEditClient`), so a read after a save
/// shows the saved revision because the save wrote it (PR 23 review round 1: the
/// scripted fakes each answered their own calls with a card of their own, so a
/// regression that kept serving the pre-save card to a later lookup or a
/// reopened history row went unnoticed).
///
/// `saveCard` is the compare-and-set the T-011 client performs: the card ID and
/// the expected revision are checked against the stored card, a mismatch is the
/// typed conflict carrying the current card (the stored card untouched), and a
/// match stores the submitted content at the next revision and returns the stored
/// card. The lookup and both fetches read that stored state. The history page is
/// fixed by the test, so the seeded row stays the row a reopened selection
/// resolves.
///
/// The lock is only ever held inside synchronous helpers: `NSLock`'s
/// `lock()`/`unlock()` are unavailable from an async context, so an async method
/// delegates to a throwing sync one (`commit`) instead of locking around a
/// suspension.
private final class SharedCardStore: LookupClient, HistoryClient, CardEditClient,
                                     @unchecked Sendable {
    private let lock = NSLock()
    /// The seeded page: fixed, so the test's row is always the one it selects.
    private let page: HistoryPage
    private var stored: CardEnvelope
    private var recordedSaveCalls: [(id: UUID, revision: Int, content: CardContent)] = []

    init(seed: CardEnvelope, page: HistoryPage) {
        self.page = page
        self.stored = seed
    }

    /// The card the store currently holds, revision included.
    var storedCard: CardEnvelope {
        lock.lock(); defer { lock.unlock() }
        return stored
    }

    /// The `(id, revision, content)` arguments of every `saveCard` call.
    var saveCalls: [(id: UUID, revision: Int, content: CardContent)] {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls
    }

    // MARK: LookupClient

    func lookup(phrase: String) -> LookupStream {
        // The state at the moment the lookup arrives, read outside the stream's
        // builder closure (which runs synchronously during `LookupStream.init`).
        let card = storedCard
        return LookupStream { continuation in
            continuation.yield(.complete(CompleteEvent(card: card, servedFrom: .stored)))
            continuation.finish()
        }
    }

    // MARK: HistoryClient and CardEditClient

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        page
    }

    /// The card with its current ETag. `HistoryClient` and `CardEditClient`
    /// declare the same call, so one implementation serves both — as
    /// `PhraseMatchClient` does.
    func fetchCard(id: UUID) async throws -> FetchedCard {
        let card = storedCard
        guard card.id == id else {
            throw PhraseMatchClientError.http(
                status: 404,
                error: ErrorEnvelope(code: "not_found",
                                     message: "No such card.",
                                     retryable: false))
        }
        return FetchedCard(card: card, etag: "\"\(card.revision)\"")
    }

    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        try commit(id: id, revision: revision, content: content)
    }

    /// The compare-and-set, in a synchronous context so the lock is never held
    /// across a suspension. A failed precondition stores nothing.
    private func commit(id: UUID, revision: Int, content: CardContent) throws -> FetchedCard {
        lock.lock()
        defer { lock.unlock() }
        recordedSaveCalls.append((id, revision, content))
        guard id == stored.id, revision == stored.revision else {
            throw PhraseMatchClientError.conflict(current: stored)
        }
        stored = CardEnvelope(id: stored.id,
                              revision: stored.revision + 1,
                              updatedAt: stored.updatedAt.addingTimeInterval(60),
                              provenance: stored.provenance,
                              content: content)
        return FetchedCard(card: stored, etag: "\"\(stored.revision)\"")
    }
}

/// A `LookupClient` that delivers one `preview` event and keeps the
/// stream open, so the lookup surface holds a *provisional* result in an
/// offscreen test without a server (T-014 review round 2, nice-to-have:
/// the preview must expose no edit action).
private final class PreviewOnlyLookupClient: LookupClient {
    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            continuation.yield(.preview(PreviewEvent(
                meaning: "Provisional meaning.",
                language: "de",
                variant: CardVariant(
                    phrase: "aus einer Mücke einen Elefanten machen",
                    register: "idiomatic",
                    closenessNote: "Closest counterpart.",
                    example: "Ein Beispiel."))))
            // No terminal event: the stream stays open, so the surface
            // keeps the provisional display.
        }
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