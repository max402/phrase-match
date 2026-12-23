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
/// The editor action is offered only for a complete card while the device can
/// reach its backend. Every card this route loads is a complete `CardEnvelope`
/// — history stores and serves whole cards, never a provisional half — so the
/// gate that decides is connectivity, read off the coordinator's own state:
/// in server scope a `.loaded` card is the card the backend just delivered
/// (the coordinator only reaches `.loaded` there through a successful fetch on
/// a connected device), while a device-scope card — and any card an offline
/// device is left with — is the snapshot its store holds, and the store's copy
/// never opens the editor, the same rule the lookup surface's cached snapshot
/// follows. The control stays disabled until the editor presenter lands
/// (GH-57.10); the UUID it carries is the card's own.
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
            .navigationTitle("Card")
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
                ProgressView()
                Text("Opening card…")
                    .font(.callout)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("history.card.loading")

        case .loaded(_, let card):
            VStack(alignment: .leading, spacing: 12) {
                if offersEdit {
                    Button("Edit", action: { onEdit(card.id) })
                        .accessibilityIdentifier("card.edit")
                        // Disabled until GH-57.10 connects the editor
                        // presenter: the action exists, carries the card's
                        // UUID, and is never offered for a stored copy.
                        .disabled(true)
                }
                CardDetailView(card: card, targets: targets)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .padding()

        case .failed(let cardID, let failure):
            VStack(alignment: .leading, spacing: 8) {
                Text(failure.message)
                    .font(.callout)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("history.card.failure")
                if failure.retryable {
                    Button("Try again", action: { coordinator.select(cardID: cardID) })
                        .accessibilityIdentifier("history.card.retry")
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .padding()
        }
    }

    /// Whether this loaded card may offer its editor action: a complete card
    /// the device just read from its backend, which in this coordinator's
    /// wiring is exactly a `.loaded` card in server scope (see the type's
    /// documentation).
    private var offersEdit: Bool {
        coordinator.scope == .server
    }
}