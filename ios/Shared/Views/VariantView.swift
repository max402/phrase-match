import SwiftUI
import PhraseMatchCore

/// One ranked equivalent: the rank, phrase, register, closeness note, and
/// example, stacked and wrapping.
///
/// The rank is supplied by the caller and is the variant's one-based position
/// in its target's `variants` array (`CardPresentation.rankedVariants(of:)`
/// is the single place that maps array position to rank). All text is rendered
/// verbatim from the model with semantic text styles and no fixed height or
/// line limit, so accessible text sizes wrap instead of clipping.
///
/// VoiceOver announcement (GH-72): the rank and phrase line carries an
/// explicit localized accessibility label that names the variant's language,
/// its one-based rank and its phrase together — "German, variant 1, …" — so a
/// screen reader hears the complete fact in one reading order instead of
/// picking the rank up from a heading elsewhere on the screen. The visible
/// line is unchanged; the label replaces its announcement, so the rank is
/// never announced twice. The register, closeness note and example below stay
/// individually readable.
struct VariantView: View {
    let variant: CardVariant
    let rank: Int

    /// The variant's target language code, named in the accessibility label.
    let language: String

    init(variant: CardVariant, rank: Int, language: String) {
        self.variant = variant
        self.rank = rank
        self.language = language
    }

    /// The VoiceOver announcement of this variant: its language, its one-based
    /// rank and its phrase, composed through one localized format so both
    /// languages own the wording (GH-72).
    var announcedLabel: String {
        LocalizedStringResource(
            "variant.announced \(CardPresentation.localizedLanguageName(language)) \(rank) \(variant.phrase)"
        ).resolved
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            // The rank and the phrase travel through one localized format
            // (GH-71): the rank is an interpolated argument, the phrase is
            // verbatim content, and the catalog owns the wording of both
            // languages' rank lines.
            Text(LocalizedStringResource("variant.ranked \(rank) \(variant.phrase)").resolved)
                .font(.title3.weight(.semibold))
                .accessibilityLabel(announcedLabel)
                .accessibilityIdentifier("variant.phrase.\(rank)")
            Text(variant.register)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("variant.register.\(rank)")
            Text(variant.closenessNote)
                .font(.body)
                .accessibilityIdentifier("variant.closeness.\(rank)")
            Text(variant.example)
                .font(.body)
                .italic()
                .accessibilityIdentifier("variant.example.\(rank)")
        }
        .accessibilityIdentifier("variant.\(rank)")
    }
}
