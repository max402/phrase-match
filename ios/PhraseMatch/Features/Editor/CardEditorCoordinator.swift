import Foundation
import Observation
import PhraseMatchCore

/// The iOS adapter around the shared correction state machine (GH-69): the
/// observable surface the iPhone card editor drives, over the same
/// `CardEditViewModel` the Mac editor runs (ADR 0001: the shared state
/// machine is reused, not re-implemented).
///
/// What this type adds around the view model is everything the view model
/// does not know about, because it is not wire behaviour:
///
/// - the editable draft as a value the editor form binds to and writes
///   (`draft`), seeded from the view model's state on a successful initial
///   open and on a successful save, and otherwise left alone so the latest
///   local edits survive every conflict, reload and failure;
/// - the device's own memory: a successful save upserts the saved card
///   snapshot into this backend's `CardStore` and hands it to the active
///   screen through `onSaved`. The correction is a *replacement of the
///   stored snapshot*, never a second lookup: `recordCompletion` is not
///   called, so the save adds zero device-history entries (GH-69, ADR 0001
///   item 12);
/// - the device's own connectivity: an open made while the device is known
///   offline sends no request at all and ends in a retryable offline
///   failure instead (GH-69: "Block opening offline");
/// - retirement: `cancel()` stops the editor, and every callback still in
///   flight — the snapshot upsert and the `onSaved` delivery — is dropped,
///   so a retired editor (or a coordinator the session replaced, which
///   drops its last strong reference) cannot repaint the active screen.
///
/// The save state machine itself stays where it has always been:
/// `open`/`save`/`reloadCurrent`/`retryOpen`/`cancel` forward to the shared
/// view model, which owns the one-PUT-one-reread conflict rule (the client's
/// 412 re-read is exactly one GET inside `saveCard`, and nothing here adds
/// an additional conflict GET), the draft-retention rules, and the structure
/// guard. `canSubmit`, `canReload` and `structureMatchesPersisted` are the
/// view model's own flags, exposed unchanged: the form edits text within a
/// fixed structure, so the draft the user holds and the draft the view model
/// last recorded always carry the same list structure, and the flags it
/// computes are the flags the live draft warrants.
@MainActor
@Observable
final class CardEditorCoordinator {
    /// The full correction state, mirrored from the shared view model (plus
    /// the one state only this adapter can produce: the blocked offline open).
    private(set) var state = CardEditState()

    /// The editor's editable draft: what the form shows and what the next
    /// `save()` submits. Seeded on a successful initial open and re-seeded
    /// on a successful save; retained — never overwritten by a conflict, a
    /// reload or a failure — so the latest local edits always survive.
    var draft: CardContent?

    private let viewModel: CardEditViewModel
    private let store: any CardStore
    private let isOffline: @MainActor () -> Bool
    private let onSaved: (CardEnvelope) -> Void

    /// The in-flight snapshot upsert and `onSaved` delivery for the latest
    /// successful save. Cancelled and replaced by a newer save's delivery;
    /// dropped on retirement.
    private var deliverTask: Task<Void, Never>?

    /// Whether this coordinator has been retired by `cancel()`. A retired
    /// coordinator delivers nothing: the view model's own cancellation stops
    /// its states, and the guards below stop the delivery. Opening again
    /// un-retires it.
    private var isRetired = false

    /// Whether the current open was blocked by the offline check. While
    /// blocked, the view model holds no state for this open (no request was
    /// ever made), so the flags derived from it must not be trusted until
    /// the next real open or retry.
    private var isBlockedOffline = false

    /// Create the coordinator over a card-edit client and the store for the
    /// backend scope the edited card belongs to.
    ///
    /// - Parameters:
    ///   - client: the typed card client for the active session. The
    ///     coordinator is the seam the app hands a session's client to, so
    ///     it is never nil here.
    ///   - store: this scope's card cache and device history. A successful
    ///     save upserts the saved snapshot here — and writes no history.
    ///   - isOffline: the device's connectivity, read at every open and
    ///     every retry. An open made while the device is known offline sends
    ///     no request at all; once a request is in flight the transport's own
    ///     offline error is what decides.
    ///   - onSaved: receives the saved `CardEnvelope` exactly once per
    ///     successful save, for the active screen to present. Dropped when
    ///     the editor is retired before the delivery lands.
    init(client: any CardEditClient, store: any CardStore,
         isOffline: @escaping @MainActor () -> Bool,
         onSaved: @escaping (CardEnvelope) -> Void) {
        self.store = store
        self.isOffline = isOffline
        self.onSaved = onSaved
        self.viewModel = CardEditViewModel(client: client)
        // The one place the shared view model's states are turned into this
        // adapter's state. It is called synchronously on the main actor, which
        // is what makes seeding and retirement exact without a hop.
        self.viewModel.onStateChange = { [weak self] editState in
            MainActor.assumeIsolated {
                self?.mirror(editState)
            }
        }
    }

    /// The coordinator over a device whose connectivity is the app's own
    /// reachability answer (nothing known to say otherwise here: the app hands
    /// this type a live session, and a session without a client shows the
    /// Settings screen, not the editor).
    convenience init(client: any CardEditClient, store: any CardStore,
                     onSaved: @escaping (CardEnvelope) -> Void) {
        self.init(client: client, store: store, isOffline: Self.alwaysOnline,
                  onSaved: onSaved)
    }

    private static let alwaysOnline: @MainActor () -> Bool = { false }

    // MARK: - The exposed gates

    /// Whether a save can be submitted right now — the shared view model's
    /// own verdict (draft present, submittable phase, structure guard), which
    /// a blocked offline open has no say in: no request was made, so the view
    /// model holds nothing for this open and its flags must not leak through.
    var canSubmit: Bool {
        guard !isBlockedOffline else { return false }
        return viewModel.canSubmit
    }

    /// Whether the persisted card can be reloaded for review — the shared
    /// view model's verdict, with the same blocked-open guard as `canSubmit`.
    var canReload: Bool {
        guard !isBlockedOffline else { return false }
        return viewModel.canReload
    }

    /// Whether the draft's list structure still matches the persisted card
    /// the next PUT would replace — the shared view model's verdict. The form
    /// edits text within a fixed structure, so this evaluates the live draft
    /// exactly as it evaluates the last recorded one.
    var structureMatchesPersisted: Bool {
        viewModel.structureMatchesPersisted
    }

    // MARK: - Open

    /// Open the editor for `cardID`: fetch the current card (with its ETag)
    /// through the shared view model and seed the draft from it. A device
    /// known offline never reaches the client: the open ends in a retryable
    /// offline failure, and `retryOpen()` re-runs this check.
    ///
    /// A replacement open retires everything the replaced open left in
    /// flight — the pending snapshot delivery is cancelled and cleared here,
    /// and the core operation is cancelled on both branches (the offline
    /// branch in `blockOpen`, the online branch inside `viewModel.open`) —
    /// so a late result for the old card cannot repaint this one.
    func open(cardID: UUID) {
        isRetired = false
        deliverTask?.cancel()
        deliverTask = nil
        guard !isOffline() else {
            blockOpen(cardID: cardID)
            return
        }
        isBlockedOffline = false
        viewModel.open(cardID: cardID)
    }

    /// The offline-blocked open, shared by `open` and `retryOpen`: cancel
    /// the core operation the replaced open left running *before* publishing
    /// the failure, because `viewModel.cancel()` mirrors an `.idle` state
    /// synchronously — the blocked state must be published after that
    /// callback, or the idle mirror would overwrite it.
    private func blockOpen(cardID: UUID) {
        viewModel.cancel()
        isBlockedOffline = true
        draft = nil
        var blocked = CardEditState(phase: .loadingFailed, cardID: cardID)
        blocked.failure = Self.offlineFailure
        state = blocked
    }

    /// Retry a failed initial open through the open path, never through the
    /// reload path: a failed open has no draft to retain and nothing to
    /// review, so the retry re-fetches and re-seeds (the shared view model's
    /// `retryOpen`). The offline gate is re-read on *every* retry, not only
    /// when the previous open was already blocked: a device that has gone
    /// offline since a regular failed open sends no request and reports the
    /// retryable offline failure like any blocked open. Once the device is
    /// back, a retry of an adapter-blocked open goes straight through the
    /// core open path (the view model holds no state for it); a retry of a
    /// core failure re-runs the view model's own open path.
    func retryOpen() {
        guard let cardID = state.cardID else {
            viewModel.retryOpen()
            return
        }
        if isOffline() {
            blockOpen(cardID: cardID)
            return
        }
        if isBlockedOffline {
            viewModel.open(cardID: cardID)
        } else {
            viewModel.retryOpen()
        }
    }

    // MARK: - Save

    /// Submit the current draft through the shared view model, which validates
    /// it, checks the structure guard against the *submitted* draft, and PUTs
    /// the complete content with the exact strong `If-Match` revision. A stale
    /// revision (412) surfaces as `.conflict` with the draft retained; the one
    /// automatic re-read is the client's, inside `saveCard` — nothing here
    /// issues an additional conflict GET.
    func save() {
        guard !isBlockedOffline, let draft else { return }
        viewModel.save(draft: draft)
    }

    // MARK: - Explicit reload

    /// Reload the current card for review through the shared view model's
    /// reload path — the one that *retains* the draft, unlike `retryOpen`'s
    /// open path. The reloaded revision becomes the one an explicit
    /// resubmission carries.
    func reloadCurrent() {
        guard !isBlockedOffline else { return }
        viewModel.reloadCurrent()
    }

    // MARK: - Cancel

    /// Retire the editor: stop the view model (its in-flight operation's late
    /// result is dropped by its own cancellation guard) and drop every pending
    /// delivery, so no callback of this editor can update the active screen
    /// afterwards. The persisted card is untouched — a cancel issues no save.
    func cancel() {
        isRetired = true
        deliverTask?.cancel()
        deliverTask = nil
        viewModel.cancel()
    }

    // MARK: - State plumbing

    /// Turn one state the shared view model reported into this adapter's
    /// state, and run the two effects the view model has no idea about:
    /// seeding the draft, and delivering a saved correction.
    private func mirror(_ next: CardEditState) {
        state = next
        switch next.phase {
        case .idle:
            draft = nil
            isBlockedOffline = false
        case .loading:
            // The view model distinguishes an initial open from a deliberate
            // reload by its own draft: nil on the former, retained on the
            // latter. The same distinction clears this adapter's draft for a
            // new open and keeps the latest local edits across a reload.
            if next.draft == nil { draft = nil }
        case .editing:
            // A successful initial open seeds the draft from the fetched card.
            isBlockedOffline = false
            draft = next.draft
        case .saved:
            // A successful save re-seeds the draft with the saved content and
            // delivers the saved card: upsert the snapshot, then hand it to
            // the active screen.
            if let saved = next.saved {
                draft = saved.card.content
                deliverSaved(saved.card)
            }
        case .conflict, .reloaded, .loadingFailed, .reloadFailed, .saving,
             .invalid, .failed:
            // The draft is retained through every one of these: a conflict, a
            // reload, a validation report and a connectivity failure all keep
            // the latest local edits exactly as they are.
            break
        }
    }

    /// Deliver one successful save: upsert the saved card's snapshot into
    /// this scope's store — the correction replaces the stored snapshot and
    /// adds no history entry, because `recordCompletion` is never reached
    /// here — and then pass the card to the active screen.
    ///
    /// A refused snapshot write does not un-save the correction: the backend
    /// already stored it, and the screen still hears about it (ADR 0001: a
    /// failed local save never discards the delivered card). Retirement is
    /// the one thing that drops the delivery: a cancelled editor's callback
    /// lands nowhere (GH-69 AC4), and a newer save's delivery replaces this
    /// one's.
    private func deliverSaved(_ card: CardEnvelope) {
        deliverTask?.cancel()
        // The store is captured on its own: binding `self` across the
        // awaited write would keep a coordinator the session has already
        // released alive until the write returns. The liveness check before
        // the write reads the weak reference without binding it; `self` is
        // reacquired only after the await, and retirement and cancellation
        // are rechecked before the callback.
        let store = self.store
        deliverTask = Task { @MainActor [weak self] in
            guard self?.isRetired == false, !Task.isCancelled else { return }
            try? await store.upsert(card)
            guard let self, !self.isRetired, !Task.isCancelled else { return }
            self.onSaved(card)
        }
    }

    // MARK: - Failures

    /// The failure a blocked offline open ends in: the same words and the
    /// same retryability the lookup surface gives a device with no connection
    /// (ADR 0001 item 7: `failureCode: null`-class client failures end
    /// retryable — reconnecting is the fix).
    private static let offlineFailure = LookupFailure(
        code: "offline",
        message: "You appear to be offline. Reconnect, then try again.",
        retryable: true)
}