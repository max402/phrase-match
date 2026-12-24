import SwiftUI
import PhraseMatchCore

/// The conflict comparison inside the card editor (GH-122): the retained draft
/// beside the persisted card the next PUT would replace, in two distinct
/// read-only sections.
///
/// This view decides nothing and acts on nothing. Every action the writer can
/// take from a conflict — resubmit the retained draft, reload the current
/// values — belongs to the coordinator, and the editor renders those controls
/// from the coordinator's own gates (`canSubmit`, `canReload`). What this view
/// owes the writer is the comparison itself: after a stale revision the draft
/// is kept exactly as edited and the re-read card is put on review, so both
/// documents are shown in full — every field the PUT would overwrite — and a
/// diverged list structure is named as the reason Save is blocked.
///
/// Presentation only: no navigation, HTTP or storage, and no visibility
/// filtering — the comparison shows both target sections whatever the display
/// preference says, because a conflict is about the card's full content.
struct ConflictReviewView: View {
    /// The draft the editor holds: what the next PUT would submit, retained
    /// through the conflict exactly as the writer last edited it.
    let draft: CardContent

    /// The persisted card on review — the client's post-conflict re-read —
    /// whose revision the next resubmission carries.
    let current: CardEnvelope

    /// Whether the draft's list structure still matches the card on review.
    /// False means the next PUT would replace lists the form cannot represent,
    /// which is why the coordinator blocks the resubmission.
    let structureMatches: Bool

    init(draft: CardContent, current: CardEnvelope, structureMatches: Bool) {
        self.draft = draft
        self.current = current
        self.structureMatches = structureMatches
    }

    /// The explanation appended when a persisted comparison's list structure
    /// blocks the resubmission: the next PUT replaces the full content and the
    /// form cannot add, remove, or reorder entries, so the writer needs to know
    /// why Save is disabled — and that the draft survives for manual recovery.
    /// The wording is the catalog's (GH-71), resolved in the device's language.
    static let structureMismatchNote =
        LocalizedStringResource("review.structureMismatch").resolved

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            // The two documents being compared are labelled sections: each
            // heading carries the header trait (GH-72), so a screen reader
            // names the draft and the persisted card as separate sections and
            // can jump between them, and every value below carries its own
            // draft/persisted identity in its identifier.
            VStack(alignment: .leading, spacing: 6) {
                Text(LocalizedStringResource("review.draft.heading").resolved)
                    .font(.subheadline.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("review.draft.heading")
                contentRows(of: draft, tag: "draft")
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("editor.review.draft")

            VStack(alignment: .leading, spacing: 6) {
                Text(LocalizedStringResource(
                    "review.persisted.heading \(current.revision)").resolved)
                    .font(.subheadline.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("review.persisted.heading")
                contentRows(of: current.content, tag: "persisted")
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("editor.review.persisted")

            if !structureMatches {
                Text(Self.structureMismatchNote)
                    .font(.caption)
                    .foregroundStyle(.orange)
                    .accessibilityIdentifier("editor.structureNote")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        // The container carries the identifier naming the comparison itself;
        // its children keep their own identifiers and stay individually
        // visible inside it.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("editor.conflictReview")
    }

    /// One document's every stored value, read-only: the meaning, each
    /// variant's phrase, register, closeness note and example, each warning's
    /// phrase and note, the usage notes, and the origin status and note. The
    /// PUT replaces the *full* content, so reviewing only the ranked phrases
    /// would hide the fields it silently overwrites.
    @ViewBuilder
    private func contentRows(of content: CardContent, tag: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            // Every label is a catalog key and every stored value is an
            // interpolated argument (GH-71): the comparison re-labels with the
            // device's language and shows both documents' content verbatim.
            Text(LocalizedStringResource("review.meaning \(content.meaning)").resolved)
                .accessibilityIdentifier("review.\(tag).meaning")

            ForEach(Array(content.targets.enumerated()), id: \.offset) { _, target in
                Text(LocalizedStringResource(
                    "review.language.readOnly \(CardPresentation.localizedLanguageName(target.language))")
                    .resolved)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.secondary)
                ForEach(Array(target.variants.enumerated()), id: \.offset) { index, variant in
                    Text(LocalizedStringResource(
                        "review.variant \(index + 1) \(variant.phrase) \(variant.register)")
                        .resolved)
                        .accessibilityIdentifier(
                            "review.\(tag).variant.\(target.language).\(index + 1)")
                    Text(LocalizedStringResource(
                        "review.closeness \(variant.closenessNote)").resolved)
                    Text(LocalizedStringResource("review.example \(variant.example)").resolved)
                }
                ForEach(Array(target.warnings.enumerated()), id: \.offset) { index, warning in
                    Text(LocalizedStringResource(
                        "review.warning \(warning.phrase) \(warning.note)").resolved)
                        .accessibilityIdentifier(
                            "review.\(tag).warning.\(target.language).\(index + 1)")
                }
            }

            ForEach(Array(content.usageNotes.enumerated()), id: \.offset) { index, note in
                Text(LocalizedStringResource("review.usage \(note)").resolved)
                    .accessibilityIdentifier("review.\(tag).usage.\(index + 1)")
            }

            Text(LocalizedStringResource(
                "review.origin \(CardPresentation.localizedOriginLabel(content.origin.status)) \(content.origin.note)")
                .resolved)
                .accessibilityIdentifier("review.\(tag).origin")
        }
        .font(.caption)
    }
}