import Foundation
import PhraseMatchCore

/// The phrase a cache slot is addressed by, and the check that decides whether
/// a submission may be sent at all.
///
/// Both are wrappers, deliberately: `PhraseMatchCore` already owns the shared
/// normalization and control-character rules the macOS client uses, and GH-57.1
/// pinned them for both mobile clients with the vectors in
/// `contract/fixtures/mobile/normalization.json`. Reusing that helper is what
/// keeps the iOS cache key and the iOS admission check from drifting from the
/// backend's rule by way of an iOS-only copy of it.
///
/// The one difference the runtimes cannot close is case mapping: Foundation's
/// tables are not the pinned JDK's, so a pair such as `Α-Σ` and `α-σ` folds
/// together here and stays apart on the server (the same divergence that makes
/// the macOS client send its duplicate decisions to the backend). That is
/// acceptable *because* this is only a device-side key: it decides which
/// snapshot this device reopens offline and which submissions count as one
/// phrase here, while the backend stays the authority on which card a phrase
/// resolves to.
enum PhraseKey {
    /// The longest phrase that may be submitted, counted in Unicode code points
    /// of the submitted text — the unit plan §4 counts ("above 160 Unicode
    /// characters") and the unit the backend's `RequestValidator` measures, so a
    /// phrase outside the BMP is measured the same way on both sides.
    static let maximumCodePoints = 160

    /// The normalization rule the cache is keyed by: NFC, Unicode whitespace
    /// collapsed to single spaces by scalar, trimmed, lowercased as root-like as
    /// this runtime gets, then NFC again. Punctuation, accents and е/ё survive,
    /// so `ЁЖ`, ` ёж ` and `е\u{0308}ж` all key one slot.
    static func normalize(_ phrase: String) -> String {
        CardContentValidator.normalize(phrase)
    }

    /// Whether `phrase` may be submitted, mirroring the backend's admission
    /// check for a `POST /lookups` phrase: one to `maximumCodePoints` code
    /// points, no Unicode control character, and not nothing once normalized.
    ///
    /// Length is measured on the submitted text, not on the normalized form,
    /// exactly as the backend measures it: a phrase that normalization would
    /// shorten but that arrives too long is refused here too.
    static func isValid(_ phrase: String) -> Bool {
        let codePoints = phrase.unicodeScalars.count
        guard codePoints > 0, codePoints <= maximumCodePoints else { return false }
        guard !CardContentValidator.containsControlCharacters(phrase) else { return false }
        return !normalize(phrase).isEmpty
    }
}
