import Foundation
import PhraseMatchCore
import Testing

@testable import PhraseMatch

/// The iOS cache key and the iOS admission check, pinned to the vectors
/// GH-57.1 shipped for both mobile clients.
///
/// `contract/fixtures/mobile/normalization.json` is the shared contract, not an
/// iOS copy of it: the folder reference puts the repository's own file in the
/// test bundle, so these expectations cannot drift from the backend's rule
/// without the same file failing on Android and in the contract suite.
@Suite("PhraseKey")
struct PhraseKeyTests {
    /// One vector from the shared file.
    private struct Vector: Decodable, Sendable {
        let id: String
        let input: String
        let normalized: String
        let valid: Bool
    }

    /// Every vector in the shared file, in the order the file lists them.
    private static func loadVectors() throws -> [Vector] {
        let resources = try #require(Bundle(for: FixtureToken.self).resourceURL)
        let file = resources.appending(path: "fixtures/mobile/normalization.json")
        let data = try Data(contentsOf: file)
        return try JSONDecoder().decode([Vector].self, from: data)
    }

    /// AC: the original vectors hold for the wrapper, both for the normalized
    /// form and for the admission verdict.
    @Test("The shared normalization vectors hold for the iOS wrapper")
    func sharedVectorsHoldForNormalizeAndIsValid() throws {
        let vectors = try Self.loadVectors()
        // A vacuous run would pass every assertion below, so the file the suite
        // is supposed to be reading is checked first.
        #expect(vectors.count >= 9, "expected the shared vectors, read \(vectors.count)")
        #expect(Set(vectors.map(\.id)).count == vectors.count, "vector ids must be distinct")

        for vector in vectors {
            #expect(PhraseKey.normalize(vector.input) == vector.normalized,
                    "vector \(vector.id): normalize")
            #expect(PhraseKey.isValid(vector.input) == vector.valid,
                    "vector \(vector.id): isValid")
        }
    }

    /// The wrapper adds no rule of its own: whatever the shared core answers for
    /// a phrase is what the iOS cache keys on. This is the reuse ADR 0001 asked
    /// for, pinned rather than asserted in a comment.
    @Test("The wrapper returns exactly what the shared core helper returns")
    func wrapperDelegatesToTheSharedCore() {
        let phrases = [
            "ДЕЛАТЬ из мухи слона", " всё ", "всё\tещё", "А-Б!", "е\u{0308}ж", "\u{00a0}\u{2003}",
            "a\u{0301}b", "Делать\u{2028}из", "Σ", "А\u{0301}", " Making a fuss ",
        ]
        for phrase in phrases {
            let scalars = Array(phrase.unicodeScalars)
            #expect(PhraseKey.normalize(phrase) == CardContentValidator.normalize(phrase),
                    "normalize diverged for \(scalars)")
            #expect(PhraseKey.isValid(phrase)
                    == (!CardContentValidator.normalize(phrase).isEmpty
                        && !CardContentValidator.containsControlCharacters(phrase)
                        && phrase.unicodeScalars.count <= PhraseKey.maximumCodePoints),
                    "isValid diverged for \(scalars)")
        }
    }

    /// Normalizing twice changes nothing, and a combining mark that followed a
    /// separator stays attached to it instead of being dropped with the space:
    /// the two properties that made the shared helper collapse whitespace by
    /// scalars rather than by grapheme clusters.
    @Test("Normalization is idempotent and keeps a mark that follows a space")
    func normalizationIsIdempotentAndScalarBased() {
        for phrase in ["ЁЖ", " a\u{0301}b ", "\u{00a0}ДЕЛАТЬ\u{00a0}из", "е\u{0308}ё\u{0301}", "Α-Σ"] {
            let once = PhraseKey.normalize(phrase)
            #expect(PhraseKey.normalize(once) == once, "not idempotent for \(phrase)")
        }

        // Two separators of different kinds collapse to one space and the mark
        // that followed them survives, attached to the space the way the
        // backend's own collapse leaves it. A character-based split would drop
        // the mark with the separator instead.
        #expect(PhraseKey.normalize("a\u{0020}\u{0301}b") == "a\u{0020}\u{0301}b")
        #expect(PhraseKey.normalize("a\u{0020}\u{00a0}\u{0301}b") == "a\u{0020}\u{0301}b")
        // The mark is content, not spacing, so a separator after it is a real
        // separator between content and survives as one space.
        #expect(PhraseKey.normalize("a\u{0020}\u{00a0}\u{0301}\u{2003}b")
                == "a\u{0020}\u{0301}\u{0020}b")
    }

    /// Length is counted in Unicode code points of the text as submitted, the
    /// way plan §4 and the backend's `RequestValidator` count it: a phrase that
    /// normalization would bring back under the cap is still refused because
    /// what arrived was too long.
    @Test("Length is counted on the submitted text, in code points")
    func lengthIsCountedOnTheSubmittedText() {
        let exactlyAtTheCap = String(repeating: "а", count: PhraseKey.maximumCodePoints)
        #expect(PhraseKey.normalize(exactlyAtTheCap).unicodeScalars.count
                == PhraseKey.maximumCodePoints)
        #expect(PhraseKey.isValid(exactlyAtTheCap))

        // One code point over the cap as submitted, and normalization trims the
        // separator back to exactly the cap: the verdict follows the submission.
        let overBeforeNormalization = "\u{00a0}" + exactlyAtTheCap
        #expect(PhraseKey.normalize(overBeforeNormalization).unicodeScalars.count
                == PhraseKey.maximumCodePoints)
        #expect(!PhraseKey.isValid(overBeforeNormalization))

        // A supplementary-plane character is one code point, not the two UTF-16
        // units that would make this phrase look over-long.
        let withEmoji = String(repeating: "а", count: PhraseKey.maximumCodePoints - 1) + "😀"
        #expect(withEmoji.unicodeScalars.count == PhraseKey.maximumCodePoints)
        #expect(PhraseKey.isValid(withEmoji))

        #expect(!PhraseKey.isValid(""))
    }
}

/// Resolves the bundle these tests were loaded from, so the fixture lookup never
/// falls back to the host app's bundle.
private final class FixtureToken: NSObject {}
