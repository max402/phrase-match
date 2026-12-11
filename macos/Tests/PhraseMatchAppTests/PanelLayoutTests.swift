import AppKit
import Foundation
@testable import PhraseMatchCore
import Testing

@testable import PhraseMatchApp

/// Offscreen AppKit layout regression checks for the lookup panel
/// (T-012 review round 2). Both tests build the real `PanelController`,
/// `RootView`, and `ResultCardView` stack without ever ordering the panel
/// on screen, then assert the geometry the review observed by hand:
///
/// 1. The idle panel must keep the phrase field inside both panel margins
///    (it used to be clipped at the trailing edge).
/// 2. A completed card whose text is far wider and taller than the panel
///    must keep the panel bounded (it used to inflate past 2,100 points)
///    and must open the result viewport at the top of the card (it used to
///    open below the meaning and the top-ranked variant).
///
/// Both tests clamp against a fixed `visibleFrameOverride` (T-011b review
/// round 1) so the asserted geometry does not depend on the attached
/// display, and settle deferred layout before asserting.
@MainActor
@Suite struct PanelLayoutTests {
    /// Regression (MUST_FIX 1): the phrase field is pinned to both panel
    /// margins — never clipped by a panel edge — and the idle panel keeps
    /// the intended content width.
    @Test func idlePanelKeepsPhraseFieldWithinBothMargins() throws {
        let controller = PanelController(viewModel: LookupViewModel(client: nil))
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        // Force a layout pass on the never-displayed content view so the
        // subview frames reflect the constraints.
        rootView.layoutSubtreeIfNeeded()

        let bounds = rootView.bounds
        let field = rootView.phraseField
        #expect(bounds.width <= RootView.panelContentWidth + 0.5,
                "the idle panel grew past its intended width: \(bounds.width)")
        #expect(field.frame.minX >= 16 - 0.5,
                "the phrase field hangs off the leading margin: \(field.frame)")
        #expect(field.frame.maxX <= bounds.maxX - 16 + 0.5,
                "the phrase field is clipped by the trailing margin: \(field.frame)")
        #expect(field.frame.width >= RootView.contentWidth - 0.5,
                "the phrase field is narrower than the content width: \(field.frame)")
        #expect(field.frame.height > 0,
                "the phrase field collapsed to zero height: \(field.frame)")
    }

    /// Regression (MUST_FIX 1 + 2): a completed card with a long meaning
    /// keeps the panel within its bounded width and opens the result
    /// viewport at the top of the card, not below the meaning and the
    /// top-ranked German variant.
    @Test func longCompletedCardOpensAtViewportTopWithinBoundedPanel() async throws {
        let viewModel = LookupViewModel(
            client: ImmediateCompleteClient(
                event: .complete(
                    CompleteEvent(card: Self.makeLongCard(), servedFrom: .generated)
                )
            )
        )
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        viewModel.submit(phrase: "делать из мухи слона")
        // The render and the panel re-fit run synchronously inside the
        // lookup's state changes; awaiting the consumer task waits for
        // both to finish.
        await viewModel.lookupTask?.value

        guard case .complete = viewModel.state else {
            Issue.record("expected the fake card to complete, got \(viewModel.state)")
            return
        }

        // Settle any deferred layout before asserting: AppKit runs
        // constraint-driven window fixes on the next display cycle, and
        // reading the geometry before it settles made this test depend on
        // run-loop timing (T-011b review round 1).
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()

        // (1) The panel's width stays bounded even though the card's text
        // is thousands of points wide as single lines.
        #expect(rootView.bounds.width <= RootView.panelContentWidth + 0.5,
                "a long card inflated the panel to \(rootView.bounds.width) points")

        // (2) The viewport opens at the top of the card. The card view is
        // flipped, so the top of the content is the document origin.
        let card = rootView.resultCardView
        let scrollView = try #require(card.enclosingScrollView)
        let clipView = scrollView.contentView
        #expect(abs(clipView.bounds.origin.y) < 0.5,
                "the viewport opened at y=\(clipView.bounds.origin.y) instead of the top")

        // The checks are not vacuous: the card overflows the viewport, so
        // a stale scroll offset or an inflated panel would be visible.
        #expect(card.frame.height > RootView.maximumResultViewportHeight,
                "the fixture card should overflow the viewport: \(card.frame.height)")
        #expect(card.frame.height > clipView.bounds.height,
                "the fixture card should scroll inside the viewport")
    }

    /// Regression (T-013 review round 1 MUST_FIX 1): on a history page
    /// long enough to overflow the viewport, the page status, Retry, and
    /// Load more controls sit in a footer *below* the scroll viewport —
    /// fully inside the panel's bounds (reachable), never overlapping the
    /// rows — including after a failed page leaves its error and Retry
    /// controls up.
    @Test func longHistoryPageKeepsPagingAndRetryControlsBelowViewport() async throws {
        // 40 rows overflow the 480-point viewport cap, so controls sharing
        // the viewport's top edge would overlap the rows (the observed
        // offscreen defect).
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let items = (0..<40).map { index in
            HistoryItem(id: "\(1000 - index)",
                        cardId: UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!,
                        phrase: "выражение номер \(index)",
                        sourceLanguage: "ru",
                        lookedUpAt: epoch.addingTimeInterval(TimeInterval(index)))
        }
        let firstPage = HistoryPage(items: items, nextBefore: "9007199254740993")
        let client = ScriptedHistoryClient(
            historyResults: [
                .success(firstPage),
                .failure(PhraseMatchClientError.timeout),
            ],
            card: FetchedCard(card: Self.makeLongCard(), etag: "\"1\"")
        )
        let historyModel = HistoryViewModel(client: client)
        let controller = PanelController(
            viewModel: LookupViewModel(client: nil),
            historyViewModel: historyModel
        )
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        let historyView = rootView.historyView

        // Open History through the entry control, the way the app does.
        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()

        // The fixture is not vacuous: the rows overflow the viewport.
        #expect(historyView.rowStack.frame.height > RootView.maximumResultViewportHeight,
                "the fixture page should overflow the viewport: \(historyView.rowStack.frame.height)")

        // Load more is offered (hasMore, nothing in flight) and sits below
        // the viewport, fully inside the panel's bounds.
        #expect(!historyView.loadMoreButton.isHidden,
                "Load more should be offered on a page with more history")
        // Convert each view's *own* bounds into the history view's
        // coordinate system (`subview.convert(subview.bounds, ...)`) —
        // `historyView.convert(subview.bounds, ...)` would map the
        // receiver's bounds and drop the subview's frame offset.
        let scrollRect = historyView.listScrollView.convert(
            historyView.listScrollView.bounds, to: historyView)
        let loadMoreRect = historyView.loadMoreButton.convert(
            historyView.loadMoreButton.bounds, to: historyView)
        #expect(loadMoreRect.height > 0, "Load more collapsed: \(loadMoreRect)")
        #expect(loadMoreRect.maxY <= scrollRect.minY + 0.5,
                "Load more overlaps the rows: control at \(loadMoreRect), viewport at \(scrollRect)")
        #expect(loadMoreRect.minY >= historyView.bounds.minY - 0.5,
                "Load more hangs below the panel's bounds (unreachable): \(loadMoreRect)")
        #expect(loadMoreRect.maxY <= historyView.bounds.maxY + 0.5,
                "Load more hangs above the panel's bounds: \(loadMoreRect)")

        // A failed later page keeps the rows and swaps the footer to the
        // error plus Retry — both still below the viewport and reachable.
        historyView.loadMoreButton.performClick(nil)
        await historyModel.runningListTask?.value
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()

        let failure = try #require(historyModel.listState.failure)
        #expect(failure.code == "timeout")
        #expect(failure.retryable)
        #expect(!historyView.errorLabel.isHidden, "the page error is not shown")
        #expect(historyView.errorLabel.stringValue ==
                "The request took too long. Try again.")
        #expect(!historyView.retryButton.isHidden,
                "a retryable failure should offer Retry")

        // The taller footer (error plus Retry) grows the page's height
        // chain, so the viewport's position shifts: re-measure it against
        // the settled layout instead of reusing the pre-failure rect.
        let settledScrollRect = historyView.listScrollView.convert(
            historyView.listScrollView.bounds, to: historyView)
        let errorRect = historyView.errorLabel.convert(
            historyView.errorLabel.bounds, to: historyView)
        let retryRect = historyView.retryButton.convert(
            historyView.retryButton.bounds, to: historyView)
        #expect(errorRect.height > 0, "the error label collapsed: \(errorRect)")
        #expect(errorRect.maxY <= settledScrollRect.minY + 0.5,
                "the page error overlaps the rows: error at \(errorRect), viewport at \(settledScrollRect)")
        #expect(retryRect.height > 0, "Retry collapsed: \(retryRect)")
        #expect(retryRect.maxY <= settledScrollRect.minY + 0.5,
                "Retry overlaps the rows: Retry at \(retryRect), viewport at \(settledScrollRect)")
        #expect(retryRect.minY >= historyView.bounds.minY - 0.5,
                "Retry hangs below the panel's bounds (unreachable): \(retryRect)")
        #expect(retryRect.maxY <= historyView.bounds.maxY + 0.5,
                "Retry hangs above the panel's bounds: \(retryRect)")
    }

    /// Regression (T-013 review round 1 MUST_FIX 2): History → select a
    /// card → Back → History no longer leaves the previous card visible
    /// while the list refreshes behind it. Leaving History clears the
    /// selection, and reopening refreshes the first page from the start.
    @Test func returningFromCardResetsSelectionAndReopenRefreshesList() async throws {
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let cardIDA = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let stalePage = HistoryPage(
            items: [HistoryItem(id: "30", cardId: cardIDA, phrase: "старая",
                                sourceLanguage: "ru", lookedUpAt: epoch)],
            nextBefore: nil
        )
        let freshPage = HistoryPage(
            items: [
                HistoryItem(id: "31", cardId: cardIDA, phrase: "новая",
                            sourceLanguage: "ru",
                            lookedUpAt: epoch.addingTimeInterval(300)),
                HistoryItem(id: "30", cardId: cardIDA, phrase: "старая",
                            sourceLanguage: "ru", lookedUpAt: epoch),
            ],
            nextBefore: nil
        )
        let client = ScriptedHistoryClient(
            historyResults: [.success(stalePage), .success(freshPage)],
            card: FetchedCard(card: Self.makeLongCard(), etag: "\"1\"")
        )
        let historyModel = HistoryViewModel(client: client)
        let controller = PanelController(
            viewModel: LookupViewModel(client: nil),
            historyViewModel: historyModel
        )
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        let historyView = rootView.historyView

        // Open History and wait for the stale first page.
        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        #expect(historyModel.listState.items.map(\.id) == ["30"])

        // Select the row through the view: the row is a button (standard
        // activation), and its action drives the selection.
        let row = try #require(historyView.rowStack.arrangedSubviews.first as? NSButton)
        row.performClick(nil)
        await historyModel.runningCardTask?.value
        guard case .loaded(let selectedID, _) = historyModel.cardState else {
            Issue.record("expected the selected card to load, got \(historyModel.cardState)")
            return
        }
        #expect(selectedID == cardIDA)
        #expect(!historyView.cardContainer.isHidden,
                "the card page should be visible while a card is selected")

        // The header's Back control returns to the lookup and clears the
        // selection on the way out.
        historyView.backButton.performClick(nil)
        #expect(historyView.isHidden, "Back should restore the lookup page")
        #expect(historyModel.cardState == .idle,
                "leaving History should clear the card selection")

        // Reopen History: the refreshed first page replaces the stale
        // list, and no card page is visible while it loads (the old
        // defect kept the previous card visible behind the refresh).
        rootView.historyButton.performClick(nil)
        #expect(!historyView.isHidden)
        #expect(historyView.cardContainer.isHidden,
                "reopening History should not leave the previous card visible")
        #expect(historyModel.cardState == .idle)
        await historyModel.runningListTask?.value
        #expect(client.historyBefores == [nil, nil],
                "each reopen must refresh the first page from the start")
        #expect(historyModel.listState.items.map(\.id) == ["31", "30"])
    }

    /// Regression (T-013 review round 2 MUST_FIX 1 + 2): a long
    /// card-fetch error wraps inside the panel and its Retry stays
    /// reachable — both on the first failure and after a failed retry.
    /// The wrapping bound used to be a trailing constraint pinned to the
    /// card container; `addArrangedSubview` deactivates such a constraint
    /// when the error moves into the footer, so the first long failure
    /// lost the bound and a single ~2,000-point-wide line could escape
    /// the panel.
    @Test func multilineCardErrorAndFailedRetryStayInsideThePanel() async throws {
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let page = HistoryPage(
            items: [HistoryItem(id: "40",
                                cardId: UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!,
                                phrase: "выражение",
                                sourceLanguage: "ru",
                                lookedUpAt: epoch)],
            nextBefore: nil
        )
        // Far wider than the footer: it only fits by wrapping to several
        // lines at the panel's content width.
        let longMessage = String(
            repeating: "The card service could not return the current revision. ",
            count: 8
        )
        let client = ScriptedHistoryClient(
            historyResults: [.success(page)],
            cardResult: .failure(PhraseMatchClientError.http(
                status: 500,
                error: ErrorEnvelope(code: "card_unavailable",
                                     message: longMessage,
                                     retryable: true)
            ))
        )
        let historyModel = HistoryViewModel(client: client)
        let controller = PanelController(
            viewModel: LookupViewModel(client: nil),
            historyViewModel: historyModel
        )
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        let historyView = rootView.historyView

        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        let row = try #require(historyView.rowStack.arrangedSubviews.first as? NSButton)
        row.performClick(nil)
        await historyModel.runningCardTask?.value
        guard case .failed = historyModel.cardState else {
            Issue.record("expected the card fetch to fail, got \(historyModel.cardState)")
            return
        }
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()

        #expect(!historyView.cardErrorLabel.isHidden, "the card error is not shown")
        #expect(historyView.cardErrorLabel.stringValue == longMessage)
        #expect(!historyView.cardRetryButton.isHidden,
                "a retryable card failure should offer Retry")

        // NSTextField frames extend ~2 points past the drawn text rect on
        // each side (focus-ring padding), so bounds-based rects are
        // checked with a small tolerance.
        let framePad: CGFloat = 2.5
        func assertErrorAndRetryInsidePanel(_ stage: String) {
            let errorRect = historyView.cardErrorLabel.convert(
                historyView.cardErrorLabel.bounds, to: historyView)
            let retryRect = historyView.cardRetryButton.convert(
                historyView.cardRetryButton.bounds, to: historyView)
            let viewportRect = historyView.cardScrollView.convert(
                historyView.cardScrollView.bounds, to: historyView)
            let panelRect = historyView.bounds

            // The message wrapped: several lines tall and no wider than
            // the footer's content width. Without the wrap bound the
            // label keeps its single-line intrinsic width (~2,000 points)
            // and escapes the panel horizontally.
            #expect(errorRect.height > 32,
                    "\(stage): the error did not wrap to multiple lines: \(errorRect)")
            #expect(errorRect.width <= RootView.contentWidth + 2 * framePad,
                    "\(stage): the wrapped error escaped the footer width: \(errorRect)")
            #expect(errorRect.minX >= panelRect.minX - framePad,
                    "\(stage): the error hangs past the panel's leading edge: \(errorRect)")
            #expect(errorRect.maxX <= panelRect.maxX + framePad,
                    "\(stage): the error hangs past the panel's trailing edge: \(errorRect)")

            // The error and Retry sit below the card viewport, fully
            // inside the panel's bounds — reachable, never clipped.
            #expect(errorRect.maxY <= viewportRect.minY + framePad,
                    "\(stage): the error overlaps the card viewport: \(errorRect) vs \(viewportRect)")
            #expect(retryRect.height > 0, "\(stage): Retry collapsed: \(retryRect)")
            #expect(retryRect.maxY <= viewportRect.minY + framePad,
                    "\(stage): Retry overlaps the card viewport: \(retryRect) vs \(viewportRect)")
            #expect(retryRect.minY >= panelRect.minY - framePad,
                    "\(stage): Retry hangs below the panel's bounds: \(retryRect)")
            #expect(retryRect.maxY <= panelRect.maxY + framePad,
                    "\(stage): Retry hangs above the panel's bounds: \(retryRect)")
        }
        assertErrorAndRetryInsidePanel("first failure")

        // A failed retry keeps the same guarantees: between the two
        // failures the error leaves the footer (the loading render) and
        // comes back, and the wrap bound must survive both moves.
        historyView.cardRetryButton.performClick(nil)
        await historyModel.runningCardTask?.value
        guard case .failed = historyModel.cardState else {
            Issue.record("expected the retried card fetch to fail again, got \(historyModel.cardState)")
            return
        }
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()
        assertErrorAndRetryInsidePanel("failed retry")
    }

    /// Regression (T-013 review round 2, nice-to-have): Load more and
    /// Retry keep the reader's scroll position. The row count is
    /// unchanged while a later page is in flight and after a failure
    /// retains the rows; resetting the viewport on an unchanged count
    /// used to bounce the list to the top mid-transition.
    @Test func loadMoreAndRetryKeepTheScrollPosition() async throws {
        // 40 rows overflow the 480-point viewport cap, so there is a
        // real scroll range to preserve.
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        func pageItems(_ range: Range<Int>, idBase: Int) -> [HistoryItem] {
            range.map { index in
                HistoryItem(id: "\(idBase - index)",
                            cardId: UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!,
                            phrase: "выражение номер \(index)",
                            sourceLanguage: "ru",
                            lookedUpAt: epoch.addingTimeInterval(TimeInterval(index)))
            }
        }
        let client = ScriptedHistoryClient(
            historyResults: [
                .success(HistoryPage(items: pageItems(0..<40, idBase: 1000),
                                     nextBefore: "9007199254740993")),
                .success(HistoryPage(items: pageItems(40..<60, idBase: 960),
                                     nextBefore: "9007199254740994")),
                .failure(PhraseMatchClientError.timeout),
            ],
            card: FetchedCard(card: Self.makeLongCard(), etag: "\"1\"")
        )
        let historyModel = HistoryViewModel(client: client)
        let controller = PanelController(
            viewModel: LookupViewModel(client: nil),
            historyViewModel: historyModel
        )
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        let historyView = rootView.historyView

        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        panel.displayIfNeeded()
        rootView.layoutSubtreeIfNeeded()

        let clipView = historyView.listScrollView.contentView
        let keepY: CGFloat = 120
        clipView.scroll(to: NSPoint(x: 0, y: keepY))
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "the fixture scroll offset did not stick: \(clipView.bounds.origin.y)")

        // Load more in flight: the rows are unchanged while the next
        // page fetches, and the viewport must not jump to the top. The
        // in-flight render runs synchronously inside the click, so the
        // offset can be read immediately after it.
        historyView.loadMoreButton.performClick(nil)
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "Load more in flight reset the viewport to \(clipView.bounds.origin.y)")
        await historyModel.runningListTask?.value
        #expect(historyModel.listState.items.count == 60,
                "the appended page should extend the list")
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "the appended page reset the viewport to \(clipView.bounds.origin.y)")

        // A failed Load more retains the rows: the failure render keeps
        // the position too.
        historyView.loadMoreButton.performClick(nil)
        await historyModel.runningListTask?.value
        #expect(historyModel.listState.failure != nil,
                "the third page fetch should fail")
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "the failure reset the viewport to \(clipView.bounds.origin.y)")

        // Retry re-requests the same page: the in-flight render (same
        // row count) and its failure keep the position as well.
        historyView.retryButton.performClick(nil)
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "Retry in flight reset the viewport to \(clipView.bounds.origin.y)")
        await historyModel.runningListTask?.value
        #expect(abs(clipView.bounds.origin.y - keepY) < 0.5,
                "the failed retry reset the viewport to \(clipView.bounds.origin.y)")
        #expect(historyModel.listState.items.count == 60,
                "the failed retry must not duplicate or drop rows")
    }
}

// MARK: - Test doubles and fixtures

extension PanelLayoutTests {
    /// The screen frame every layout test clamps against (T-011b review
    /// round 1): a fixed, generous rect injected through
    /// `PanelController.visibleFrameOverride` so the tests assert the
    /// panel's own geometry instead of whatever display the test process
    /// happens to run on. It is larger than the panel in both dimensions,
    /// so no clamp kicks in and every assertion below exercises the real
    /// layout.
    static let fixedVisibleFrame = NSRect(x: 0, y: 0, width: 1440, height: 900)

    /// A card whose meaning alone wraps to many viewport heights at the
    /// panel's content width, plus enough ranked variants to push the
    /// completed content well past the viewport cap.
    static func makeLongCard() -> CardEnvelope {
        let sentence = "To blow up a trivial matter into a big issue, "
            + "making the story larger than the evidence warrants. "
        return CardEnvelope(
            id: UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!,
            revision: 1,
            updatedAt: Date(timeIntervalSince1970: 1_765_446_300),
            provenance: CardProvenance(origin: .generated,
                                       provider: "fake",
                                       model: "fake-deterministic",
                                       promptVersion: "poc-1"),
            content: CardContent(
                source: CardSource(phrase: "делать из мухи слона", language: "ru"),
                meaning: String(repeating: sentence, count: 20),
                targets: [
                    CardTarget(
                        language: "de",
                        variants: [
                            CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                        register: "idiomatic",
                                        closenessNote: "The closest counterpart.",
                                        example: "Aus einer Mücken einen Elefanten machen."),
                            CardVariant(phrase: "eine Fliege zum Elefanten aufblasen",
                                        register: "colloquial",
                                        closenessNote: "Vivid but regional.",
                                        example: "Er blies eine Fliege zum Elefanten auf."),
                        ],
                        warnings: [CardWarning(phrase: "eine Fliege",
                                               note: "Avoid the literal wording.")]
                    ),
                    CardTarget(
                        language: "en",
                        variants: [
                            CardVariant(phrase: "to make a mountain out of a molehill",
                                        register: "idiomatic",
                                        closenessNote: "The standard equivalent.",
                                        example: "He made a mountain out of a molehill."),
                        ],
                        warnings: []
                    ),
                ],
                usageNotes: ["Softens when the concern is legitimate."],
                origin: CardOrigin(status: "imagery",
                                   note: "Shared tall-tale imagery.")
            )
        )
    }
}

/// A `HistoryClient` that resolves every call immediately from a scripted
/// result list (T-013 review round 1 MUST_FIX 4), so the offscreen
/// navigation and layout tests reach a settled history state without
/// run-loop gates. Once the script runs out, the last entry repeats.
/// Internal (not private) so the temporary geometry probe can share it.
final class ScriptedHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private let historyResults: [Result<HistoryPage, any Error>]
    private let cardResult: Result<FetchedCard, any Error>
    private var recordedBefores: [String?] = []

    convenience init(historyResults: [Result<HistoryPage, any Error>], card: FetchedCard) {
        self.init(historyResults: historyResults, cardResult: .success(card))
    }

    /// Test-facing initializer (review round 2 MUST_FIX 2): the card
    /// fetch resolves to a fixed result, so a test can drive the
    /// card page's failure path with a typed, long-message error.
    init(historyResults: [Result<HistoryPage, any Error>],
         cardResult: Result<FetchedCard, any Error>) {
        precondition(!historyResults.isEmpty)
        self.historyResults = historyResults
        self.cardResult = cardResult
    }

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        // The lock helpers stay in synchronous contexts: `NSLock`'s
        // `lock()`/`unlock()` are unavailable from async contexts.
        let index = recordCall(before)
        return try historyResults[index].get()
    }

    private func recordCall(_ before: String?) -> Int {
        lock.lock()
        defer { lock.unlock() }
        recordedBefores.append(before)
        return min(recordedBefores.count - 1, historyResults.count - 1)
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        try cardResult.get()
    }

    /// The `before` cursor of every `fetchHistory` call, in call order.
    var historyBefores: [String?] {
        lock.lock(); defer { lock.unlock() }
        return recordedBefores
    }
}

/// A `LookupClient` that delivers one fixed event immediately and ends the
/// stream, so the panel renders a real card in an offscreen layout test
/// without a server.
private final class ImmediateCompleteClient: LookupClient, @unchecked Sendable {
    private let event: ServerEvent

    init(event: ServerEvent) {
        self.event = event
    }

    func lookup(phrase: String) -> LookupStream {
        // `LookupStream`'s builder runs synchronously during init; the
        // stream buffers the event until the view model consumes it.
        LookupStream { continuation in
            continuation.yield(event)
            continuation.finish()
        }
    }
}