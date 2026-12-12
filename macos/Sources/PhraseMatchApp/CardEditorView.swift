import AppKit
import PhraseMatchCore

/// The card-correction editor (T-014): the writer corrects the meaning,
/// the existing variant fields, the usage and warning text, and the origin
/// status and note of a completed card. The source phrase, its language,
/// and the target languages stay read-only; adding, removing, or
/// reordering entries is deferred.
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The view
/// only mirrors `CardEditViewModel` state (T-014):
///
/// - The form is rebuilt from the draft when the editor opens and once
///   more after a successful save, so the current view shows the saved
///   text at the new revision.
/// - Failures never rebuild the form: validation errors, connectivity
///   failures, and stale revisions keep the unsaved input visible and
///   editable (the view model retains it in its state as well).
/// - A stale revision offers the latest persisted card for review below
///   the form and an explicit **Reload current values** control before
///   resubmission when the client's post-conflict re-read failed.
@MainActor
final class CardEditorView: NSView {
    /// Called with the saved card after a successful save, so `RootView`
    /// can re-render the completed card with the saved text.
    var onSaved: ((FetchedCard) -> Void)?

    /// Called by the Cancel/Done control and by Escape: the editor closes
    /// and `RootView` dismisses its window.
    var onCancel: (() -> Void)?

    private let viewModel: CardEditViewModel

    // MARK: - Form field references

    /// The source is read-only: displayed, never edited. `formSource` is
    /// the immutable card source that `collectDraft()` carries verbatim.
    private var formSource: CardSource?
    private var sourceLabel: NSTextField?
    /// Internal so the offscreen regression tests can assert the draft
    /// stays visible in the form after a failed conflict retry (T-014
    /// review round 2 MUST_FIX 2).
    var meaningField: NSTextField?
    private var targetGroups: [TargetGroup] = []
    private var usageNoteFields: [NSTextField] = []
    private var originStatusPopup: NSPopUpButton?
    private var originNoteField: NSTextField?

    /// The editable fields of one target, parallel to its content.
    private struct TargetGroup {
        var language: String
        var variantFields: [VariantFields]
        var warningFields: [WarningFields]
    }

    private struct VariantFields {
        var phrase: NSTextField
        var register: NSTextField
        var closenessNote: NSTextField
        var example: NSTextField
    }

    private struct WarningFields {
        var phrase: NSTextField
        var note: NSTextField
    }

    /// The card ID the current form was built for: together with the
    /// draft's presence it decides when the form is cleared (no draft) or
    /// rebuilt (a fresh open, every save) — T-014 review round 1
    /// MUST_FIX 3.
    private var formBuiltForCardID: UUID?

    // MARK: - Chrome

    private let titleLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Correct card")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The read-only source line under the title (plan §3: the source and
    /// the languages stay fixed).
    private let subtitleLabel: NSTextField = {
        let label = NSTextField(labelWithString: "")
        label.font = NSFont.systemFont(ofSize: 11)
        label.textColor = .secondaryLabelColor
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The validation report, the form, and the read-only conflict review
    /// scroll together: a full card with warnings and usage notes is taller
    /// than the editor window, and so is a long list of validation
    /// problems. The status area (the save error, the short validation
    /// summary, banners, the recovery control) lives *below* this viewport,
    /// next to the action buttons, so it stays visible without scrolling.
    /// Internal so the offscreen layout regression can assert the viewport
    /// keeps a usable height behind a long validation error list (T-014
    /// review round 2, nice-to-have) and that the last problem in the report
    /// can be scrolled into view (PR 23 review finding 2).
    let scrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    /// The scroll viewport's document: the validation report (when a save
    /// was rejected), then the editable form, then the read-only review of
    /// the current card.
    ///
    /// Flipped, exactly as `ResultCardView` is: as a scroll view's document
    /// an *unflipped* view opens at its bottom, so the viewport origin
    /// `(0, 0)` would be the end of the form rather than its top — which is
    /// where the source line and the validation report live, and where a
    /// writer whose save was rejected has to start.
    private let contentContainer: CardEditorDocumentView = {
        let view = CardEditorDocumentView()
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }()

    private let formStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    private let statusStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    private let loadingLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Loading the current card…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Internal so the offscreen regression tests can assert the save
    /// error stays bounded and visible (T-014 review round 2,
    /// nice-to-have).
    let errorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The short note by **Save** when a save is rejected: how many problems
    /// there are and where to read them. It is short *by construction*
    /// (`validationSummary`), so nothing the writer has to fix is hidden
    /// behind the status area's height cap — the full list is the scrollable
    /// report at the top of the form. Internal so the offscreen regression
    /// tests can assert it stays bounded (T-014 review round 2,
    /// nice-to-have; PR 23 review finding 2).
    let validationLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: 11)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Every validation problem in full, as the first thing in the
    /// *scrollable* form (PR 23 review finding 2).
    ///
    /// The status area is bounded by `maximumStatusMessageHeight`, which
    /// used to clip a long report out of existence: the problems below the
    /// cap were not merely scrolled away, they were unreachable, and they
    /// are the ones the writer has to fix. Splitting the report in two
    /// places the whole of it where the form already scrolls — one line per
    /// problem, reachable by scrolling — and leaves a short pointer by
    /// **Save**. Internal so the offscreen layout regression can read the
    /// lines and scroll the last one into view.
    let validationReportStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 2
        stack.isHidden = true
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    /// The height cap on the status area's wrapped message labels (T-014
    /// review round 2, nice-to-have). The status area sits between the
    /// form's scroll viewport and the action buttons; without a bound, a
    /// long validation error list would squeeze the viewport away and the
    /// form would stop scrolling. The cap keeps the form scrollable —
    /// messages longer than the cap are clipped, and the full text stays
    /// in the view model's state. The validation report is deliberately not
    /// one of them any more (PR 23 review finding 2): the summary beside
    /// **Save** is short by construction and the full report scrolls with
    /// the form, so the cap no longer hides a problem the writer has to fix.
    static let maximumStatusMessageHeight: CGFloat = 120

    /// The short line beside **Save** when a save is rejected: the count and
    /// where to read the whole list. Bounded by construction, whatever the
    /// number of problems, so the cap above cannot clip it.
    static func validationSummary(problemCount: Int) -> String {
        "The correction was not saved — \(problemCount) "
            + "\(problemCount == 1 ? "problem" : "problems"). "
            + "The full list is at the top of the form."
    }

    /// The explanation appended whenever a persisted comparison is on
    /// review and its list structure blocks the resubmission (T-014
    /// review round 1 MUST_FIX 4, extended to the `.invalid`/`.failed`
    /// phases by review round 2 MUST_FIX 2): the next PUT replaces the
    /// full content and the form cannot add, remove, or reorder entries,
    /// so the user needs to know why Save is disabled — and that the
    /// draft survives for manual recovery.
    static let structureMismatchNote =
        "The current card's entries differ in count from your draft's, "
        + "so Save is blocked until you close the editor and reopen the "
        + "card. Your draft stays visible for manual recovery."

    private let bannerLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemOrange
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    private let successLabel: NSTextField = {
        let label = NSTextField(labelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .medium)
        label.textColor = .systemGreen
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The explicit reload control (T-011 architect note): shown when a
    /// stale revision must be reloaded before the draft can be resubmitted.
    let reloadButton: NSButton = {
        let button = NSButton(title: "Reload current values", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The review of the latest persisted card, shown below the form
    /// whenever a comparison is on review — after a conflict, an explicit
    /// reload, *and* a failed resubmission (T-014 review round 2 MUST_FIX
    /// 2: the draft stays visible while the user reloads and reviews the
    /// current values). Internal so the offscreen regression tests can
    /// assert it stays visible after a failed retry.
    let reviewStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 2
        stack.isHidden = true
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    let saveButton: NSButton = {
        let button = NSButton(title: "Save", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.keyEquivalent = "\r"
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    let cancelButton: NSButton = {
        let button = NSButton(title: "Cancel", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.keyEquivalent = "\033"
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    private var contentWidth: NSLayoutConstraint!

    /// The status area's message height caps, installed in `init` and
    /// kept for the constraint activation list.
    private var heightCaps: [NSLayoutConstraint] = []

    // MARK: - Init

    init(viewModel: CardEditViewModel) {
        self.viewModel = viewModel
        super.init(frame: NSRect(x: 0, y: 0, width: 420, height: 560))
        translatesAutoresizingMaskIntoConstraints = false

        reloadButton.target = self
        reloadButton.action = #selector(reloadTapped)
        saveButton.target = self
        saveButton.action = #selector(saveTapped)
        cancelButton.target = self
        cancelButton.action = #selector(cancelTapped)

        addSubview(titleLabel)
        addSubview(subtitleLabel)
        addSubview(scrollView)
        scrollView.documentView = contentContainer
        // The validation report, the form, and the read-only review of the
        // current card scroll together: each is long. The *status* area
        // (loading, the save error, the short validation summary, conflict
        // banners, success, and the recovery control) lives *below* the
        // viewport, next to the action buttons, so a failure or a conflict
        // stays visible on a card long enough to scroll (T-014 review round
        // 1, nice-to-have).
        contentContainer.addSubview(validationReportStack)
        contentContainer.addSubview(formStack)
        contentContainer.addSubview(reviewStack)
        addSubview(statusStack)
        statusStack.addArrangedSubview(loadingLabel)
        statusStack.addArrangedSubview(errorLabel)
        statusStack.addArrangedSubview(validationLabel)
        statusStack.addArrangedSubview(bannerLabel)
        statusStack.addArrangedSubview(successLabel)
        statusStack.addArrangedSubview(reloadButton)
        addSubview(saveButton)
        addSubview(cancelButton)

        // The wrapped labels and the form wrap at the editor's content
        // width instead of inflating the window (the same pattern as the
        // lookup result surface).
        contentWidth = formStack.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        contentWidth.priority = .defaultHigh
        let subtitleWidth = subtitleLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        subtitleWidth.priority = .defaultHigh
        let errorWidth = errorLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        errorWidth.priority = .defaultHigh
        let validationWidth = validationLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        validationWidth.priority = .defaultHigh
        let bannerWidth = bannerLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        bannerWidth.priority = .defaultHigh
        let reviewWidth = reviewStack.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        reviewWidth.priority = .defaultHigh

        // Bound the status area's wrapped message labels (T-014 review
        // round 2, nice-to-have): a long validation error list or save
        // error must not squeeze the form's scroll viewport away. The
        // labels' vertical compression resistance is demoted below the
        // cap's priority so the cap always wins, and the clipped text
        // stays complete in the view model's state.
        for capped in [errorLabel, validationLabel] {
            capped.setContentCompressionResistancePriority(.defaultLow,
                                                           for: .vertical)
            let heightCap = capped.heightAnchor.constraint(
                lessThanOrEqualToConstant: Self.maximumStatusMessageHeight
            )
            heightCap.priority = .defaultHigh
            heightCaps.append(heightCap)
        }

        NSLayoutConstraint.activate([
            titleLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            titleLabel.topAnchor.constraint(equalTo: topAnchor, constant: 14),

            subtitleLabel.leadingAnchor.constraint(equalTo: titleLabel.leadingAnchor),
            subtitleLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: trailingAnchor, constant: -16
            ),
            subtitleLabel.topAnchor.constraint(equalTo: titleLabel.bottomAnchor, constant: 2),
            subtitleWidth,

            scrollView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            scrollView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            scrollView.topAnchor.constraint(equalTo: subtitleLabel.bottomAnchor, constant: 8),
            // The viewport stops at the status area: the save errors,
            // conflict banners, and the recovery control sit between the
            // viewport and the action buttons, outside the scroll, so
            // they stay visible on a long card.
            scrollView.bottomAnchor.constraint(equalTo: statusStack.topAnchor, constant: -8),

            // The validation report is the first thing in the scrolled
            // document (PR 23 review finding 2). Cleared, it holds no
            // arranged subviews and so no height, and the form starts at the
            // viewport's origin as it did before.
            validationReportStack.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
            validationReportStack.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
            validationReportStack.topAnchor.constraint(equalTo: contentContainer.topAnchor),

            formStack.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
            formStack.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
            formStack.topAnchor.constraint(equalTo: validationReportStack.bottomAnchor, constant: 10),
            contentWidth,

            // The read-only review of the current card scrolls with the
            // form (it is long by nature) and closes the document's
            // height chain.
            reviewStack.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
            reviewStack.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
            reviewStack.topAnchor.constraint(equalTo: formStack.bottomAnchor, constant: 10),
            reviewStack.bottomAnchor.constraint(equalTo: contentContainer.bottomAnchor),

            // The status area is pinned to the panel's margins and
            // closes the height chain above the action buttons.
            statusStack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            statusStack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            statusStack.bottomAnchor.constraint(equalTo: cancelButton.topAnchor, constant: -12),

            saveButton.trailingAnchor.constraint(equalTo: cancelButton.leadingAnchor, constant: -8),
            saveButton.centerYAnchor.constraint(equalTo: cancelButton.centerYAnchor),
            cancelButton.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            cancelButton.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -14),
        ] + heightCaps)

        viewModel.onStateChange = { [weak self] state in
            MainActor.assumeIsolated {
                self?.render(state)
            }
        }
        render(viewModel.state)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Escape

    /// Escape inside the editor cancels it (the panel's own Escape monitor
    /// is scoped to the panel window, so the sheet needs its own path).
    override func cancelOperation(_ sender: Any?) {
        cancelTapped()
    }

    // MARK: - Actions

    @objc private func saveTapped() {
        guard viewModel.canSubmit else { return }
        // Resign the focused field first so the save is not interrupted by
        // the field editor closing mid-render.
        window?.makeFirstResponder(nil)
        viewModel.save(draft: collectDraft())
    }

    @objc private func cancelTapped() {
        // Dismissal is blocked while a PUT is in flight (T-014 review
        // round 1 MUST_FIX 2): the request can commit after Cancel, so
        // the user must not believe they rejected a save that is already
        // on its way to the backend. The fields and the close button are
        // disabled/blocked on the same condition.
        guard viewModel.state.phase != .saving else { return }
        viewModel.cancel()
        onCancel?()
    }

    @objc private func reloadTapped() {
        // A failed *initial* fetch retries through the open path (T-014
        // review round 1 MUST_FIX 3): `retryOpen` re-runs the fetch that
        // populates the draft, so the success lands in `.editing` with
        // the requested card's content. The reload path is for a draft
        // that already exists.
        if viewModel.state.phase == .loadingFailed {
            viewModel.retryOpen()
        } else {
            viewModel.reloadCurrent()
        }
    }

    // MARK: - Rendering

    private func render(_ state: CardEditState) {
        // The form mirrors the draft (T-014 review round 1 MUST_FIX 3):
        // - any state without a draft — a fresh open's loading phase and
        //   a failed initial fetch included — clears the form, so the
        //   reused editor never shows the previous card's fields;
        // - `.editing` and `.saved` rebuild it from the draft, so the
        //   opened card and the saved revision appear;
        // - every other phase keeps the form untouched: the unsaved input
        //   stays visible and editable (T-014 acceptance).
        if let draft = state.draft {
            if state.phase == .editing || state.phase == .saved
                || formBuiltForCardID != state.cardID {
                buildForm(from: draft, cardID: state.cardID)
            }
        } else {
            clearForm()
        }

        // A PUT in flight owns the form (T-014 review round 1 MUST_FIX
        // 2): typing during a save would be silently lost when the
        // success rebuilds the form from the saved content, so the
        // editable fields, the dismissal controls, and the reload control
        // are all disabled until the request commits or fails.
        let isSaving = state.phase == .saving
        setFormFieldsEnabled(!isSaving)

        let isLoading = state.phase == .loading && state.draft == nil
        loadingLabel.isHidden = !isLoading
        subtitleLabel.stringValue = state.draft.map {
            "\($0.source.phrase) (\($0.source.language)) — source and languages read-only"
        } ?? ""

        // Failure and validation surfaces. When a persisted comparison is
        // on review and its list structure genuinely mismatches the draft
        // (T-014 review round 2 MUST_FIX 2: the guard stays active in
        // `.invalid` and `.failed` too), the user needs to know why Save
        // is disabled. The condition is `structureMatchesPersisted`, not
        // `!canSubmit` (T-014 review round 3 MUST_FIX 2): `canSubmit` is
        // also false for phases like `.reloadFailed` whose counts *match*
        // — and the mismatch note tells the user to close the editor and
        // abandon the draft, which would be wrong advice there.
        let structureBlocked = state.persistedForReview != nil
            && state.draft != nil
            && !viewModel.structureMatchesPersisted
        let showsError: Bool
        switch state.phase {
        case .failed, .loadingFailed, .reloadFailed:
            showsError = true
            errorLabel.stringValue = state.failure?.message ?? ""
            if structureBlocked {
                errorLabel.stringValue += "\n\n" + Self.structureMismatchNote
            }
        default:
            showsError = false
        }
        errorLabel.isHidden = !showsError

        // A rejected save: a short pointer beside **Save**, and every
        // problem in full at the top of the scrolled document, where each
        // line is reachable (PR 23 review finding 2 — the status area's
        // height cap used to clip the problems below it out of reach).
        let showsValidation = state.phase == .invalid && !state.validationErrors.isEmpty
        validationLabel.isHidden = !showsValidation
        validationReportStack.isHidden = !showsValidation
        if showsValidation {
            validationLabel.stringValue =
                Self.validationSummary(problemCount: state.validationErrors.count)
            buildValidationReport(state.validationErrors,
                                  structureNote: structureBlocked
                                      ? Self.structureMismatchNote
                                      : nil)
            // Bring the report into view. The viewport keeps its offset
            // across renders, so a save rejected while the writer had
            // scrolled down the form would otherwise leave the whole report
            // above the visible area — reachable, but not shown. The
            // document is flipped, so its origin *is* its top.
            scrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))
        } else {
            clearValidationReport()
        }

        // Conflict / reload banners and the review of the current card.
        let showsBanner: Bool
        switch state.phase {
        case .conflict:
            showsBanner = true
            bannerLabel.stringValue = state.persistedForReview == nil
                ? "The card changed since it opened, and the current "
                    + "values could not be re-read. Your draft is kept — "
                    + "reload the current values to review them, then "
                    + "save to resubmit."
                : "The card changed since it opened (now at revision "
                    + "\(state.persistedForReview?.revision ?? state.submitRevision ?? 0)). "
                    + "Your draft is kept — review the current values "
                    + "below, then save to resubmit against them."
        case .reloaded:
            showsBanner = true
            bannerLabel.stringValue =
                "Reloaded the current card (revision "
                + "\(state.submitRevision ?? 0)). Your draft is kept — "
                + "review it below, then save to resubmit."
        default:
            showsBanner = false
        }
        // A structure change blocks resubmission (T-014 review round 1
        // MUST_FIX 4): the next PUT replaces the full content and the
        // form cannot add, remove, or reorder entries, so the user needs
        // to know why Save is disabled — and that the draft survives for
        // manual recovery. Keyed on the actual mismatch, not `!canSubmit`
        // (T-014 review round 3 MUST_FIX 2), for the same reason as the
        // error surfaces above.
        if showsBanner, state.persistedForReview != nil,
           !viewModel.structureMatchesPersisted {
            bannerLabel.stringValue += " " + Self.structureMismatchNote
        }
        bannerLabel.isHidden = !showsBanner

        successLabel.isHidden = state.phase != .saved
        if state.phase == .saved, let saved = state.saved {
            successLabel.stringValue = "Saved — revision \(saved.card.revision)."
        }

        // The persisted comparison stays visible whenever it exists
        // (T-014 review round 2 MUST_FIX 2): a conflict resubmission that
        // fails validation (`.invalid`) or loses connectivity (`.failed`)
        // keeps the re-read card in `persistedForReview`, and hiding the
        // review there lost the very values the user is resubmitting
        // against.
        let showsReview = state.persistedForReview != nil
        reviewStack.isHidden = !showsReview
        if showsReview, let current = state.persistedForReview {
            buildReview(of: current)
        } else {
            clearReview()
        }

        // The recovery control is offered when a failed *initial* fetch
        // retries through the open path (T-014 review round 1 MUST_FIX
        // 3) or when a stale revision blocked submission and an explicit
        // reload — or a retry of a failed reload — is the only way
        // forward.
        let needsRecoveryAction: Bool
        switch state.phase {
        case .loadingFailed, .reloadFailed:
            needsRecoveryAction = true
        case .conflict where state.persistedForReview == nil:
            needsRecoveryAction = true
        default:
            needsRecoveryAction = false
        }
        reloadButton.isHidden = !needsRecoveryAction
        reloadButton.title = state.phase == .loadingFailed
            ? "Try again"
            : "Reload current values"
        reloadButton.isEnabled = state.cardID != nil
            && state.phase != .loading && state.phase != .saving

        saveButton.isEnabled = viewModel.canSubmit
        saveButton.title = state.phase == .saving ? "Saving…" : "Save"
        cancelButton.title = state.phase == .saved ? "Done" : "Cancel"
        // Dismissal is blocked while a PUT is in flight (MUST_FIX 2);
        // the window close button is blocked on the same condition by
        // `RootView.dismissCardEditor`.
        cancelButton.isEnabled = !isSaving

        if state.phase == .saved, let saved = state.saved {
            onSaved?(saved)
        }
    }

    // MARK: - Form building

    /// Empty the form and forget every field reference. Used on a fresh
    /// open (including a reopen of the same card after a cancel) and on
    /// any state without a draft — a failed initial fetch included — so
    /// the reused editor never shows the previous card's fields
    /// (T-014 review round 1 MUST_FIX 3).
    private func clearForm() {
        formBuiltForCardID = nil
        for subview in formStack.arrangedSubviews {
            formStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
        targetGroups = []
        usageNoteFields = []
        formSource = nil
        sourceLabel = nil
        meaningField = nil
        originStatusPopup = nil
        originNoteField = nil
    }

    /// Enable or disable every editable field. A PUT in flight owns the
    /// form (T-014 review round 1 MUST_FIX 2): edits typed during a save
    /// would be silently lost when the success rebuilds the form from the
    /// saved content.
    private func setFormFieldsEnabled(_ enabled: Bool) {
        meaningField?.isEnabled = enabled
        originNoteField?.isEnabled = enabled
        originStatusPopup?.isEnabled = enabled
        for group in targetGroups {
            for fields in group.variantFields {
                fields.phrase.isEnabled = enabled
                fields.register.isEnabled = enabled
                fields.closenessNote.isEnabled = enabled
                fields.example.isEnabled = enabled
            }
            for fields in group.warningFields {
                fields.phrase.isEnabled = enabled
                fields.note.isEnabled = enabled
            }
        }
        for field in usageNoteFields {
            field.isEnabled = enabled
        }
    }

    /// Rebuild the editable form from `content`. The source line and the
    /// target languages are displayed read-only; every existing variant,
    /// warning, and usage note gets its fields (no entries are added,
    /// removed, or reordered — deferred).
    private func buildForm(from content: CardContent, cardID: UUID?) {
        clearForm()
        formBuiltForCardID = cardID
        formSource = content.source

        attach(sectionLabel("Source (read-only)"))
        let source = editableDisplayLabel(
            "\(content.source.phrase)  (\(content.source.language))")
        sourceLabel = source
        attach(source)

        attach(sectionLabel("Meaning"))
        let meaning = editableNoteField(content.meaning)
        meaningField = meaning
        attach(meaning)

        for target in content.targets {
            let heading = target.language == "de" ? "German" : "English"
            attach(sectionLabel("\(heading) (read-only language)"))
            var group = TargetGroup(language: target.language,
                                    variantFields: [],
                                    warningFields: [])
            for (index, variant) in target.variants.enumerated() {
                attach(label("Variant \(index + 1)",
                             font: NSFont.systemFont(ofSize: 11, weight: .semibold),
                             color: .secondaryLabelColor))
                let fields = VariantFields(
                    phrase: editableSingleLineField(variant.phrase),
                    register: editableSingleLineField(variant.register),
                    closenessNote: editableNoteField(variant.closenessNote),
                    example: editableNoteField(variant.example)
                )
                attach(labeledRow("Phrase", fields.phrase))
                attach(labeledRow("Register", fields.register))
                attach(labeledRow("Closeness note", fields.closenessNote))
                attach(labeledRow("Example", fields.example))
                group.variantFields.append(fields)
            }
            for (index, warning) in target.warnings.enumerated() {
                attach(label("Warning \(index + 1)",
                             font: NSFont.systemFont(ofSize: 11, weight: .semibold),
                             color: .secondaryLabelColor))
                let fields = WarningFields(
                    phrase: editableSingleLineField(warning.phrase),
                    note: editableNoteField(warning.note)
                )
                attach(labeledRow("Phrase", fields.phrase))
                attach(labeledRow("Note", fields.note))
                group.warningFields.append(fields)
            }
            targetGroups.append(group)
        }

        attach(sectionLabel("Usage notes (read-only count)"))
        if content.usageNotes.isEmpty {
            attach(label("None.",
                         font: NSFont.systemFont(ofSize: 11),
                         color: .secondaryLabelColor))
        }
        for (index, note) in content.usageNotes.enumerated() {
            let field = editableNoteField(note)
            usageNoteFields.append(field)
            attach(labeledRow("Note \(index + 1)", field))
        }

        attach(sectionLabel("Origin"))
        let popup = NSPopUpButton(frame: .zero, pullsDown: false)
        popup.addItems(withTitles: ["Imagery", "Unknown"])
        popup.selectItem(
            withTitle: content.origin.status == "imagery" ? "Imagery" : "Unknown")
        popup.translatesAutoresizingMaskIntoConstraints = false
        originStatusPopup = popup
        attach(labeledRow("Status", popup))
        let originNote = editableNoteField(content.origin.note)
        originNoteField = originNote
        attach(labeledRow("Note", originNote))
    }

    /// Collect the current field values into the complete `CardContent`
    /// for the PUT: the source and the target languages/structure travel
    /// verbatim from the built form.
    private func collectDraft() -> CardContent {
        var targets: [CardTarget] = []
        for group in targetGroups {
            var variants: [CardVariant] = []
            for fields in group.variantFields {
                variants.append(CardVariant(
                    phrase: fields.phrase.stringValue,
                    register: fields.register.stringValue,
                    closenessNote: fields.closenessNote.stringValue,
                    example: fields.example.stringValue
                ))
            }
            var warnings: [CardWarning] = []
            for fields in group.warningFields {
                warnings.append(CardWarning(
                    phrase: fields.phrase.stringValue,
                    note: fields.note.stringValue
                ))
            }
            targets.append(CardTarget(language: group.language,
                                      variants: variants,
                                      warnings: warnings))
        }
        let originStatus = originStatusPopup?.selectedItem?.title == "Imagery"
            ? "imagery"
            : "unknown"
        return CardContent(
            // The source is read-only: it travels verbatim from the form.
            source: formSource ?? CardSource(phrase: "", language: "ru"),
            meaning: meaningField?.stringValue ?? "",
            targets: targets,
            usageNotes: usageNoteFields.map(\.stringValue),
            origin: CardOrigin(status: originStatus,
                               note: originNoteField?.stringValue ?? "")
        )
    }

    // MARK: - Validation report building

    /// Rebuild the full validation report at the top of the scrolled form:
    /// one line per problem, plus the entry-count explanation when a
    /// persisted comparison blocks the resubmission (T-014 review round 2
    /// MUST_FIX 2, which put that note in the same capped label the report
    /// lived in — it moves here with the rest of the text).
    private func buildValidationReport(_ errors: [String], structureNote: String?) {
        clearValidationReport()
        validationReportStack.addArrangedSubview(label(
            "Fix these before saving (\(errors.count)):",
            font: NSFont.systemFont(ofSize: 11, weight: .bold),
            color: .systemRed))
        for problem in errors {
            validationReportStack.addArrangedSubview(label(
                "• \(problem)",
                font: NSFont.systemFont(ofSize: 11),
                color: .systemRed))
        }
        if let structureNote {
            validationReportStack.addArrangedSubview(label(
                structureNote,
                font: NSFont.systemFont(ofSize: 11, weight: .medium),
                color: .systemOrange))
        }
        // Wrap the lines at the form's width instead of letting their
        // single-line intrinsic widths widen the document (the same
        // treatment the read-only review gets).
        for view in validationReportStack.arrangedSubviews {
            view.widthAnchor.constraint(
                lessThanOrEqualTo: validationReportStack.widthAnchor
            ).isActive = true
        }
    }

    private func clearValidationReport() {
        for subview in validationReportStack.arrangedSubviews {
            validationReportStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
    }

    // MARK: - Review building

    /// The review of the latest persisted card, shown below the form
    /// after a conflict or an explicit reload (T-014 acceptance: the
    /// draft stays visible while the user reloads and reviews the current
    /// values).
    ///
    /// Every value the next PUT can overwrite is shown (T-014 review
    /// round 1 MUST_FIX 4): the meaning; each variant's phrase, register,
    /// closeness note, and example; each warning's phrase and note; the
    /// usage notes; and the origin status and note. The PUT replaces the
    /// *full* content, so reviewing only the meaning and the ranked
    /// phrases hid the fields it silently overwrote.
    private func buildReview(of card: CardEnvelope) {
        clearReview()
        func add(_ text: String, bold: Bool = false) {
            reviewStack.addArrangedSubview(label(
                text,
                font: NSFont.systemFont(ofSize: 11, weight: bold ? .bold : .regular),
                color: bold ? .secondaryLabelColor : .labelColor))
        }
        add("Current saved values (revision \(card.revision)) — read-only",
            bold: true)
        add("Meaning: \(card.content.meaning)")
        for target in card.content.targets {
            let heading = target.language == "de" ? "German" : "English"
            add("\(heading) — read-only", bold: true)
            for (index, variant) in target.variants.enumerated() {
                add("\(index + 1). \(variant.phrase) — \(variant.register)")
                add("   Closeness note: \(variant.closenessNote)")
                add("   Example: \(variant.example)")
            }
            for warning in target.warnings {
                add("⚠︎ \(warning.phrase): \(warning.note)")
            }
        }
        for note in card.content.usageNotes {
            add("Usage note: • \(note)")
        }
        add("Origin (\(card.content.origin.status)): "
            + "\(card.content.origin.note)")
        for view in reviewStack.arrangedSubviews {
            view.widthAnchor.constraint(
                lessThanOrEqualTo: reviewStack.widthAnchor
            ).isActive = true
        }
    }

    private func clearReview() {
        for subview in reviewStack.arrangedSubviews {
            reviewStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
    }

    // MARK: - Field builders

    /// A single-line editable field (phrase, register): wrapped so a long
    /// value stays inside the panel width.
    private func editableSingleLineField(_ text: String) -> NSTextField {
        let field = NSTextField(string: text)
        field.isEditable = true
        field.isSelectable = true
        field.lineBreakMode = .byTruncatingTail
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }

    /// A multi-line editable note field (meaning, closeness note, example,
    /// usage note, warning note, origin note).
    private func editableNoteField(_ text: String) -> NSTextField {
        let field = NSTextField(wrappingLabelWithString: text)
        field.isEditable = true
        field.isSelectable = true
        field.isBordered = true
        field.drawsBackground = true
        field.bezelStyle = .squareBezel
        field.maximumNumberOfLines = 0
        field.lineBreakMode = .byWordWrapping
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }

    /// A read-only display of the immutable source (styled like a disabled
    /// field so it reads as fixed).
    private func editableDisplayLabel(_ text: String) -> NSTextField {
        let field = NSTextField(labelWithString: text)
        field.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        field.maximumNumberOfLines = 0
        field.lineBreakMode = .byWordWrapping
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }

    /// One labeled editable row: the caption above the field, both bounded
    /// by the form width.
    private func labeledRow(_ caption: String, _ field: NSView) -> NSView {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 2
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.addArrangedSubview(label(caption,
                                       font: NSFont.systemFont(ofSize: 10),
                                       color: .secondaryLabelColor))
        stack.addArrangedSubview(field)
        field.widthAnchor.constraint(
            lessThanOrEqualTo: stack.widthAnchor
        ).isActive = true
        return stack
    }

    private func sectionLabel(_ text: String) -> NSTextField {
        return label(text,
                     font: NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold),
                     color: .labelColor)
    }

    private func label(_ text: String, font: NSFont, color: NSColor) -> NSTextField {
        let field = NSTextField(wrappingLabelWithString: text)
        field.font = font
        field.textColor = color
        field.isSelectable = false
        field.maximumNumberOfLines = 0
        field.lineBreakMode = .byWordWrapping
        field.translatesAutoresizingMaskIntoConstraints = false
        field.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return field
    }

    private func attach(_ view: NSView) {
        formStack.addArrangedSubview(view)
        view.widthAnchor.constraint(
            lessThanOrEqualTo: formStack.widthAnchor
        ).isActive = true
    }
}

/// The card editor's scrolled document: flipped, the way `ResultCardView`
/// is, so the viewport origin `(0, 0)` is the *top* of the content.
///
/// The validation report is the first thing in that document, and Auto
/// Layout places it from its anchors either way — the flip is what makes
/// `contentView.scroll(to: .zero)` mean "back to the report" rather than
/// "the bottom of the review", the same distinction that made an unflipped
/// result surface open below its own meaning (T-013 review round 2).
@MainActor
private final class CardEditorDocumentView: NSView {
    override var isFlipped: Bool { true }
}
