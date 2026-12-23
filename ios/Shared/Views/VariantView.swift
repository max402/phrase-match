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
struct VariantView: View {
    let variant: CardVariant
    let rank: Int

    init(variant: CardVariant, rank: Int) {
        self.variant = variant
        self.rank = rank
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            // The rank and the phrase travel through one localized format
            // (GH-71): the rank is an interpolated argument, the phrase is
            // verbatim content, and the catalog owns the wording of both
            // languages' rank lines.
            Text(LocalizedStringResource("variant.ranked \(rank) \(variant.phrase)").resolved)
                .font(.title3.weight(.semibold))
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
