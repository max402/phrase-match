import Foundation

/// The slice of the typed client (T-011) the card editor consumes: the
/// card fetch with its strong ETag and the compare-and-set card save.
///
/// `PhraseMatchClient` conforms; tests supply a gated fake so the open,
/// save, conflict, and reload paths are controlled call by call.
public protocol CardEditClient: Sendable {
    /// The card with its strong ETag (`"<revision>"`) — card and ETag are
    /// fetched together so the editor never works from a stale revision
    /// (T-013 architect note).
    func fetchCard(id: UUID) async throws -> FetchedCard
    /// `PUT /cards/{id}`: the complete content with the exact strong
    /// `If-Match: "<revision>"` precondition. On a stale revision the
    /// client re-reads the current card and throws
    /// `.conflict(current:)` — with the re-read card, or `nil` when the
    /// re-read itself failed (plan §4).
    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard
}

extension PhraseMatchClient: CardEditClient {}

/// The lifecycle phase of the card editor.
///
/// Every phase that still carries a user draft keeps it intact: validation
/// errors (`.invalid`), connectivity failures (`.failed`), and stale
/// revisions (`.conflict`, `.reloadFailed`) never discard unsaved input
/// (T-014 acceptance, plan §5.5).
public enum CardEditPhase: Equatable, Sendable {
    /// The editor is closed.
    case idle
    /// The current card is being fetched before editing starts (or a
    /// deliberate reload is in flight; `CardEditState.draft` tells the two
    /// apart — nil on the initial open, retained on a reload).
    case loading
    /// The initial card fetch failed.
    case loadingFailed
    /// Editing an open draft; `CardEditState.submitRevision` is the
    /// revision the next save submits against.
    case editing
    /// A save is in flight.
    case saving
    /// The save succeeded; `CardEditState.saved` carries the new revision.
    case saved
    /// A stale revision (412). The draft is retained;
    /// `CardEditState.persistedForReview` is the current persisted card
    /// when the client's post-conflict re-read succeeded, and nil when it
    /// did not — in which case an explicit reload is required before
    /// resubmission (T-011 architect note).
    case conflict
    /// An explicit reload completed: `CardEditState.persistedForReview`
    /// holds the current card for review and the draft can be resubmitted
    /// against its revision.
    case reloaded
    /// The explicit reload failed; the draft is retained and reload can be
    /// retried.
    case reloadFailed
    /// Validation rejected the draft, and `CardEditState.validationErrors`
    /// lists the problems while the draft is retained. Either the client's own
    /// checks caught it before any request, or the backend rejected the body it
    /// was sent with `400 invalid_request`, which is how the rules this client
    /// defers to it come back — duplicate phrases above all. See
    /// `CardContentValidator` and `runSave`.
    case invalid
    /// The save failed: at the transport level, with a non-conflict HTTP
    /// status, or because the client refused the body it was about to send
    /// as over the request cap. The draft is retained and can be
    /// resubmitted against the same revision — for an oversized body, after
    /// shortening it.
    case failed
}

/// The full state of the card editor, mirrored by `onStateChange` for the
/// view layer.
///
/// A value type so the tests can assert whole states. The draft lives in
/// `draft` from the moment the editor opens (and is retained — replaced
/// only by the saved content — through every failure), `submitRevision` is
/// the revision the next `save` submits against, and `persistedForReview`
/// is the latest known persisted card offered for review after a conflict
/// or an explicit reload.
public struct CardEditState: Equatable, Sendable {
    public var phase: CardEditPhase
    public var cardID: UUID?
    public var draft: CardContent?
    public var submitRevision: Int?
    public var failure: LookupFailure?
    public var validationErrors: [String]
    public var persistedForReview: CardEnvelope?
    public var saved: FetchedCard?

    public init(phase: CardEditPhase = .idle,
                cardID: UUID? = nil,
                draft: CardContent? = nil,
                submitRevision: Int? = nil,
                failure: LookupFailure? = nil,
                validationErrors: [String] = [],
                persistedForReview: CardEnvelope? = nil,
                saved: FetchedCard? = nil) {
        self.phase = phase
        self.cardID = cardID
        self.draft = draft
        self.submitRevision = submitRevision
        self.failure = failure
        self.validationErrors = validationErrors
        self.persistedForReview = persistedForReview
        self.saved = saved
    }
}

/// Drives the Mac card-correction editor (T-014): opens the *current*
/// card for editing, submits the full edited content with the current
/// revision through the T-011 client, and survives every failure without
/// losing the draft.
///
/// Semantics required by the task and plan §5.5:
/// - `open(cardID:)` fetches the card *and its ETag together* before
///   editing (T-013 architect note), so even an older history entry opens
///   against the newest persisted revision.
/// - `save(draft:)` validates the draft client-side, then submits the
///   complete content with the exact strong `If-Match` revision. A success
///   adopts the returned revision, so the current view and a later lookup
///   of the same key show the saved text.
/// - A stale revision does not replace the stored card: `.conflict` keeps
///   the draft, offers the re-read current card for review, and requires
///   an explicit resubmission against that revision. When the re-read
///   failed (`.conflict(current: nil)`), an explicit `reloadCurrent()` is
///   required before resubmission (T-011 architect note).
/// - Validation errors and connectivity failures preserve the unsaved
///   input; `cancel()` leaves the persisted card alone.
@MainActor
public final class CardEditViewModel {
    /// The current state, mirrored by `onStateChange` for the view layer.
    public private(set) var state = CardEditState()

    /// Called synchronously on the main actor after every state change.
    public var onStateChange: ((CardEditState) -> Void)?

    private let client: (any CardEditClient)?
    /// The latest known persisted card: its source is checked verbatim
    /// against the draft (plan §3: edits carry the source verbatim) and
    /// its content seeds the draft.
    private var openedCard: CardEnvelope?

    private var task: Task<Void, Never>?

    /// Test seam: the in-flight task, so tests can await its exit instead
    /// of guessing when an open, save, or reload has finished.
    var runningTask: Task<Void, Never>? { task }

    /// Create the view model.
    ///
    /// - Parameter client: the card-edit client; nil (an invalid
    ///   `PHRASEMATCH_BASE_URL` override) makes every operation fail with
    ///   a configuration error instead of the editor crashing.
    public init(client: (any CardEditClient)? = nil) {
        self.client = client
    }

    /// Whether a save can be submitted right now. Two conditions beyond
    /// the phase guard (T-014 review round 1 MUST_FIX 3 + 4):
    /// - the requested card must have populated the draft — a failed
    ///   initial open carries none, and Save must not be enabled against
    ///   a form the reused editor never filled;
    /// - the draft's list structure must match the persisted card the next
    ///   PUT would replace: the form cannot add, remove, or reorder entries
    ///   (T-014 out of scope), so a changed structure blocks submission and
    ///   the draft is preserved for manual recovery. The guard stays active
    ///   in *every* submittable phase (T-014 review round 2 MUST_FIX 2): a
    ///   conflict keeps the re-read card in `persistedForReview` through a
    ///   failed resubmission (`.invalid`, `.failed`), and the next PUT still
    ///   replaces the full content, so dropping the guard with the phase
    ///   would let a structurally different draft slip past it. It applies
    ///   to the *first* save too (PR 23 review finding 1): before any
    ///   conflict or reload nothing is on review, yet that PUT is still a
    ///   full replacement of the opened card, so appending an entry there
    ///   used to slip through and the backend accepted it.
    public var canSubmit: Bool {
        guard state.draft != nil else { return false }
        switch state.phase {
        case .editing, .saved, .invalid, .failed:
            return structureMatchesPersisted
        case .conflict, .reloaded:
            return state.persistedForReview != nil
                && structureMatchesPersisted
        case .idle, .loading, .saving, .loadingFailed, .reloadFailed:
            return false
        }
    }

    /// Whether the persisted card the next PUT would replace carries the
    /// same list structure as the draft: the target count, each target's
    /// variant and warning counts, and the usage-note count. The PUT
    /// replaces the *full* content, and the form cannot represent entries
    /// the persisted card has (or lacks), so a structure change blocks
    /// submission instead of silently overwriting lists the user cannot see
    /// the form for (T-014 review round 1 MUST_FIX 4, extended to the first
    /// save by PR 23 review finding 1). True only when nothing is known
    /// about the persisted card.
    public var structureMatchesPersisted: Bool {
        guard let draft = state.draft else { return true }
        return Self.structureMatches(draft, persisted: persistedComparison)
    }

    /// The persisted card the next submission compares against and would
    /// replace: the card put on review by a conflict or an explicit reload,
    /// and otherwise the card currently being edited.
    ///
    /// The two are the same document whenever a submission is possible —
    /// every path that sets `submitRevision` records the same card: `open`
    /// and `runReload` store what they fetched, a conflict with a successful
    /// re-read adopts it, a success adopts the returned card, and a conflict
    /// whose re-read failed keeps the previous card *and* its revision while
    /// blocking submission until a reload succeeds. Comparing against it
    /// therefore covers the first save exactly as it covers a conflict
    /// retry, which is what PR 23 review finding 1 asks for.
    private var persistedComparison: CardEnvelope? {
        state.persistedForReview ?? openedCard
    }

    /// Whether `candidate`'s editable list counts match the persisted card
    /// the next PUT would replace (nothing known about it — always true).
    /// `save` validates the *submitted* draft through this rather than
    /// relying on `canSubmit` alone (T-014 review round 3 MUST_FIX 1):
    /// `canSubmit` evaluates the *previous* `state.draft`, so the first
    /// conflict retry could otherwise send a structurally changed draft
    /// and overwrite the stored card with entries the form cannot show.
    private static func structureMatches(_ candidate: CardContent,
                                         persisted: CardEnvelope?) -> Bool {
        guard let persisted else { return true }
        return listStructure(candidate) == listStructure(persisted.content)
    }

    /// The editable list counts of one content document, in a comparable
    /// order: usage notes, then each target's variants and warnings.
    private static func listStructure(_ content: CardContent) -> [Int] {
        var counts = [content.usageNotes.count]
        for target in content.targets {
            counts.append(target.variants.count)
            counts.append(target.warnings.count)
        }
        return counts
    }

    /// Whether an explicit reload of the current card can be requested.
    /// A failed *initial* fetch is not here: there is no draft to retain
    /// and nothing to review, so its retry goes through the open path
    /// (`retryOpen()`) instead (T-014 review round 1 MUST_FIX 3).
    public var canReload: Bool {
        guard state.cardID != nil else { return false }
        switch state.phase {
        case .editing, .conflict, .reloaded, .reloadFailed, .failed:
            return true
        case .idle, .loading, .saving, .saved, .invalid, .loadingFailed:
            return false
        }
    }

    // MARK: - Open

    /// Open the editor for `cardID`: fetch the current card (with its ETag)
    /// and start editing from its content at its current revision. Any
    /// in-flight operation is superseded.
    public func open(cardID: UUID) {
        task?.cancel()
        openedCard = nil
        var next = CardEditState(phase: .loading, cardID: cardID)
        setState(&next)
        guard client != nil else {
            var failed = next
            failed.phase = .loadingFailed
            failed.failure = Self.notConfiguredFailure()
            setState(&failed)
            return
        }
        task = Task { [weak self] in
            await self?.runOpen(cardID: cardID)
        }
    }

    private func runOpen(cardID: UUID) async {
        guard let client else {
            var next = state
            next.phase = .loadingFailed
            next.failure = Self.notConfiguredFailure()
            setState(&next)
            return
        }
        do {
            let fetched = try await client.fetchCard(id: cardID)
            guard !Task.isCancelled else { return }
            openedCard = fetched.card
            var next = state
            next.phase = .editing
            next.draft = fetched.card.content
            next.submitRevision = fetched.card.revision
            next.failure = nil
            next.validationErrors = []
            next.persistedForReview = nil
            next.saved = nil
            setState(&next)
        } catch {
            guard !Task.isCancelled else { return }
            var next = state
            next.phase = .loadingFailed
            next.failure = Self.failure(from: error)
            setState(&next)
        }
    }

    /// Retry a failed *initial* fetch through the open path (T-014 review
    /// round 1 MUST_FIX 3): re-runs `open`, so a successful retry enters
    /// `.editing` with the requested card's content as the draft at its
    /// current revision, and the view rebuilds its form from it. The
    /// explicit-reload path is not used here — it retains whatever draft
    /// exists (none on a failed open) and would land in `.reloaded`
    /// against a form the reused editor never populated.
    public func retryOpen() {
        guard let cardID = state.cardID else { return }
        open(cardID: cardID)
    }

    // MARK: - Save

    /// Validate `draft` and submit the complete content with the current
    /// revision (plan §5.5: the correction becomes the stored result for
    /// the key via a compare-and-set). A no-op while no submission is
    /// allowed — including a stale revision whose re-read failed, which
    /// must be explicitly reloaded first — and when the *submitted*
    /// draft's list counts differ from the persisted card the PUT would
    /// replace: `canSubmit` alone checks the previous `state.draft`, so the
    /// first conflict retry could otherwise send a structurally changed
    /// draft and overwrite the stored card (T-014 review round 3 MUST_FIX
    /// 1). The comparison is against that card rather than only a card on
    /// review, so an entry appended before the *first* save is blocked as
    /// firmly as one appended before a conflict retry (PR 23 review finding
    /// 1).
    public func save(draft: CardContent) {
        guard canSubmit,
              let cardID = state.cardID,
              let revision = state.submitRevision,
              Self.structureMatches(draft, persisted: persistedComparison)
        else { return }

        var next = state
        // The draft is recorded before validation so an invalid or failed
        // submission still preserves the unsaved input in the state (and
        // therefore in the editor).
        next.draft = draft
        let errors = CardContentValidator.validate(
            draft, originalSource: openedCard?.content.source)
        if !errors.isEmpty {
            next.phase = .invalid
            next.validationErrors = errors
            next.failure = nil
            setState(&next)
            return
        }
        next.phase = .saving
        next.validationErrors = []
        next.failure = nil
        setState(&next)
        task = Task { [weak self] in
            await self?.runSave(cardID: cardID, revision: revision, content: draft)
        }
    }

    private func runSave(cardID: UUID, revision: Int, content: CardContent) async {
        guard let client else {
            var next = state
            next.phase = .failed
            next.failure = Self.notConfiguredFailure()
            setState(&next)
            return
        }
        do {
            let fetched = try await client.saveCard(id: cardID,
                                                    revision: revision,
                                                    content: content)
            guard !Task.isCancelled else { return }
            openedCard = fetched.card
            var next = state
            next.phase = .saved
            next.saved = fetched
            next.draft = fetched.card.content
            next.submitRevision = fetched.card.revision
            // The saved card supersedes any conflict/reload review.
            next.persistedForReview = nil
            setState(&next)
        } catch {
            guard !Task.isCancelled else { return }
            // A stale revision is typed by the client either way: with the
            // re-read current card when available, or nil when the re-read
            // failed (plan §4). Both keep the draft; only the re-read card
            // can be reviewed and resubmitted against immediately.
            if case .conflict(let current)? = error as? PhraseMatchClientError {
                var next = state
                next.phase = .conflict
                next.persistedForReview = current
                next.saved = nil
                next.failure = nil
                if let current {
                    openedCard = current
                    next.submitRevision = current.revision
                }
                setState(&next)
            } else if let clientError = error as? PhraseMatchClientError,
                      case .http(status: 400, error: .some(let envelope)) = clientError,
                      envelope.code == "invalid_request" {
                // The backend rejected the body it was sent. That is the rule
                // this client leaves to it — whether one phrase duplicates
                // another (`CardContentValidator`'s type doc comment) — and the
                // verdict is the same kind of problem the client's own checks
                // report, so it takes the same path: the backend's message
                // goes into the validation report the editor already renders,
                // while the draft, the revision it submits against, and any
                // card on review for comparison all stay put. The writer fixes
                // the phrase the backend named and saves again against the
                // revision it already had (PR 23 review round 2 P1).
                var next = state
                next.phase = .invalid
                next.validationErrors = [envelope.message]
                next.failure = nil
                setState(&next)
            } else {
                var next = state
                next.phase = .failed
                next.failure = Self.failure(from: error)
                setState(&next)
            }
        }
    }

    // MARK: - Explicit reload

    /// Reload the current card for review without touching the draft
    /// (T-014 acceptance: "The draft stays visible while the user reloads
    /// and reviews the current values"). The reloaded revision becomes the
    /// one an explicit resubmission carries.
    public func reloadCurrent() {
        guard canReload, let cardID = state.cardID else { return }
        var next = state
        next.phase = .loading
        next.failure = nil
        next.validationErrors = []
        setState(&next)
        task = Task { [weak self] in
            await self?.runReload(cardID: cardID)
        }
    }

    private func runReload(cardID: UUID) async {
        guard let client else {
            var next = state
            next.phase = .reloadFailed
            next.failure = Self.notConfiguredFailure()
            setState(&next)
            return
        }
        do {
            let fetched = try await client.fetchCard(id: cardID)
            guard !Task.isCancelled else { return }
            openedCard = fetched.card
            var next = state
            next.phase = .reloaded
            next.persistedForReview = fetched.card
            next.submitRevision = fetched.card.revision
            next.saved = nil
            setState(&next)
        } catch {
            guard !Task.isCancelled else { return }
            var next = state
            next.phase = .reloadFailed
            next.failure = Self.failure(from: error)
            setState(&next)
        }
    }

    // MARK: - Cancel

    /// Close the editor: cancel any in-flight operation and reset to
    /// `idle`. The persisted card is untouched — a cancel issues no save
    /// (T-014 acceptance), and an in-flight save's late result cannot
    /// repaint because the task is cancelled.
    public func cancel() {
        task?.cancel()
        openedCard = nil
        var next = CardEditState()
        setState(&next)
    }

    // MARK: - State plumbing

    private func setState(_ next: inout CardEditState) {
        state = next
        onStateChange?(state)
    }

    // MARK: - Failure mapping

    /// Map a thrown error onto a user-presentable failure, mirroring
    /// `HistoryViewModel.failure(from:)` with save-aware wording. Two cases
    /// never reach here because `runSave` handles them separately: the
    /// conflict, and a `400 invalid_request`, which is a validation error
    /// rather than a failure to report.
    static func failure(from error: any Error) -> LookupFailure {
        guard let clientError = error as? PhraseMatchClientError else {
            return LookupFailure(
                code: "save_failed",
                message: "The card could not be saved. Try again.",
                retryable: true
            )
        }
        switch clientError {
        case .http(_, .some(let envelope)):
            return LookupFailure(
                code: envelope.code, message: envelope.message, retryable: envelope.retryable
            )
        case .timeout:
            return LookupFailure(
                code: "timeout",
                message: "The request took too long. Try again.",
                retryable: true
            )
        case .offline:
            // No connection on this device at all: the draft survives either
            // way, and retrying once the connection is back is the fix.
            return LookupFailure(
                code: "offline",
                message: "You appear to be offline. Reconnect, then try again.",
                retryable: true
            )
        case .unreachable:
            return LookupFailure(
                code: "unreachable",
                message: "Could not find the PhraseMatch backend at its address. "
                    + "Check the address, then try again.",
                retryable: true
            )
        case .transport:
            return LookupFailure(
                code: "transport",
                message: "Could not reach the PhraseMatch backend. "
                    + "Check that it is running, then try again.",
                retryable: true
            )
        case .invalidResponse:
            return LookupFailure(
                code: "invalid_response",
                message: "The backend sent an unreadable response.",
                retryable: false
            )
        case .requestBodyTooLarge:
            // Rejected locally, before the PUT: resubmitting the same draft
            // would be refused the same way, so the fix is to shorten the
            // text, not to try again.
            return LookupFailure(
                code: "payload_too_large",
                message: "This correction is too large to save: the card is over the "
                    + "\(PhraseMatchClient.maxRequestBodyBytes / 1024) KiB limit the "
                    + "backend accepts. Shorten the longest notes or examples — every "
                    + "field can be within its own limit and the whole card still too "
                    + "long — then save again. Your draft is kept.",
                retryable: false
            )
        case .http:
            return LookupFailure(
                code: "http_error",
                message: "The backend rejected the request.",
                retryable: true
            )
        default:
            return LookupFailure(
                code: "save_failed",
                message: "The card could not be saved. Try again.",
                retryable: true
            )
        }
    }

    private static func notConfiguredFailure() -> LookupFailure {
        LookupFailure(
            code: "not_configured",
            message: "The PhraseMatch backend URL is not a valid loopback URL. "
                + "Check PHRASEMATCH_BASE_URL.",
            retryable: false
        )
    }
}

// MARK: - Client-side content validation

/// Client-side validation of edited card content, mirroring the plan §3
/// invariants the backend enforces on `PUT /cards/{id}` that this client can
/// decide alone: whitespace-only text and control characters in single-line
/// fields are rejected, text length caps follow the schema, each target keeps
/// its fixed language and entry counts, and the source travels verbatim: the
/// stored code points, not a canonically equivalent spelling of them.
///
/// Whether one phrase duplicates another — within a target's variants, or one
/// of its warnings against a ranked variant — is **not** checked here. The
/// rule is the backend's `CardContentValidator.invariantViolations` applied
/// with the backend's `PhraseNormalization`, and this client cannot reproduce
/// that normalization: the two runtimes build theirs on different Unicode
/// versions, so a pair one folds together the other keeps apart. Probed side
/// by side on 2026-12-12 (swift 6.4.2 on macOS 27 Foundation against the
/// backend's pinned OpenJDK 21.0.11):
///
/// - `Α-Σ` and `α-σ`: the POSIX-locale lowercasing `normalize` below folds
///   both to `α-σ`; `Locale.ROOT` lowercasing applies the final-sigma rule to
///   the first and yields `α-ς` (`Normalization.kt:46`), so the backend
///   accepts a card holding both.
/// - CYRILLIC CAPITAL LETTER TJE (U+1C89) and CYRILLIC SMALL LETTER TJE
///   (U+1C8A): Foundation's tables assign the pair and lowercase the capital
///   to the small, so the two normalize alike; the pinned JDK predates both
///   code points — unassigned there, so no case mapping applies and they stay
///   distinct.
///
/// A stored target may therefore hold either pair as two entries the backend
/// accepted, and a local verdict on such a pair rejected an edit of an
/// unrelated field — the *meaning* — so the correction never reached the PUT
/// at all. Deferring every phrase comparison instead costs one round trip on
/// a genuine duplicate and gains a client that cannot be wrong about the
/// backend's own rule: `400 invalid_request` comes back through `runSave`,
/// which reports the backend's message as a validation error and leaves the
/// draft and its revision in place for the writer to fix the phrase named.
///
/// Validation runs before any request for the invariants it does own, so
/// those are caught without a round trip — and, per the task, no rejection
/// ever discards the draft.
public enum CardContentValidator {
    /// Canonical phrase normalization per plan §3 and the backend's
    /// `PhraseNormalization`: Unicode NFC, Unicode whitespace collapsed
    /// (NBSP included) by *Unicode scalars*, trimmed, lowercased as
    /// root-like as this runtime gets, then NFC again. Punctuation, accents,
    /// and distinctions such as е/ё survive.
    ///
    /// What this is used for now is required-field detection — a field is
    /// blank when it normalizes to nothing, which is the backend's own test
    /// (`Normalization.kt:46`) — not phrase comparison: case-mapping
    /// differences between the runtimes make this normalization unfit to
    /// decide duplicates with, so that rule goes to the backend (see the
    /// type's doc comment).
    ///
    /// The whitespace collapse runs on scalars, not `Character`s (T-014
    /// review round 2 MUST_FIX 3): a combining mark that follows a space
    /// joins that space into a single grapheme cluster whose
    /// `isWhitespace` follows the space, so a character-based split drops
    /// the mark together with the separator — `"a \u{0301}b"` normalized
    /// to `"a b"` — although the backend collapses whitespace by scalars and
    /// preserves the mark. The final NFC is applied *after* lowercasing:
    /// lowercasing can produce decomposable sequences, and the backend
    /// compares the canonical form. The *initial* NFC pass matches the
    /// backend's documented sequence (T-014 review round 3
    /// NICE_TO_HAVE): uppercase `J` + U+030C has no composed uppercase
    /// form, so the first pass leaves it decomposed and lowercasing
    /// yields `j` + U+030C — only the final NFC composes it to U+01F0,
    /// and the result re-normalizes to itself (idempotence).
    public static func normalize(_ text: String) -> String {
        let precomposed = text.precomposedStringWithCanonicalMapping
        var collapsed = String.UnicodeScalarView()
        var pendingSeparator = false
        for scalar in precomposed.unicodeScalars {
            if scalar.properties.isWhitespace {
                // A separator only becomes pending *between* content
                // scalars, so leading and trailing runs trim.
                if !collapsed.isEmpty { pendingSeparator = true }
                continue
            }
            if pendingSeparator {
                collapsed.append(" ")
                pendingSeparator = false
            }
            collapsed.append(scalar)
        }
        return String(collapsed)
            .lowercased(with: Locale(identifier: "en_POSIX"))
            .precomposedStringWithCanonicalMapping
    }

    /// Whether `text` carries a Unicode control character — category `Cc`
    /// (C0, DEL, and C1, including U+0085 NEL) — mirroring the backend's
    /// single-line field rule (plan §3). Format characters (Cf) and the
    /// line/paragraph separators are *allowed*: the backend rejects only
    /// `Cc`, so a stored source that legitimately carries a format
    /// character must survive the verbatim-source check instead of being
    /// rejected as uneditable (T-014 review round 1 MUST_FIX 5).
    public static func containsControlCharacters(_ text: String) -> Bool {
        text.unicodeScalars.contains { scalar in
            scalar.properties.generalCategory == .control
        }
    }

    /// The length in Unicode code points — the unit the schema's length
    /// keywords and the backend use ("above 160 Unicode characters",
    /// §4). `String.count` counts grapheme clusters and under-counts any
    /// text with combining sequences (T-014 review round 1 MUST_FIX 5).
    static func codePointCount(_ text: String) -> Int {
        text.unicodeScalars.count
    }

    /// Validate `content` as a complete PUT body. `originalSource` is the
    /// opened card's source; when provided, the draft must carry it
    /// verbatim (plan §3: edits never change the source). Returns one
    /// message per problem; an empty array means the draft may be
    /// submitted.
    public static func validate(_ content: CardContent,
                                originalSource: CardSource? = nil) -> [String] {
        var errors: [String] = []

        // The source travels verbatim, and "verbatim" means the *stored
        // code points*: Swift's `String ==` is Unicode canonical
        // equivalence, so it calls the precomposed `ё` (U+0451) equal to `е`
        // followed by a combining diaeresis (U+0435 U+0308). The backend
        // compares the source phrase character for character with
        // normalization playing no role (`CardContentValidator
        // .validateEditContent`), so it rejects that rewrite while the
        // editor would happily send it. Phrase and language are compared
        // separately, in UTF-8 bytes, exactly as the two rules are separate
        // there (PR 23 review finding 4).
        if let originalSource,
           !content.source.phrase.utf8.elementsEqual(originalSource.phrase.utf8) {
            errors.append("The source phrase cannot be edited.")
        }
        if let originalSource,
           !content.source.language.utf8.elementsEqual(originalSource.language.utf8) {
            errors.append("The source language cannot be edited.")
        }
        checkSingleLine(content.source.phrase, field: "Source phrase",
                        maxLength: 160, errors: &errors)
        checkNote(content.meaning, field: "Meaning", errors: &errors)

        guard content.targets.count == 2,
              content.targets[0].language == "de",
              content.targets[1].language == "en"
        else {
            errors.append("Targets must be German then English, unchanged.")
            return errors
        }
        for target in content.targets {
            errors.append(contentsOf: validateTarget(target))
        }

        if content.usageNotes.count > 4 {
            errors.append("There must be at most 4 usage notes.")
        }
        for (index, note) in content.usageNotes.enumerated() {
            checkNote(note, field: "Usage note \(index + 1)", errors: &errors)
        }

        if !["imagery", "unknown"].contains(content.origin.status) {
            errors.append("Origin status must be imagery or unknown.")
        }
        checkNote(content.origin.note, field: "Origin note", errors: &errors)

        return errors
    }

    private static func validateTarget(_ target: CardTarget) -> [String] {
        var errors: [String] = []
        let name = target.language == "de" ? "German" : "English"

        // Whether one phrase duplicates another in this target — another
        // variant, or one of the warnings against a ranked variant — is the
        // backend's decision, not a check here: see the type's doc comment
        // for why, and `runSave` for where its verdict lands.
        guard (1...3).contains(target.variants.count) else {
            errors.append("\(name) must have between 1 and 3 variants.")
            return errors
        }
        for (index, variant) in target.variants.enumerated() {
            let label = "\(name) variant \(index + 1)"
            checkSingleLine(variant.phrase, field: "\(label) phrase",
                            maxLength: 160, errors: &errors)
            checkSingleLine(variant.register, field: "\(label) register",
                            maxLength: 60, errors: &errors)
            checkNote(variant.closenessNote, field: "\(label) closeness note",
                      errors: &errors)
            checkNote(variant.example, field: "\(label) example",
                      errors: &errors)
        }

        if target.warnings.count > 3 {
            errors.append("\(name) must have at most 3 warnings.")
        }
        for (index, warning) in target.warnings.enumerated() {
            let label = "\(name) warning \(index + 1)"
            checkSingleLine(warning.phrase, field: "\(label) phrase",
                            maxLength: 160, errors: &errors)
            checkNote(warning.note, field: "\(label) note", errors: &errors)
        }
        return errors
    }

    /// A single-line field: required (non-whitespace), within `maxLength`
    /// Unicode code points, and free of control characters.
    private static func checkSingleLine(_ text: String, field: String,
                                        maxLength: Int,
                                        errors: inout [String]) {
        if normalize(text).isEmpty {
            errors.append("\(field) is required.")
        } else if codePointCount(text) > maxLength {
            errors.append("\(field) must be at most \(maxLength) characters.")
        } else if containsControlCharacters(text) {
            errors.append("\(field) must not contain control characters.")
        }
    }

    /// A note field (meaning, closeness note, example, usage note, warning
    /// note, origin note): required, within 400 Unicode code points, and
    /// free of control characters. The backend treats *every* card text
    /// field as single-line — notes and examples included — and rejects
    /// control characters there, so the local check rejects them too
    /// rather than deferring to a round trip that would fail identically
    /// (T-014 review round 1 MUST_FIX 5).
    private static func checkNote(_ text: String, field: String,
                                  errors: inout [String]) {
        if normalize(text).isEmpty {
            errors.append("\(field) is required.")
        } else if codePointCount(text) > 400 {
            errors.append("\(field) must be at most 400 characters.")
        } else if containsControlCharacters(text) {
            errors.append("\(field) must not contain control characters.")
        }
    }
}
