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
    private var meaningField: NSTextField?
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

    /// The card ID the current form was built for, and the phase of the
    /// last render: together they decide when the form must be rebuilt
    /// (a fresh open — including a reopen of the same card after a cancel
    /// — and every save).
    private var formBuiltForCardID: UUID?
    private var lastRenderedPhase: CardEditPhase?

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

    /// The form and the status area scroll together: a full card with
    /// warnings and usage notes is taller than the editor window.
    private let scrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    private let contentContainer: NSView = {
        let view = NSView()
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

    private let errorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    private let validationLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: 11)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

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

    /// The review of the latest persisted card, shown below the form after
    /// a conflict or an explicit reload (T-014 acceptance: the draft stays
    /// visible while the user reloads and reviews the current values).
    private let reviewStack: NSStackView = {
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
        contentContainer.addSubview(formStack)
        contentContainer.addSubview(statusStack)
        statusStack.addArrangedSubview(loadingLabel)
        statusStack.addArrangedSubview(errorLabel)
        statusStack.addArrangedSubview(validationLabel)
        statusStack.addArrangedSubview(bannerLabel)
        statusStack.addArrangedSubview(successLabel)
        statusStack.addArrangedSubview(reloadButton)
        statusStack.addArrangedSubview(reviewStack)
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
            scrollView.bottomAnchor.constraint(equalTo: cancelButton.topAnchor, constant: -12),

            formStack.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
            formStack.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
            formStack.topAnchor.constraint(equalTo: contentContainer.topAnchor),
            contentWidth,

            statusStack.leadingAnchor.constraint(equalTo: contentContainer.leadingAnchor),
            statusStack.trailingAnchor.constraint(equalTo: contentContainer.trailingAnchor),
            statusStack.topAnchor.constraint(equalTo: formStack.bottomAnchor, constant: 10),
            statusStack.bottomAnchor.constraint(equalTo: contentContainer.bottomAnchor),

            saveButton.trailingAnchor.constraint(equalTo: cancelButton.leadingAnchor, constant: -8),
            saveButton.centerYAnchor.constraint(equalTo: cancelButton.centerYAnchor),
            cancelButton.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            cancelButton.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -14),
        ])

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
        viewModel.cancel()
        onCancel?()
    }

    @objc private func reloadTapped() {
        viewModel.reloadCurrent()
    }

    // MARK: - Rendering

    private func render(_ state: CardEditState) {
        let previousPhase = lastRenderedPhase
        lastRenderedPhase = state.phase

        // Rebuild the form on a fresh open (including a reopen of the same
        // card after a cancel) and after every save, so the current view
        // shows the saved text at the new revision. Every other phase
        // keeps the form untouched: the unsaved input stays visible and
        // editable (T-014 acceptance).
        let freshOpen = state.phase == .editing
            && (formBuiltForCardID != state.cardID
                || previousPhase == .idle
                || previousPhase == .loading
                || previousPhase == .loadingFailed)
        if state.phase == .saved || freshOpen, let draft = state.draft {
            buildForm(from: draft, cardID: state.cardID)
        }

        let isLoading = state.phase == .loading && state.draft == nil
        loadingLabel.isHidden = !isLoading
        subtitleLabel.stringValue = state.draft.map {
            "\($0.source.phrase) (\($0.source.language)) — source and languages read-only"
        } ?? ""

        // Failure and validation surfaces.
        let showsError: Bool
        switch state.phase {
        case .failed, .loadingFailed, .reloadFailed:
            showsError = true
            errorLabel.stringValue = state.failure?.message ?? ""
        default:
            showsError = false
        }
        errorLabel.isHidden = !showsError

        let showsValidation = state.phase == .invalid && !state.validationErrors.isEmpty
        validationLabel.isHidden = !showsValidation
        if showsValidation {
            validationLabel.stringValue =
                "The correction was not saved:\n• "
                + state.validationErrors.joined(separator: "\n• ")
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
        bannerLabel.isHidden = !showsBanner

        successLabel.isHidden = state.phase != .saved
        if state.phase == .saved, let saved = state.saved {
            successLabel.stringValue = "Saved — revision \(saved.card.revision)."
        }

        let showsReview = state.persistedForReview != nil
            && (state.phase == .conflict || state.phase == .reloaded)
        reviewStack.isHidden = !showsReview
        if showsReview, let current = state.persistedForReview {
            buildReview(of: current)
        } else {
            clearReview()
        }

        // The explicit reload is the only way forward when a stale
        // revision blocked submission or the reload itself failed.
        let needsExplicitReload: Bool
        switch state.phase {
        case .conflict where state.persistedForReview == nil,
             .reloadFailed, .loadingFailed:
            needsExplicitReload = true
        default:
            needsExplicitReload = false
        }
        reloadButton.isHidden = !needsExplicitReload
        reloadButton.isEnabled = state.phase != .loading

        saveButton.isEnabled = viewModel.canSubmit
        saveButton.title = state.phase == .saving ? "Saving…" : "Save"
        cancelButton.title = state.phase == .saved ? "Done" : "Cancel"

        if state.phase == .saved, let saved = state.saved {
            onSaved?(saved)
        }
    }

    // MARK: - Form building

    /// Rebuild the editable form from `content`. The source line and the
    /// target languages are displayed read-only; every existing variant,
    /// warning, and usage note gets its fields (no entries are added,
    /// removed, or reordered — deferred).
    private func buildForm(from content: CardContent, cardID: UUID?) {
        formBuiltForCardID = cardID
        for subview in formStack.arrangedSubviews {
            formStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
        targetGroups = []
        usageNoteFields = []
        formSource = content.source
        sourceLabel = nil
        meaningField = nil
        originStatusPopup = nil
        originNoteField = nil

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

    // MARK: - Review building

    private func buildReview(of card: CardEnvelope) {
        clearReview()
        reviewStack.addArrangedSubview(label(
            "Current saved values (revision \(card.revision)) — read-only",
            font: NSFont.systemFont(ofSize: 11, weight: .bold),
            color: .secondaryLabelColor))
        reviewStack.addArrangedSubview(label(
            "Meaning: \(card.content.meaning)",
            font: NSFont.systemFont(ofSize: 11),
            color: .labelColor))
        for target in card.content.targets {
            let heading = target.language == "de" ? "German" : "English"
            for (index, variant) in target.variants.enumerated() {
                reviewStack.addArrangedSubview(label(
                    "\(heading) \(index + 1): \(variant.phrase) — \(variant.register)",
                    font: NSFont.systemFont(ofSize: 11),
                    color: .labelColor))
            }
        }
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
