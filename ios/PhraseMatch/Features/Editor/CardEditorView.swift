import SwiftUI
import PhraseMatchCore

/// The iPhone card-correction form (GH-122): the view half of the editor the
/// `CardEditorCoordinator` drives. It owns no operations — open, retry, save,
/// reload and retire all forward to the coordinator, which owns the shared
/// correction state machine — and renders one of the editor's states from
/// `coordinator.state`:
///
/// - **Loading** while the initial open is in flight;
/// - **Retry-open** when that open failed: the failure's own message and the
///   one control that re-runs the open (`coordinator.retryOpen()`), never a
///   reload, because a failed open has no draft to retain;
/// - **Editable** whenever a draft exists: every approved field of both target
///   sections bound to `coordinator.draft`, the source and the entry structure
///   fixed, plus the coordinator's own Save and Reload gates.
///
/// Both target sections are always shown — the display preference filters
/// *reading* screens, never the correction form, whose PUT replaces the full
/// content — and the form edits text within a fixed structure: entries are
/// never added, removed, or reordered (out of scope), so the arrays' order and
/// count stay exactly as the opened card had them.
///
/// A conflict or an explicit reload puts the persisted card on review, and
/// `ConflictReviewView` renders it beside the retained draft; the Save and
/// Reload controls stay the coordinator's. Closing a *dirty* editor — any edit
/// the saved content has not absorbed — requires an explicit discard decision:
/// an alert offers Keep editing or Discard, and the sheet's own swipe dismissal
/// is disabled while the draft is dirty, so no path leaves without one. No
/// dismissal path — the close button included — is offered while a save is in
/// flight: the PUT may already have committed, and cancelling it would drop
/// the snapshot upsert and the `onSaved` delivery.
struct CardEditorView: View {
    let coordinator: CardEditorCoordinator

    /// Called when the editor closes: after a clean close, or after the
    /// writer explicitly discards a dirty draft. The caller owns retiring the
    /// coordinator and dismissing the presentation.
    let onClose: () -> Void

    init(coordinator: CardEditorCoordinator, onClose: @escaping () -> Void) {
        self.coordinator = coordinator
        self.onClose = onClose
    }

    // MARK: - Dismissal state

    /// The content the draft is compared against for dirtiness: what the last
    /// successful open or save put on screen. Nil until the first such state
    /// is observed, and cleared when the editor goes idle.
    @State private var pristine: CardContent?

    /// The card the pristine content belongs to, so a reopen of another card
    /// re-records instead of comparing against the previous card's content.
    @State private var pristineCardID: UUID?

    /// Whether the discard alert is up.
    @State private var confirmingDiscard = false

    // MARK: - Body

    var body: some View {
        VStack(spacing: 0) {
            header
            Divider()
            content
            if coordinator.draft != nil {
                Divider()
                footer
            }
        }
        // A dirty draft cannot be swiped away: leaving requires the explicit
        // discard decision the close button asks for (AC4). A save in flight
        // cannot be interrupted either: the PUT may already have committed on
        // the backend, and cancelling now would drop the snapshot upsert and
        // the onSaved delivery while the writer believes the correction was
        // rejected. Dismissal is blocked until the save succeeds or fails —
        // the same guard the Mac editor's dismissal carries.
        .interactiveDismissDisabled(isDirty || coordinator.state.phase == .saving)
        .onAppear(perform: recordPristine)
        .onChange(of: coordinator.state.phase) { _, _ in recordPristine() }
        .alert(LocalizedStringResource("editor.discard.title").resolved,
               isPresented: $confirmingDiscard) {
            // The alert's buttons carry the same in-label 44 pt hit floor as
            // every other control (GH-72, AC4).
            Button(role: .cancel, action: {}) {
                Text(LocalizedStringResource("editor.discard.keep").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            Button(role: .destructive, action: { onClose() }) {
                Text(LocalizedStringResource("editor.discard.confirm").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
        } message: {
            Text(LocalizedStringResource("editor.discard.message").resolved)
        }
    }

    // MARK: - The chrome

    /// The title row: what this screen is, and the one control that leaves it.
    /// The close button is the only dismissal a dirty editor has — the alert
    /// is its explicit discard decision.
    private var header: some View {
        HStack {
            Text(LocalizedStringResource("editor.title").resolved)
                .font(.headline)
            Spacer()
            // Disabled while a save is in flight: the close button — like
            // every other dismissal path — must not offer a discard decision
            // for a PUT that may still commit, whose upsert and onSaved a
            // cancellation would then drop.
            // The hit area is the frame *inside* the label (GH-72, AC4):
            // SwiftUI hit-tests a button's label, so a frame outside the
            // Button would leave the extra space untappable.
            Button(action: requestClose) {
                Text(coordinator.state.phase == .saved
                     ? LocalizedStringResource("common.done").resolved
                     : LocalizedStringResource("common.close").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .disabled(coordinator.state.phase == .saving)
            .accessibilityIdentifier("editor.close")
        }
        .padding()
    }

    /// The editor's state switch: the editable form whenever a draft exists,
    /// the failed open's retry control when it did not load, and the loading
    /// state in between.
    @ViewBuilder
    private var content: some View {
        if coordinator.draft != nil {
            form
        } else {
            switch coordinator.state.phase {
            case .loadingFailed:
                openFailure
            default:
                loading
            }
        }
    }

    // MARK: - Loading and retry-open

    private var loading: some View {
        VStack(spacing: 8) {
            // The visible text beside the indicator carries the wording
            // (GH-72), so the spinner itself is hidden from VoiceOver:
            // naming it the same string would announce it twice.
            ProgressView()
                .accessibilityHidden(true)
            Text(LocalizedStringResource("editor.loading").resolved)
                .font(.callout)
                .foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("editor.loading")
    }

    /// A failed initial open: the failure's own message and the one control
    /// that re-runs the open. The reload path is deliberately not offered —
    /// a failed open has no draft to retain and nothing to review.
    private var openFailure: some View {
        VStack(spacing: 12) {
            Text(coordinator.state.failure.map { LocalizedFailure.message(for: $0).resolved }
                    ?? LocalizedStringResource("editor.openFailure.generic").resolved)
                .font(.callout)
                .foregroundStyle(.red)
                .multilineTextAlignment(.center)
                .accessibilityIdentifier("editor.openFailure")
            // The hit area is the frame *inside* the label (GH-72, AC4):
            // SwiftUI hit-tests a button's label, so a frame outside the
            // Button would leave the extra space untappable.
            Button {
                coordinator.retryOpen()
            } label: {
                Text(LocalizedStringResource("common.retry").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .accessibilityIdentifier("editor.retryOpen")
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    // MARK: - The editable form

    /// The form itself: one scrollable column, every approved field bound to
    /// the coordinator's draft, and the coordinator's own status surfaces —
    /// the validation report, the save failure, the conflict banner and the
    /// conflict comparison — interleaved where the writer reads them.
    private var form: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                statusSurfaces
                sourceSection
                meaningSection
                targetSections
                usageNotesSection
                originSection
            }
            .padding()
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // A PUT in flight owns the form: typing during a save would be lost
        // when the success re-seeds the draft from the saved content.
        .disabled(coordinator.state.phase == .saving)
    }

    /// The coordinator's verdicts rendered as text: the rejected save's
    /// problems, the failed save's or reload's message, the conflict and
    /// reload banners, the saved confirmation, and the conflict comparison
    /// with its structure verdict.
    @ViewBuilder
    private var statusSurfaces: some View {
        let state = coordinator.state

        if case .invalid = state.phase, !state.validationErrors.isEmpty {
            VStack(alignment: .leading, spacing: 4) {
                Text(LocalizedStringResource(
                    "editor.validation.count \(state.validationErrors.count)").resolved)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.red)
                ForEach(Array(state.validationErrors.enumerated()), id: \.offset) { _, problem in
                    // Each problem is one of the local validator's finite
                    // templates (GH-71): the adapter maps it to its localized
                    // equivalent, and anything it does not know — a backend
                    // envelope's prose — lands on the generic localized
                    // fallback. Backend text is never parsed for behaviour.
                    Text("• \(CardContentValidator.validationMessage(for: problem).resolved)")
                        .font(.caption)
                        .foregroundStyle(.red)
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("editor.validation")
        }

        if state.phase == .failed || state.phase == .reloadFailed,
           let failure = state.failure {
            Text(LocalizedFailure.message(for: failure).resolved)
                .font(.callout)
                .foregroundStyle(.red)
                .accessibilityIdentifier("editor.saveFailure")
        }

        switch state.phase {
        case .conflict:
            // The banner names the situation (the pinned `editor.conflict`
            // key) and then carries the recovery detail the coordinator's
            // state decides: whether the current values could be re-read, and
            // at which revision they now stand.
            VStack(alignment: .leading, spacing: 2) {
                Text(LocalizedStringResource("editor.conflict").resolved)
                    .font(.caption.weight(.semibold))
                Text(conflictDetail(for: state))
                    .font(.caption)
            }
            .foregroundStyle(.orange)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("editor.conflictBanner")
        case .reloaded:
            Text(LocalizedStringResource(
                "editor.reload.banner \(state.submitRevision ?? 0)").resolved)
                .font(.caption)
                .foregroundStyle(.orange)
                .accessibilityIdentifier("editor.reloadedBanner")
        default:
            EmptyView()
        }

        if state.phase == .saved, let saved = state.saved {
            Text(LocalizedStringResource("editor.saved \(saved.card.revision)").resolved)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.green)
                .accessibilityIdentifier("editor.saved")
        }

        if let persisted = state.persistedForReview, let draft = coordinator.draft {
            ConflictReviewView(draft: draft,
                               current: persisted,
                               structureMatches: coordinator.structureMatchesPersisted)
        }
    }

    /// The immutable source, displayed read-only: the PUT carries it verbatim,
    /// and the validator refuses any edit of it.
    private var sourceSection: some View {
        editorSection(LocalizedStringResource("editor.source.title").resolved) {
            if let draft = coordinator.draft {
                // The source itself is verbatim content in both languages.
                Text("\(draft.source.phrase)  (\(draft.source.language))")
                    .font(.body)
                    .accessibilityIdentifier("editor.source")
            }
        }
    }

    private var meaningSection: some View {
        editorSection(LocalizedStringResource("editor.meaning").resolved) {
            labeledField(LocalizedStringResource("editor.meaning").resolved) {
                TextField("",
                          text: textBinding({ $0.meaning }, { $0.meaning = $1 }))
                    .accessibilityIdentifier("editor.meaning")
            }
        }
    }

    /// Both target sections, in the card's own order, each with every variant
    /// and warning the persisted card has — no entries added, removed, or
    /// reordered. No visibility filter: the correction edits the full content.
    private var targetSections: some View {
        ForEach(Array((coordinator.draft?.targets ?? []).enumerated()), id: \.offset) {
            targetIndex, target in
            let language = target.language
            editorSection(LocalizedStringResource(
                "editor.language.readOnly \(CardPresentation.localizedLanguageName(language))")
                .resolved) {
                ForEach(Array(target.variants.indices), id: \.self) { variantIndex in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(LocalizedStringResource(
                            "editor.variant.index \(variantIndex + 1)").resolved)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        labeledField(LocalizedStringResource("editor.field.phrase").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].variants[variantIndex].phrase },
                                { $0.targets[targetIndex].variants[variantIndex].phrase = $1 }))
                                .accessibilityIdentifier(
                                    "editor.variant.\(language).\(variantIndex + 1).phrase")
                        }
                        labeledField(LocalizedStringResource("editor.field.register").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].variants[variantIndex].register },
                                { $0.targets[targetIndex].variants[variantIndex].register = $1 }))
                                .accessibilityIdentifier(
                                    "editor.variant.\(language).\(variantIndex + 1).register")
                        }
                        labeledField(LocalizedStringResource("editor.field.closeness").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].variants[variantIndex].closenessNote },
                                { $0.targets[targetIndex].variants[variantIndex].closenessNote = $1 }))
                                .accessibilityIdentifier(
                                    "editor.variant.\(language).\(variantIndex + 1).closeness")
                        }
                        labeledField(LocalizedStringResource("editor.field.example").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].variants[variantIndex].example },
                                { $0.targets[targetIndex].variants[variantIndex].example = $1 }))
                                .accessibilityIdentifier(
                                    "editor.variant.\(language).\(variantIndex + 1).example")
                        }
                    }
                }
                ForEach(Array(target.warnings.indices), id: \.self) { warningIndex in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(LocalizedStringResource(
                            "editor.warning.index \(warningIndex + 1)").resolved)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        labeledField(LocalizedStringResource("editor.field.phrase").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].warnings[warningIndex].phrase },
                                { $0.targets[targetIndex].warnings[warningIndex].phrase = $1 }))
                                .accessibilityIdentifier(
                                    "editor.warning.\(language).\(warningIndex + 1).phrase")
                        }
                        labeledField(LocalizedStringResource("editor.field.note").resolved) {
                            TextField("", text: textBinding(
                                { $0.targets[targetIndex].warnings[warningIndex].note },
                                { $0.targets[targetIndex].warnings[warningIndex].note = $1 }))
                                .accessibilityIdentifier(
                                    "editor.warning.\(language).\(warningIndex + 1).note")
                        }
                    }
                }
            }
        }
    }

    /// The usage notes: every note the persisted card has, in order, editable
    /// text within the fixed count.
    private var usageNotesSection: some View {
        editorSection(LocalizedStringResource("editor.usage.title").resolved) {
            if let draft = coordinator.draft, !draft.usageNotes.isEmpty {
                ForEach(Array(draft.usageNotes.indices), id: \.self) { noteIndex in
                    labeledField(LocalizedStringResource(
                        "editor.usage.index \(noteIndex + 1)").resolved) {
                        TextField("", text: textBinding(
                            { $0.usageNotes[noteIndex] },
                            { $0.usageNotes[noteIndex] = $1 }))
                            .accessibilityIdentifier("editor.usage.\(noteIndex + 1)")
                    }
                }
            }
        }
    }

    /// The origin status — the only choice the form offers beyond text — and
    /// its note.
    private var originSection: some View {
        editorSection(LocalizedStringResource("editor.origin.title").resolved) {
            // A menu holding the picker, so the hit area is this app's own
            // label at no less than 44 × 44 points (GH-72, AC4).
            let status = textBinding({ $0.origin.status }, { $0.origin.status = $1 })
            let statusName = LocalizedStringResource("editor.origin.status.label").resolved
            let statusValue = CardPresentation.localizedOriginLabel(status.wrappedValue)
            Menu {
                Picker(statusName, selection: status) {
                    Text(LocalizedStringResource("card.origin.imagery").resolved).tag("imagery")
                    Text(LocalizedStringResource("card.origin.unknown").resolved).tag("unknown")
                }
            } label: {
                HStack(spacing: 4) {
                    Text(statusValue)
                    Image(systemName: "chevron.up.chevron.down")
                        .accessibilityHidden(true)
                }
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
            }
            .accessibilityLabel(statusName)
            .accessibilityValue(statusValue)
            .accessibilityIdentifier("editor.originStatus")
            labeledField(LocalizedStringResource("editor.origin.note").resolved) {
                TextField("", text: textBinding({ $0.origin.note },
                                                { $0.origin.note = $1 }))
                    .accessibilityIdentifier("editor.originNote")
            }
        }
    }

    /// The coordinator's own action gates: the explicit reload whenever the
    /// view model offers one, and the Save disabled by exactly the view
    /// model's `canSubmit` — structure guard included.
    private var footer: some View {
        HStack {
            if coordinator.canReload {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button {
                    coordinator.reloadCurrent()
                } label: {
                    Text(LocalizedStringResource("editor.reload").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("editor.reload")
            }
            Spacer()
            Button {
                coordinator.save()
            } label: {
                Text(coordinator.state.phase == .saving
                     ? LocalizedStringResource("common.saving").resolved
                     : LocalizedStringResource("common.save").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderedProminent)
            .disabled(!coordinator.canSubmit)
            .accessibilityIdentifier("editor.save")
        }
        .padding()
    }

    /// The conflict banner's recovery detail (GH-71): whether the current
    /// values could be re-read, and at which revision they now stand. The
    /// revision travels as an interpolated argument; the wording is the
    /// catalog's.
    private func conflictDetail(for state: CardEditState) -> String {
        guard state.persistedForReview != nil else {
            return LocalizedStringResource("editor.conflict.detailNoReload").resolved
        }
        let revision = state.persistedForReview?.revision ?? state.submitRevision ?? 0
        return LocalizedStringResource("editor.conflict.detail \(revision)").resolved
    }

    // MARK: - Section building

    private func editorSection<Content: View>(
        _ title: String,
        @ViewBuilder content: () -> Content
    ) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            // Every section heading carries the header trait (GH-72), so a
            // screen reader can move between the form's sections — source,
            // meaning, each target language, usage notes, origin — in order.
            Text(title)
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            content()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// One editable field under its own caption: a placeholder disappears
    /// once a field is prefilled, so every field carries a persistent label
    /// above it, the way the Mac editor captions each field. The field takes
    /// the caption as its accessibility label, so VoiceOver names it on focus,
    /// and keeps its own accessibility identifier. Every field's tappable
    /// area is at least 44 points tall, and a tap anywhere in it focuses the
    /// field (GH-72, AC4).
    private func labeledField<Content: View>(
        _ caption: String,
        @ViewBuilder _ field: () -> Content
    ) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(caption)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
            field()
                .accessibilityLabel(caption)
                .modifier(TapToFocus())
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: - Draft bindings

    /// One draft field as a binding: reads through the coordinator's live
    /// draft and writes the edited value back into it, so every keystroke
    /// lands in the draft the next `save()` submits.
    private func textBinding(_ read: @escaping (CardContent) -> String,
                             _ write: @escaping (inout CardContent, String) -> Void)
        -> Binding<String> {
        Binding(
            get: { coordinator.draft.map(read) ?? "" },
            set: { newValue in
                guard var updated = coordinator.draft else { return }
                write(&updated, newValue)
                coordinator.draft = updated
            }
        )
    }

    // MARK: - Dismissal

    /// Whether the draft carries an edit the saved content has not absorbed:
    /// compared against the content the last successful open or save put on
    /// screen, so a conflict, a failure or a reload never makes a clean editor
    /// dirty, and a save makes the editor clean again.
    private var isDirty: Bool {
        guard let draft = coordinator.draft else { return false }
        guard let pristine else { return false }
        return draft != pristine
    }

    /// Record the content a dirty comparison starts from: the seeded draft on
    /// a fresh open of a card, and the saved content after every successful
    /// save. The idle state clears it, so a reopen starts from nothing. A
    /// fresh open's loading state clears it too: a swipe-dismissed clean
    /// editor never cancels the coordinator, so the reused coordinator can
    /// still hold the previous card's state — and the old pristine content
    /// must not survive into the new open. A reload keeps its draft, so it
    /// is unaffected.
    private func recordPristine() {
        let state = coordinator.state
        switch state.phase {
        case .idle:
            pristine = nil
            pristineCardID = nil
        case .loading where state.draft == nil:
            pristine = nil
            pristineCardID = nil
        case .editing:
            if pristineCardID != state.cardID || pristine == nil {
                pristine = state.draft
                pristineCardID = state.cardID
            }
        case .saved:
            pristine = state.draft
            pristineCardID = state.cardID
        default:
            break
        }
    }

    /// The close button: a clean editor closes at once; a dirty one first
    /// asks the one question it must — discard the edits, or keep editing.
    private func requestClose() {
        if isDirty {
            confirmingDiscard = true
        } else {
            onClose()
        }
    }
}