import SwiftUI
import PhraseMatchCore

/// One target language block: a named section, its ranked variants, and the
/// phrases to avoid.
///
/// The language section is named through `CardPresentation.localizedLanguageName`, the
/// variants carry their one-based ranks, and every warning shows its phrase and
/// note. The warnings heading appears only when the target has warnings, so an
/// empty warnings array renders no empty heading.
///
/// Accessibility (GH-72): the language heading and the warnings heading carry
/// the header trait, so a screen reader can jump between sections in the
/// order the card reads — the named language first, then its ranked variants
/// (each announced with its own language, rank and phrase by `VariantView`),
/// then the phrases to avoid.
struct TargetSectionView: View {
    let target: CardTarget

    init(target: CardTarget) {
        self.target = target
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(CardPresentation.localizedLanguageName(target.language))
                .font(.title2.weight(.semibold))
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("target.name.\(target.language)")

            ForEach(CardPresentation.rankedVariants(of: target), id: \.rank) { row in
                VariantView(variant: row.variant, rank: row.rank, language: target.language)
            }

            if !target.warnings.isEmpty {
                Text(LocalizedStringResource("card.avoid").resolved)
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("warnings.heading")

                ForEach(CardPresentation.warningRows(of: target), id: \.id) { row in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(row.warning.phrase)
                            .font(.body.weight(.semibold))
                            .accessibilityIdentifier("warning.phrase.\(row.id)")
                        Text(row.warning.note)
                            .font(.body)
                            .accessibilityIdentifier("warning.note.\(row.id)")
                    }
                    .accessibilityIdentifier("warning.\(row.id)")
                }
            }
        }
        .accessibilityIdentifier("target.section.\(target.language)")
    }
}
