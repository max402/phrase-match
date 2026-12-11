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