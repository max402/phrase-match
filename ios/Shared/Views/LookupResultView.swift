import SwiftUI
import PhraseMatchCore

/// The result surface of the lookup screen: one switch over `LookupScreenState`,
/// rendering the delivery states and the cached snapshot independently.
///
/// The two halves of the screen state are two independent columns here, because
/// they are independent facts:
///
/// - the **delivery** — `submitting` shows a progress indicator, `provisional`
///   the preview card, `complete` the completed card, `failed` the failure — and
///   a stored hit is simply a `complete` that never passed through a preview,
///   which needs no special case here at all (AC5);
/// - the **cached snapshot** — whenever the scope holds one that is not already
///   the card on screen, it stays readable beside whatever the delivery is doing
///   (AC7): during a refresh, after a failure, and after a cancellation. It is
///   read-only content: no edit control ever appears on it, so an offline-only
///   result can never open the editor (AC6).
///
/// Retry is the caller's decision, made once: `onRetry` is passed to
/// `FailureView` only when `MobileFailure.isRetryable` is true, so a non-
/// retryable failure renders no retry control at all (AC8).
///
/// The editor action is gated on the card's own state: the `card.edit` control
/// appears for a completed card only — never for a provisional preview, never
/// for a cached snapshot — and carries the card's own UUID to the editor
/// presenter `RootView` holds (AC6, GH-122).
///
/// Extension-safe: no `UIApplication`, no window or scene state.
struct LookupResultView: View {
    let state: LookupScreenState
    let targets: TargetVisibility

    /// The retry action, or nil when the caller offers no retry.
    let onRetry: (() -> Void)?

    /// The editor action, or nil when no editor is connected.
    let onEdit: ((UUID) -> Void)?

    init(state: LookupScreenState,
         targets: TargetVisibility,
         onRetry: (() -> Void)?,
         onEdit: ((UUID) -> Void)?) {
        self.state = state
        self.targets = targets
        self.onRetry = onRetry
        self.onEdit = onEdit
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                deliverySection
                cachedSection
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 8)
        }
        // The column scrolls, so the focused field above and the submit action
        // stay reachable with the software keyboard open (AC12), and the content
        // grows with accessible text sizes instead of clipping.
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
    }

    // MARK: - The delivery

    @ViewBuilder
    private var deliverySection: some View {
        switch state.lookup {
        case .idle:
            // Nothing is running and nothing failed: the surface is empty, and
            // a cached snapshot — if the scope has one — is the `cachedSection`
            // below, not a result of this screen.
            EmptyView()

        case .submitting:
            VStack(alignment: .leading, spacing: 8) {
                Text(LocalizedStringResource("lookup.progress").resolved)
                    .font(.callout)
                    .foregroundStyle(.secondary)
                // The visible text beside the indicator carries the wording
                // (GH-72), so the spinner itself is hidden from VoiceOver:
                // naming it the same string would announce "Looking up…" twice.
                ProgressView()
                    .accessibilityHidden(true)
            }
            // The container is the accessibility element carrying the
            // identifier, so a UI test can name the progress state itself; its
            // children stay individually visible inside it.
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("lookup.progress")

        case let .provisional(preview):
            PreviewCardView(preview: preview, targets: targets)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("lookup.preview")

        case let .complete(complete):
            completedCard(complete)

        case .failed:
            if let failure = state.failure {
                FailureView(failure: failure,
                            onRetry: failure.isRetryable ? onRetry : nil)
            }
        }
    }

    /// A completed lookup: an optional failure warning above the card — a
    /// storage failure means the lookup succeeded and only this device's copy
    /// did not land, so the warning stands *beside* the card, never instead of
    /// it — the card itself, and the editor action for this card only.
    @ViewBuilder
    private func completedCard(_ complete: CompleteEvent) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            if let failure = state.failure {
                FailureView(failure: failure,
                            onRetry: failure.isRetryable ? onRetry : nil)
            }

            // The card's own layout without its scroll container: this screen is
            // already a scroll view, and `cardContent` is the seam
            // `CardDetailView` documents for embedding screens. The container is
            // the accessibility element carrying the identifier, so a UI test
            // can name the completed card itself.
            CardDetailView(card: complete.card, targets: targets)
                .cardContent
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("lookup.complete")

            if let onEdit {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button(action: { onEdit(complete.card.id) }) {
                    Text(LocalizedStringResource("common.edit").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("card.edit")
                // The editor presenter is connected (GH-122): the action
                // carries the card's UUID, and only a completed card ever
                // renders this control — a provisional or offline-only
                // result never reaches it.
            }
        }
    }

    // MARK: - The cached snapshot

    /// The scope's snapshot for the phrase, whenever it is not already the card
    /// on screen as the delivery's answer.
    @ViewBuilder
    private var cachedSection: some View {
        if let cached = state.cachedCard, !isShownAsComplete(cached.id) {
            VStack(alignment: .leading, spacing: 8) {
                Text(state.isRefreshing ? LocalizedStringResource("cached.refreshing").resolved
                     : LocalizedStringResource("cached.savedOnDevice").resolved)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("lookup.cached")

                CardDetailView(card: cached, targets: targets)
                    .cardContent
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    /// Whether the on-screen completed card *is* this snapshot, so a completed
    /// lookup does not render the same card twice.
    private func isShownAsComplete(_ cardID: UUID) -> Bool {
        if case let .complete(complete) = state.lookup {
            return complete.card.id == cardID
        }
        return false
    }
}