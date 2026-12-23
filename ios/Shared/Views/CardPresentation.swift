import Foundation
import PhraseMatchCore

/// Display rules shared by the card and preview views.
///
/// The views in this directory are presentation only — no navigation, HTTP or
/// storage lives here, and the app and Share extension compile the same files
/// against `PhraseMatchCore` alone. The display rules are plain functions, so
/// they are testable without rendering SwiftUI; the wording of headings,
/// language names and origin labels comes from the string catalog.
///
/// Visibility filters *display* only (ADR 0001 item 13, the same rule
/// `AppSettings` documents): `CardContent` and its members are value types, so
/// filtering produces a new array holding the same target values and the
/// decoded model is never mutated. A hidden language still travels in the
/// lookup request, the cache, and a correction.
enum CardPresentation {
    /// The two target language codes the contract defines, `de` first.
    static let germanLanguage = "de"
    static let englishLanguage = "en"

    /// The card's targets filtered by the device's visibility preference.
    ///
    /// `both` returns the targets in their original order; `german` keeps the
    /// `de` block; `english` keeps the `en` block. The filter never reorders
    /// and the source `CardContent` is untouched.
    static func visibleTargets(_ content: CardContent,
                               visibility: TargetVisibility) -> [CardTarget] {
        switch visibility {
        case .both:
            return content.targets
        case .german:
            return content.targets.filter { $0.language == germanLanguage }
        case .english:
            return content.targets.filter { $0.language == englishLanguage }
        }
    }

    /// Whether a single language passes the visibility preference. Used for a
    /// preview event, whose one variant belongs to one language.
    static func isLanguageVisible(_ language: String,
                                  visibility: TargetVisibility) -> Bool {
        switch visibility {
        case .both:
            return true
        case .german:
            return language == germanLanguage
        case .english:
            return language == englishLanguage
        }
    }

    /// A variant paired with its one-based rank: a variant's position in its
    /// target's `variants` array is its rank.
    struct RankedVariant: Identifiable {
        var rank: Int
        var variant: CardVariant
        var id: Int { rank }
    }

    /// A warning paired with its array position, so a row keeps a stable
    /// identity even if two warnings ever share a phrase.
    struct WarningRow: Identifiable {
        var id: Int
        var warning: CardWarning
    }

    /// A usage note paired with its array position.
    struct UsageNoteRow: Identifiable {
        var id: Int
        var note: String
    }

    /// The target's variants with their one-based ranks, in array order.
    static func rankedVariants(of target: CardTarget) -> [RankedVariant] {
        target.variants.enumerated().map {
            RankedVariant(rank: $0.offset + 1, variant: $0.element)
        }
    }

    /// The target's warnings in array order.
    static func warningRows(of target: CardTarget) -> [WarningRow] {
        target.warnings.enumerated().map {
            WarningRow(id: $0.offset, warning: $0.element)
        }
    }

    /// The card's usage notes in array order.
    static func usageNoteRows(of content: CardContent) -> [UsageNoteRow] {
        content.usageNotes.enumerated().map {
            UsageNoteRow(id: $0.offset, note: $0.element)
        }
    }
}
