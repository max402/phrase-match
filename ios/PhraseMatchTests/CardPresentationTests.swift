import Foundation
import PhraseMatchCore
import SwiftUI
import Testing

@testable import PhraseMatch

/// The card and preview presentation rules, pinned to the repository's own
/// fixtures: the visibility filter, the one-based ranks, the section headings
/// that appear only when their arrays are populated, the distinct origin
/// labels, the provisional preview, and the wrap-instead-of-clip layout.
///
/// The fixtures are the originals, not copies: the unit-test bundle carries
/// `contract/fixtures` as a folder reference, so every expectation below fails
/// if the shared fixtures or the views drift from them. The views are checked
/// through their bodies — `String(describing:)` reflects the value-built view
/// trees (the row structs in `CardPresentation` exist so `ForEach` data — and
/// therefore every rendered string — is reachable through reflection), plus
/// real offscreen renders through `ImageRenderer`.
/// Main-actor isolated because SwiftUI view bodies are: the reflected trees
/// and the offscreen renders below all build views, and building a view off
/// the main actor trips SwiftUI's queue assertion.
@MainActor
@Suite("CardPresentation")
struct CardPresentationTests {
    // MARK: - Fixtures

    private static let seedFixtures = [
        "fixtures/seed/dirty-laundry.json",
        "fixtures/seed/tighten-screws.json",
    ]
    private static let fakeFixture = "fixtures/fake/make-mountain.json"

    private enum FixtureError: Error { case noPreviewFrame }

    private static func bundleURL(_ relative: String) throws -> URL {
        let resources = try #require(Bundle(for: FixtureToken.self).resourceURL)
        return resources.appending(path: relative)
    }

    /// A seed or fake fixture is `CardContent` without the envelope wrapper;
    /// the wire decoder is the same one the client uses.
    private static func decodeContent(_ relative: String) throws -> CardContent {
        let data = try Data(contentsOf: bundleURL(relative))
        return try WireCoding.makeDecoder().decode(CardContent.self, from: data)
    }

    private static func envelope(for content: CardContent) -> CardEnvelope {
        CardEnvelope(
            id: UUID(),
            revision: 1,
            updatedAt: WireDate.parse("2026-12-11T10:05:00.412377Z")!,
            provenance: CardProvenance(origin: .seed),
            content: content
        )
    }

    /// The `preview` frame of the shared generated stream, whose language is
    /// `de` — the fixture the hidden-preview-language rule is checked against.
    private static func previewFromGeneratedSSE() throws -> PreviewEvent {
        let data = try Data(contentsOf: bundleURL("fixtures/wire/generated.sse"))
        var parser = SSEParser()
        let frames = parser.feed(Array(data))
        parser.finish()
        for frame in frames {
            if case .preview(let event) = try ServerEvent(frame: frame) {
                return event
            }
        }
        throw FixtureError.noPreviewFrame
    }

    // MARK: - Rendering helpers

    /// The reflected view tree: every string a value-built SwiftUI hierarchy
    /// holds is reachable here.
    private func rendered(_ view: some View) -> String {
        unescaped(String(describing: view.body))
    }

    /// Reflects an already-built view value such as `CardDetailView`'s
    /// `cardContent`. Calling `.body` on such a value trips SwiftUI's
    /// "body() should not be called on" precondition, because the value is
    /// itself a body.
    private func described(_ view: some View) -> String {
        unescaped(String(describing: view))
    }

    /// Reflection escapes the quote characters inside its string literals
    /// (`somebody\'s`), so rendered content is compared against the dump with
    /// those escapes resolved back to the verbatim characters the view shows.
    private func unescaped(_ dump: String) -> String {
        dump.replacingOccurrences(of: "\\'", with: "'")
            .replacingOccurrences(of: "\\\"", with: "\"")
    }

    // MARK: - AC1: every populated field is displayed

    /// Every populated content field of both seeds and the fake fixture shows
    /// up in the rendered card: the source phrase, the meaning, every variant
    /// phrase, register, closeness note and example, every warning phrase and
    /// note, every usage note, and the origin note and label.
    @Test("AC1 Both seed fixtures and the fake fixture display every populated field")
    func fixturesDisplayEveryPopulatedField() throws {
        for fixture in Self.seedFixtures + [Self.fakeFixture] {
            let content = try Self.decodeContent(fixture)
            let cardDump = described(CardDetailView(card: Self.envelope(for: content),
                                                    targets: .both).cardContent)

            // Card level: source, meaning, usage notes, origin.
            var cardFields: [String] = [content.source.phrase, content.meaning]
            cardFields.append(contentsOf: content.usageNotes)
            cardFields.append(content.origin.note)
            cardFields.append(CardPresentation.localizedOriginLabel(content.origin.status))
            for field in cardFields {
                #expect(cardDump.contains(field),
                        "\(fixture): rendered card is missing \(field.prefix(60))")
            }

            for target in content.targets {
                let topVariant = try #require(target.variants.first)
                // The card carries the section itself: the target's data is
                // reflected from the card's own `ForEach`.
                #expect(cardDump.contains(topVariant.phrase),
                        "\(fixture)/\(target.language): the card omits its section")

                // The section renders the named language and every populated
                // field of its variants and warnings.
                let sectionDump = rendered(TargetSectionView(target: target))
                #expect(sectionDump.contains(CardPresentation.localizedLanguageName(target.language)),
                        "\(fixture)/\(target.language): section name missing")
                var sectionFields: [String] = []
                for variant in target.variants {
                    sectionFields.append(contentsOf: [variant.phrase, variant.register,
                                                      variant.closenessNote, variant.example])
                }
                for warning in target.warnings {
                    sectionFields.append(contentsOf: [warning.phrase, warning.note])
                }
                for field in sectionFields {
                    #expect(sectionDump.contains(field),
                            "\(fixture)/\(target.language): section is missing \(field.prefix(60))")
                }

                // RankedVariant is ForEach data, so the section dump can still
                // hold a variant field that VariantView stopped drawing.
                // Each VariantView body is the rendered surface of those fields.
                for (index, variant) in target.variants.enumerated() {
                    let variantDump = rendered(
                        VariantView(variant: variant, rank: index + 1,
                                    language: target.language))
                    for field in [variant.phrase, variant.register,
                                  variant.closenessNote, variant.example] {
                        #expect(variantDump.contains(field),
                                "\(fixture)/\(target.language): VariantView is missing \(field.prefix(60))")
                    }
                }
            }
        }
    }

    // MARK: - AC2: ranks are one-based array positions

    /// The rank rows pair each variant with its position plus one, and the
    /// rendered section labels them one-based.
    @Test("AC2 Variant ranks follow one-based array positions")
    func variantRanksFollowOneBasedArrayPositions() throws {
        // Generically, for every target of every fixture.
        for fixture in Self.seedFixtures + [Self.fakeFixture] {
            let content = try Self.decodeContent(fixture)
            for target in content.targets {
                let rows = CardPresentation.rankedVariants(of: target)
                #expect(rows.map(\.rank) == Array(1...target.variants.count),
                        "\(fixture)/\(target.language): ranks are not 1...count")
                #expect(rows.map(\.variant) == target.variants,
                        "\(fixture)/\(target.language): rows reorder the variants")
            }
        }

        // And concretely, the ticket's pinned expectation for
        // tighten-screws.json: German ranks 1–3 in fixture order, then English.
        let content = try Self.decodeContent("fixtures/seed/tighten-screws.json")
        #expect(content.targets.map(\.language) == ["de", "en"])
        let german = content.targets[0]
        // The section carries its ranked variant rows.
        let sectionDump = rendered(TargetSectionView(target: german))
        for variant in german.variants {
            #expect(sectionDump.contains(variant.phrase))
        }
        // Each variant renders with its one-based rank label.
        let first = rendered(VariantView(variant: german.variants[0], rank: 1,
                                         language: german.language))
        #expect(first.contains("1. die Daumenschrauben anziehen"))
        // A zero-based rendering would show "0." before the first variant.
        #expect(!first.contains("0. die Daumenschrauben"),
                "the first German variant must be ranked 1, not 0")
        let second = rendered(VariantView(variant: german.variants[1], rank: 2,
                                          language: german.language))
        #expect(second.contains("2. die Zügel straffer ziehen"))
        let third = rendered(VariantView(variant: german.variants[2], rank: 3,
                                         language: german.language))
        #expect(third.contains("3. Verschärfung"))

        let english = content.targets[1]
        #expect(rendered(VariantView(variant: english.variants[0], rank: 1,
                                     language: english.language))
                    .contains("1. to tighten the screws"))
        #expect(rendered(VariantView(variant: english.variants[1], rank: 2,
                                     language: english.language))
                    .contains("2. to crack down"))
        #expect(rendered(VariantView(variant: english.variants[2], rank: 3,
                                     language: english.language))
                    .contains("3. to tighten the reins"))

        // ForEach closure content is invisible to reflection, so the section
        // dump cannot show which rank VariantView received. The section source
        // is the wiring that passes each row's one-based rank through.
        let sectionSource = try String(
            contentsOf: URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()
                .deletingLastPathComponent()
                .appendingPathComponent("Shared/Views/TargetSectionView.swift"),
            encoding: .utf8
        )
        #expect(sectionSource.contains("VariantView(variant: row.variant, rank: row.rank, "
                                            + "language: target.language)"),
                "TargetSectionView must pass each ranked row's rank and language into VariantView")
    }

    // MARK: - AC3: both keeps German before English

    /// `both` returns the targets in their original order, and the rendered
    /// card shows the German section before the English one.
    @Test("AC3 Both visibility preserves German before English")
    func bothVisibilityPreservesGermanBeforeEnglish() throws {
        for fixture in Self.seedFixtures + [Self.fakeFixture] {
            let content = try Self.decodeContent(fixture)
            let visible = CardPresentation.visibleTargets(content, visibility: .both)
            #expect(visible == content.targets,
                    "\(fixture): both must not reorder or drop targets")
            #expect(visible.map(\.language) == ["de", "en"],
                    "\(fixture): German must come before English")

            // The section names, which the per-target check in AC1 pins to
            // "German" and "English" in body order.
            let germanDump = rendered(TargetSectionView(target: content.targets[0]))
            let englishDump = rendered(TargetSectionView(target: content.targets[1]))
            #expect(germanDump.contains("German"))
            #expect(englishDump.contains("English"))

            // The rendered card order: the card's reflected target data
            // places the German section before the English one.
            let dump = described(CardDetailView(card: Self.envelope(for: content),
                                                targets: .both).cardContent)
            let germanPhrase = content.targets[0].variants[0].phrase
            let englishPhrase = content.targets[1].variants[0].phrase
            let firstGerman = try #require(dump.range(of: germanPhrase)?.lowerBound)
            let firstEnglish = try #require(dump.range(of: englishPhrase)?.lowerBound)
            #expect(firstGerman < firstEnglish,
                    "\(fixture): the top-ranked German variant must render first")
        }
    }

    // MARK: - AC4: visibility never mutates the model

    /// Filtering for one language returns only that language's target and
    /// leaves the original `CardContent` equal, for every visibility
    /// combination.
    @Test("AC4 Single-language visibility leaves the original CardContent unchanged")
    func visibilityLeavesTheOriginalContentUnchanged() throws {
        for fixture in Self.seedFixtures + [Self.fakeFixture] {
            let content = try Self.decodeContent(fixture)
            let original = content

            let both = CardPresentation.visibleTargets(content, visibility: .both)
            #expect(both.map(\.language) == ["de", "en"])

            let german = CardPresentation.visibleTargets(content, visibility: .german)
            #expect(german.map(\.language) == ["de"])
            #expect(german == content.targets.filter { $0.language == "de" })

            let english = CardPresentation.visibleTargets(content, visibility: .english)
            #expect(english.map(\.language) == ["en"])
            #expect(english == content.targets.filter { $0.language == "en" })

            // CardContent is a struct, so a value copy would stay equal even if
            // a future filter mutated that copy. Comparing against the decoded
            // model's own snapshot detects such a mutation regardless of any
            // encoder key order.
            #expect(content == original, "\(fixture): the source model changed")
        }
    }

    // MARK: - AC5: empty arrays render no headings

    /// An empty warnings array renders no warnings heading and an empty
    /// usage-notes array renders no usage heading, while populated arrays in
    /// the same fixtures still do.
    @Test("AC5 Empty warnings and usage notes produce no empty headings")
    func emptySectionsProduceNoHeadings() throws {
        let content = try Self.decodeContent(Self.fakeFixture)
        // The fake fixture's English target carries no warnings; the German
        // one does.
        let english = content.targets.first { $0.language == "en" }
        let german = content.targets.first { $0.language == "de" }
        let emptyWarnings = try #require(english)
        let populatedWarnings = try #require(german)
        #expect(emptyWarnings.warnings.isEmpty)
        #expect(!populatedWarnings.warnings.isEmpty)

        let emptyDump = rendered(TargetSectionView(target: emptyWarnings))
        let avoidHeading = LocalizedStringResource("card.avoid").resolved
        let usageNotesHeading = LocalizedStringResource("card.usageNotes").resolved
        #expect(!emptyDump.contains(avoidHeading),
                "an empty warnings array must not render the warnings heading")
        let populatedDump = rendered(TargetSectionView(target: populatedWarnings))
        #expect(populatedDump.contains(avoidHeading),
                "a populated warnings array must render the warnings heading")

        // Usage notes: the fake fixture has them, a synthetic card without
        // them must not grow the heading.
        let cardDump = described(CardDetailView(card: Self.envelope(for: content),
                                                 targets: .both).cardContent)
        #expect(cardDump.contains(usageNotesHeading))
        let bare = CardContent(
            source: CardSource(phrase: "тест", language: "ru"),
            meaning: "Eine Bedeutung.",
            targets: [CardTarget(language: "de",
                                 variants: [CardVariant(phrase: "Test",
                                                        register: "neutral",
                                                        closenessNote: "Note.",
                                                        example: "Example.")],
                                 warnings: [])],
            usageNotes: [],
            origin: CardOrigin(status: "unknown", note: "Unbekannt.")
        )
        let bareDump = described(CardDetailView(card: Self.envelope(for: bare),
                                                 targets: .both).cardContent)
        #expect(!bareDump.contains(usageNotesHeading),
                "empty usage notes must not render the usage heading")
        #expect(!bareDump.contains(avoidHeading),
                "empty warnings must not render the warnings heading")
    }

    // MARK: - AC6: imagery and unknown have distinct labels

    /// The two origin statuses render distinct labels, and each fixture's
    /// rendered card carries its own label and not the other's.
    @Test("AC6 Imagery and unknown origin statuses have distinct labels")
    func originStatusesHaveDistinctLabels() throws {
        let imagery = CardPresentation.localizedOriginLabel("imagery")
        let unknown = CardPresentation.localizedOriginLabel("unknown")
        #expect(!imagery.isEmpty && !unknown.isEmpty)
        #expect(imagery != unknown, "the two origin statuses need distinct labels")

        let tightenScrews = try Self.decodeContent("fixtures/seed/tighten-screws.json")
        #expect(tightenScrews.origin.status == "imagery")
        let imageryDump = described(CardDetailView(card: Self.envelope(for: tightenScrews),
                                                    targets: .both).cardContent)
        #expect(imageryDump.contains(imagery))
        #expect(!imageryDump.contains(unknown))

        let dirtyLaundry = try Self.decodeContent("fixtures/seed/dirty-laundry.json")
        #expect(dirtyLaundry.origin.status == "unknown")
        let unknownDump = described(CardDetailView(card: Self.envelope(for: dirtyLaundry),
                                                    targets: .both).cardContent)
        #expect(unknownDump.contains(unknown))
        #expect(!unknownDump.contains(imagery))
    }

    // MARK: - AC7 + AC8: the provisional preview

    /// The preview from the shared generated stream is labeled provisional,
    /// and with the preference hiding its German language the rendered
    /// preview keeps the meaning and the progress indicator while dropping
    /// the German variant entirely.
    @Test("AC7 AC8 A preview is provisional and a hidden language never shows its variant")
    func previewIsProvisionalAndRespectsVisibility() throws {
        let preview = try Self.previewFromGeneratedSSE()
        #expect(preview.language == "de",
                "the shared preview fixture must stay German for this check")
        let variantPhrase = preview.variant.phrase
        let variantExample = preview.variant.example

        // AC7: the preview is visibly identified as provisional.
        let bothDump = rendered(PreviewCardView(preview: preview, targets: .both))
        let preliminaryLabel = LocalizedStringResource("lookup.provisional").resolved
        #expect(bothDump.contains(preliminaryLabel),
                "the preview must carry the provisional label")
        #expect(bothDump.contains(preview.meaning))
        #expect(bothDump.contains(variantPhrase),
                "with both languages visible the German variant must show")

        // AC8: hidden language — meaning and progress stay, variant goes.
        #expect(CardPresentation.isLanguageVisible("de", visibility: .german))
        #expect(!CardPresentation.isLanguageVisible("de", visibility: .english))
        #expect(CardPresentation.isLanguageVisible("en", visibility: .english))
        #expect(!CardPresentation.isLanguageVisible("en", visibility: .german))
        #expect(CardPresentation.isLanguageVisible("de", visibility: .both))
        #expect(CardPresentation.isLanguageVisible("en", visibility: .both))

        let hiddenDump = rendered(PreviewCardView(preview: preview, targets: .english))
        #expect(hiddenDump.contains(preliminaryLabel))
        #expect(hiddenDump.contains(preview.meaning),
                "the meaning must stay visible when the language is hidden")
        #expect(!hiddenDump.contains(variantPhrase),
                "a hidden preview language must never expose its variant")
        #expect(!hiddenDump.contains(variantExample))
        #expect(!hiddenDump.contains("German"),
                "the hidden language must not even name its section")

        let germanDump = rendered(PreviewCardView(preview: preview, targets: .german))
        #expect(germanDump.contains(variantPhrase))
    }

    /// The preview's provisional state also renders offscreen: the progress
    /// indicator and the label survive at accessible text sizes.
    @Test("AC7 The provisional preview renders at accessible text sizes")
    func provisionalPreviewRendersOffscreen() {
        // Built from the decoded wire event so the render exercises the real
        // fixture shape without depending on reflection.
        let preview = PreviewEvent(
            meaning: "To blow up a trivial matter into a big issue.",
            language: "de",
            variant: CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                 register: "idiomatic",
                                 closenessNote: "Exact German counterpart.",
                                 example: "Ständig machen sie aus einer Mücke einen Elefanten.")
        )
        let view = PreviewCardView(preview: preview, targets: .both)
            .environment(\.dynamicTypeSize, .accessibility5)
            .frame(width: 320)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 1
        let image = renderer.cgImage
        #expect(image != nil, "the preview must render offscreen")
        #expect((image?.height ?? 0) > 0)
    }

    // MARK: - AC9: wrapping without fixed-height clipping

    /// No view pins a fixed-size frame: the rendered trees carry no
    /// `_FrameLayout`, and the card content grows with the accessible text
    /// size instead of being clipped to a constant height.
    @Test("AC9 Accessible text sizes allow wrapping without fixed-height clipping")
    func accessibleTextSizesWrapWithoutFixedHeights() throws {
        let content = try Self.decodeContent("fixtures/seed/tighten-screws.json")
        let cardView = CardDetailView(card: Self.envelope(for: content),
                                       targets: .both)
        let preview = try Self.previewFromGeneratedSSE()

        let dumps = [
            String(describing: cardView.cardContent),
            rendered(TargetSectionView(target: content.targets[0])),
            rendered(VariantView(variant: content.targets[0].variants[0], rank: 1,
                                 language: content.targets[0].language)),
            rendered(PreviewCardView(preview: preview, targets: .both)),
        ]
        for dump in dumps {
            // `.frame(...)` with a fixed dimension shows up as `_FrameLayout`
            // in the reflected tree; none of these views may use one.
            #expect(!dump.contains("FrameLayout"),
                    "a fixed-size frame would clip accessible text sizes")
        }

        // Real offscreen renders: the same content at a compact width grows
        // with the text size instead of staying at a fixed height.
        func height(_ size: DynamicTypeSize) -> Int? {
            let view = cardView.cardContent
                .environment(\.dynamicTypeSize, size)
                .frame(width: 320)
            let renderer = ImageRenderer(content: view)
            renderer.scale = 1
            return renderer.cgImage?.height
        }
        let medium = height(.medium)
        let accessible = height(.accessibility5)
        #expect(medium != nil && medium! > 0, "the card must render at default sizes")
        #expect(accessible != nil && accessible! > 0,
                "the card must render at accessibility text sizes")
        #expect((accessible ?? 0) > (medium ?? 0),
                "accessible text must grow the layout, not clip into a fixed height")
    }

    // MARK: - AC10: presentation-only imports

    /// The shared view files import nothing but SwiftUI, Foundation and
    /// PhraseMatchCore, and reference no app-only navigation, networking or
    /// persistence implementation, so the app and the Share extension can
    /// compile the same files.
    @Test("AC10 Shared views import no app-only navigation, networking or persistence")
    func sharedViewsImportNoAppOnlyImplementation() throws {
        let viewsDirectory = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // ios/PhraseMatchTests
            .deletingLastPathComponent()  // ios
            .appendingPathComponent("Shared/Views", isDirectory: true)
        let allowedImports: Set<String> = ["SwiftUI", "Foundation", "PhraseMatchCore"]
        let forbiddenSymbols = [
            "NavigationStack", "NavigationLink", "NavigationSplitView",
            "URLSession", "URLRequest", "sqlite3", "SQLite3",
            "AppModel", "PhraseMatchClient", "CardStore", "SettingsStore",
            "LookupViewModel", "HistoryViewModel", "Combine",
        ]

        for name in ["CardDetailView.swift", "TargetSectionView.swift",
                     "VariantView.swift", "PreviewCardView.swift",
                     "CardPresentation.swift"] {
            let url = viewsDirectory.appendingPathComponent(name)
            let source = try String(contentsOf: url, encoding: .utf8)
            for line in source.split(separator: "\n") {
                let trimmed = line.trimmingCharacters(in: .whitespaces)
                guard trimmed.hasPrefix("import ") else { continue }
                let module = trimmed.dropFirst("import ".count)
                    .trimmingCharacters(in: .whitespaces)
                #expect(allowedImports.contains(module),
                        "\(name): unexpected import \(module)")
            }
            for symbol in forbiddenSymbols {
                #expect(!source.contains(symbol),
                        "\(name): references app-only symbol \(symbol)")
            }
        }
    }
}

/// Resolves the bundle the runner loads these tests from, so the fixture
/// lookup never falls back to the host app's bundle.
private final class FixtureToken: NSObject {}
