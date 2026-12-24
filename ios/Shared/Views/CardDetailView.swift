import SwiftUI
import PhraseMatchCore

/// A completed card: the source phrase, its meaning, the visible target
/// sections with ranked variants and warnings, the usage notes, and the origin
/// status and note.
///
/// Presentation only — no navigation, HTTP or storage — so the app and the
/// Share extension compose the same view. The visibility preference filters
/// which target sections are shown through `CardPresentation.visibleTargets`;
/// the card model itself is never changed. Empty warnings and empty usage
/// notes render no heading (see `TargetSectionView`). The body is a scrollable
/// column of semantic text styles with no fixed heights, so accessible text
/// sizes wrap and grow the card instead of clipping it.
///
/// Accessibility (GH-72): the card reads in its document order — source,
/// meaning, the target sections with their ranked variants, warnings, usage
/// notes, origin — and every section heading (usage notes, origin status, and
/// the target sections' own language headings) carries the header trait, so a
/// screen reader can move between headings in that order.
struct CardDetailView: View {
    let card: CardEnvelope
    let targets: TargetVisibility

    init(card: CardEnvelope, targets: TargetVisibility) {
        self.card = card
        self.targets = targets
    }

    var body: some View {
        ScrollView {
            cardContent
                .padding()
        }
        .accessibilityIdentifier("card.detail")
    }

    /// The card's own layout, separate from the scroll container so tests and
    /// embedding screens can compose or render the content itself.
    var cardContent: some View {
        let content = card.content
        let visibleTargets = CardPresentation.visibleTargets(content,
                                                             visibility: targets)
        return VStack(alignment: .leading, spacing: 16) {
            Text(content.source.phrase)
                .font(.largeTitle.weight(.semibold))
                .accessibilityIdentifier("card.source")

            Text(content.meaning)
                .font(.body)
                .accessibilityIdentifier("card.meaning")

            ForEach(visibleTargets, id: \.language) { target in
                TargetSectionView(target: target)
            }

            if !content.usageNotes.isEmpty {
                Text(LocalizedStringResource("card.usageNotes").resolved)
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("usage.heading")

                ForEach(CardPresentation.usageNoteRows(of: content), id: \.id) { row in
                    Text(row.note)
                        .font(.body)
                        .accessibilityIdentifier("usage.\(row.id)")
                }
            }

            VStack(alignment: .leading, spacing: 4) {
                Text(CardPresentation.localizedOriginLabel(content.origin.status))
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("origin.status")
                Text(content.origin.note)
                    .font(.body)
                    .accessibilityIdentifier("origin.note")
            }
        }
    }
}
