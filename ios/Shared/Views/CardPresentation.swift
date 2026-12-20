import Foundation
import PhraseMatchCore

/// Display rules shared by the card and preview views.
///
/// The views in this directory are presentation only — no navigation, HTTP or
/// storage lives here, and the app and Share extension compile the same files
/// against `PhraseMatchCore` alone. Everything the views show that is *not*
/// user or backend content — section headings, language names, origin labels —
/// is decided here as a plain function, so the labels are testable without
/// rendering SwiftUI and every view stays a thin composer of these rules.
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

    /// The label every preview carries, so a result still streaming is never
    /// mistaken for a completed card.
    static let preliminaryLabel = "Preliminary result"

    /// The heading above a target's warnings. Shown only when the warnings
    /// array is non-empty; an empty array renders no heading at all.
    static let avoidHeading = "Avoid"

    /// The heading above a card's usage notes. Shown only when the
    /// `usageNotes` array is non-empty.
    static let usageNotesHeading = "Usage notes"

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

    /// The name of a target language section. The two contract languages have
    /// fixed names; any other code is shown as it arrived, verbatim.
    static func languageName(_ language: String) -> String {
        switch language {
        case germanLanguage:
            return "German"
        case englishLanguage:
            return "English"
        default:
            return language
        }
    }

    /// Distinct labels for the two origin statuses the contract defines
    /// (`imagery` and `unknown`, the only values `CardEditViewModel` accepts).
    /// Any other status is shown as it arrived.
    static func originLabel(_ status: String) -> String {
        switch status {
        case "imagery":
            return "Imagery"
        case "unknown":
            return "Unknown origin"
        default:
            return status
        }
    }
}
