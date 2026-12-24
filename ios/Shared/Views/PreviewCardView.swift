import SwiftUI
import PhraseMatchCore

/// The provisional result shown while a lookup is still streaming: a visible
/// "Preliminary result" label, a progress indicator, the interpreted meaning,
/// and — only when the preview's language passes the visibility preference —
/// that language's variant.
///
/// A hidden language never exposes its variant: the meaning and the progress
/// indicator stay, the variant line is dropped. Presentation only, like the
/// rest of the views in this directory, with semantic text styles and no fixed
/// heights so accessible text sizes wrap.
struct PreviewCardView: View {
    let preview: PreviewEvent
    let targets: TargetVisibility

    init(preview: PreviewEvent, targets: TargetVisibility) {
        self.preview = preview
        self.targets = targets
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringResource("lookup.provisional").resolved)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("preview.preliminary")

            // The indicator is named, not just drawn (GH-72): a screen reader
            // hears that the lookup is still running instead of an unlabelled
            // spinner.
            ProgressView()
                .accessibilityLabel(LocalizedStringResource("lookup.progress").resolved)
                .accessibilityIdentifier("preview.progress")

            Text(preview.meaning)
                .font(.body)
                .accessibilityIdentifier("preview.meaning")

            if CardPresentation.isLanguageVisible(preview.language,
                                                  visibility: targets) {
                Text(CardPresentation.localizedLanguageName(preview.language))
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("preview.language")
                VariantView(variant: preview.variant, rank: 1, language: preview.language)
                    .accessibilityIdentifier("preview.variant")
            }
        }
        .padding()
        .accessibilityIdentifier("preview.card")
    }
}
