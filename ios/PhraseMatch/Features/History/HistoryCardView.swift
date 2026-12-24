import SwiftUI
import PhraseMatchCore

/// The selected history entry's card (GH-121): the card detail route a row
/// selection opens, rendered from `HistoryCoordinator.cardState` alone.
///
/// A loaded selection is the shared completed-card view — `CardDetailView` —
/// the same view the lookup surface and the Share extension compose, so an
/// offline selection of a device-history entry displays the card its lookup
/// saved exactly as a fetched one does (AC3). While the card is being read or
/// fetched the route says it is loading, and a selection the device could not
/// answer says why in its own failure element: the card route's failure is a
/// state of its own, beside — never instead of — the list's failure state on
/// the screen behind it (AC4), and its Retry re-selects the same card's UUID.
///
/// The editor action is offered only for a loaded card while the device can
/// reach its backend, and never while it cannot. Every card this route loads is
/// a complete `CardEnvelope` — history stores and serve whole cards, never a
/// provisional half — so the gate that decides is connectivity alone, read off
/// the device's own reachability: a card the screen holds in either scope is a
/// card the editor can save while the device is online, and an offline device
/// has nothing to save a correction against. The action opens the editor sheet
/// over the session's `CardEditorCoordinator` (GH-122); the UUID it carries is
/// the card's own.
struct HistoryCardView: View {
    let coordinator: HistoryCoordinator
    let targets: TargetVisibility

    /// Where a completed card's editor action goes: the card's own UUID.
    let onEdit: (UUID) -> Void

    init(coordinator: HistoryCoordinator,
         targets: TargetVisibility,
         onEdit: @escaping (UUID) -> Void) {
        self.coordinator = coordinator
        self.targets = targets
        self.onEdit = onEdit
    }

    var body: some View {
        content
            .navigationTitle(LocalizedStringResource("history.card.title").resolved)
    }

    @ViewBuilder
    private var content: some View {
        switch coordinator.cardState {
        case .idle:
            // The route is opened by a selection, so an idle state here means
            // the selection was cleared while the route was up; the route is
            // empty rather than a stale card.
            EmptyView()

        case .loading:
            VStack(spacing: 8) {
                // The indicator is named, not just drawn (GH-72).
                ProgressView()
                    .accessibilityLabel(
                        LocalizedStringResource("history.card.opening").resolved)
                Text(LocalizedStringResource("history.card.opening").resolved)
                    .font(.callout)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("history.card.loading")

        case .loaded(_, let card):
            VStack(alignment: .leading, spacing: 12) {
                if offersEdit {
                    Button(LocalizedStringResource("common.edit").resolved,
                           action: { onEdit(card.id) })
                        // Minimum 44 × 44 point hit area (GH-72, AC4).
                        .frame(minWidth: 44, minHeight: 44)
                        .accessibilityIdentifier("card.edit")
                        // Connected to the editor sheet (GH-122): the action
                        // carries the card's UUID, and connectivity is the
                        // only gate on it.
                }
                CardDetailView(card: card, targets: targets)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .padding()

        case .failed(let cardID, let failure):
            VStack(alignment: .leading, spacing: 8) {
                Text(LocalizedFailure.message(for: failure).resolved)
                    .font(.callout)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("history.card.failure")
                if failure.retryable {
                    Button(LocalizedStringResource("common.retry").resolved,
                           action: { coordinator.select(cardID: cardID) })
                        // Minimum 44 × 44 point hit area (GH-72, AC4).
                        .frame(minWidth: 44, minHeight: 44)
                        .accessibilityIdentifier("history.card.retry")
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .padding()
        }
    }

    /// Whether this loaded card may offer its editor action: a card this route
    /// has loaded in either scope, while the device can reach its backend
    /// (see the type's documentation).
    private var offersEdit: Bool {
        Reachability.shared.isOnline
    }
}