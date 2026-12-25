import Foundation
import PhraseMatchCore
import SwiftUI
import Testing

@testable import PhraseMatch

/// GH-71: the app and the Share extension follow the system language, and
/// every application-owned string they can show has an English and a Russian
/// value in the shared catalog.
///
/// The tests read the bundles the built app actually carries: `Bundle.main`
/// is the host app's bundle (the unit tests run inside it), and the Share
/// extension is the `.appex` embedded in `PlugIns`. Every key is checked
/// against the compiled strings file each bundle carries for that language —
/// the same bytes the runtime resolves — in both languages, whatever
/// language the simulator happens to run in.
///
/// What these tests cannot prove is the one thing only a running device can:
/// that a phone set to Russian *displays* the Russian values. That half is
/// the system's — `String(localized:)` resolves in the device's current
/// language — and the simulator launch in both languages covers it by hand.
@MainActor
@Suite("Localization")
struct LocalizationTests {

    // MARK: - Helpers

    private static let languages = ["en", "ru"]

    /// The complete inventory of application-owned catalog keys (GH-71 AC3):
    /// every key the app or the extension can resolve, including the
    /// interpolated format keys, whose placeholders stay in the key.
    private static let requiredKeys: [String] = [
        "account.error",
        "account.notConfigured",
        "account.signIn",
        "account.signedIn",
        "account.title",
        "app.history",
        "app.settings",
        "app.title",
        "app.unconfigured.body",
        "app.unconfigured.title",
        "cached.refreshing",
        "cached.savedOnDevice",
        "cached.serverUnreachable",
        "card.avoid",
        "card.language.de",
        "card.language.en",
        "card.origin.imagery",
        "card.origin.unknown",
        "card.usageNotes",
        "common.cancel",
        "common.close",
        "common.done",
        "common.edit",
        "common.loading",
        "common.retry",
        "common.save",
        "common.saving",
        "debug.changeCard",
        "debug.releasePreview",
        "debug.releaseTerminal",
        "editor.conflict",
        "editor.conflict.detail %lld",
        "editor.conflict.detailNoReload",
        "editor.discard.confirm",
        "editor.discard.keep",
        "editor.discard.message",
        "editor.discard.title",
        "editor.field.closeness",
        "editor.field.example",
        "editor.field.note",
        "editor.field.phrase",
        "editor.field.register",
        "editor.language.readOnly %@",
        "editor.loading",
        "editor.meaning",
        "editor.openFailure.generic",
        "editor.origin.note",
        "editor.origin.status.label",
        "editor.origin.title",
        "editor.reload",
        "editor.reload.banner %lld",
        "editor.saved %lld",
        "editor.source.title",
        "editor.title",
        "editor.usage.index %lld",
        "editor.usage.title",
        "editor.validation.count %lld",
        "editor.variant.index %lld",
        "editor.warning.index %lld",
        "failure.editor.httpError",
        "failure.editor.payloadTooLarge",
        "failure.editor.saveFailed",
        "failure.generation.unknown",
        "failure.history.failed",
        "failure.history.notCached",
        "failure.history.storage",
        "failure.interrupted",
        "failure.invalidInput",
        "failure.invalidResponse",
        "failure.notConfigured",
        "failure.server.busy",
        "failure.server.invalidProviderOutput",
        "failure.server.lookupInProgress",
        "failure.server.providerTimeout",
        "failure.server.providerUnavailable",
        "failure.server.storageFailure",
        "failure.server.unsupportedPhrase",
        "failure.storage",
        "failure.timeout",
        "failure.unreachable",
        "history.card.opening",
        "history.card.title",
        "history.device",
        "history.empty",
        "history.loadMore",
        "history.scope.label",
        "history.server",
        "history.title",
        "lookup.input.placeholder",
        "lookup.offline",
        "lookup.progress",
        "lookup.provisional",
        "lookup.submit",
        "review.closeness %@",
        "review.draft.heading",
        "review.example %@",
        "review.language.readOnly %@",
        "review.meaning %@",
        "review.origin %@ %@",
        "review.persisted.heading %lld",
        "review.structureMismatch",
        "review.usage %@",
        "review.variant %lld %@ %@",
        "review.warning %@ %@",
        "settings.address.placeholder",
        "settings.backend",
        "settings.backend.help",
        "settings.error.credentialsNotAllowed",
        "settings.error.fragmentNotAllowed",
        "settings.error.hostNotAllowedByPolicy %@",
        "settings.error.invalidBaseURL %@",
        "settings.error.invalidDeadline %@ %@",
        "settings.error.invalidHost %@",
        "settings.error.invalidPort %@",
        "settings.error.queryNotAllowed",
        "settings.error.schemeNotAllowed %@",
        "settings.error.unknown %@",
        "settings.targets.both",
        "settings.targets.english",
        "settings.targets.german",
        "settings.targets.help",
        "settings.targets.label",
        "settings.targets.title",
        "settings.title",
        "share.problem.backendUnavailable.detail",
        "share.problem.backendUnavailable.headline",
        "share.problem.missingText.detail",
        "share.problem.missingText.headline",
        "share.problem.multipleItems.detail",
        "share.problem.multipleItems.headline",
        "share.problem.sharedStorageUnavailable.detail",
        "share.problem.sharedStorageUnavailable.headline",
        "share.problem.unreadableText.detail",
        "share.problem.unreadableText.headline",
        "share.problem.unsupportedAttachment.detail",
        "share.problem.unsupportedAttachment.headline",
        "validation.field.closenessNote",
        "validation.field.example",
        "validation.field.meaning",
        "validation.field.note",
        "validation.field.originNote",
        "validation.field.phrase",
        "validation.field.register",
        "validation.field.sourcePhrase",
        "validation.field.usageNote %lld",
        "validation.field.variant %lld %@ %@",
        "validation.field.warning %lld %@ %@",
        "validation.generic",
        "validation.language.de",
        "validation.language.en",
        "validation.origin.status",
        "validation.rule.controlCharacters %@",
        "validation.rule.required %@",
        "validation.rule.tooLong %@ %lld",
        "validation.source.language",
        "validation.source.phrase",
        "validation.targets.order",
        "validation.usageNotes.max",
        "validation.variants.count.de",
        "validation.variants.count.en",
        "validation.warnings.max.de",
        "validation.warnings.max.en",
        "variant.ranked %lld %@",
    ]

    /// One catalog key resolved in one language out of one bundle: the
    /// compiled strings file the bundle carries for that language, read
    /// directly. The `localizations:` bundle lookup needs iOS 18.4 and the
    /// deployment target is 17; the compiled file is the same bytes the
    /// runtime resolves, so reading it checks the catalog that ships.
    private func resolved(_ key: String, language: String, bundle: Bundle = .main) -> String {
        strings(in: bundle, language: language, table: "Localizable")[key] ?? key
    }

    /// One Info.plist key resolved in one language out of one bundle.
    private func resolvedPlist(_ key: String, language: String, bundle: Bundle) -> String {
        strings(in: bundle, language: language, table: "InfoPlist")[key] ?? key
    }

    /// One language's compiled strings table out of one bundle, or empty
    /// when the bundle carries no such language.
    private func strings(in bundle: Bundle, language: String, table: String) -> [String: String] {
        guard let lproj = bundle.path(forResource: language, ofType: "lproj") else { return [:] }
        let url = URL(fileURLWithPath: lproj).appending(path: "\(table).strings")
        guard let dict = NSDictionary(contentsOfFile: url.path) as? [String: String] else {
            return [:]
        }
        return dict
    }

    /// The Share extension the built app embeds.
    private func shareExtensionBundle() throws -> Bundle {
        let url = Bundle.main.bundleURL.appending(path: "PlugIns/PhraseMatchShare.appex")
        return try #require(Bundle(url: url),
                            "the app must embed the PhraseMatchShare extension")
    }

    /// Every `String` reachable at any depth through the view's reflected
    /// body — the same walk the view tests use, so the verbatim-content check
    /// reads the strings the views actually compose.
    private func collectedStrings(in view: some View) -> Set<String> {
        var result = Set<String>()
        var budget = 500_000
        func walk(_ value: Any, depth: Int) {
            guard budget > 0, depth < 200 else { return }
            budget -= 1
            if let string = value as? String {
                result.insert(string)
                return
            }
            for child in Mirror(reflecting: value).children {
                walk(child.value, depth: depth + 1)
            }
        }
        walk(view.body, depth: 0)
        return result
    }

    // MARK: - The seed fixture

    private static let seedFixture = "fixtures/seed/tighten-screws.json"

    private static func bundleURL(_ relative: String) throws -> URL {
        let resources = try #require(Bundle(for: FixtureToken.self).resourceURL)
        return resources.appending(path: relative)
    }

    /// The seed fixture decoded with the same wire decoder the client uses —
    /// the fixture is the original bytes, not a copy.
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

    // MARK: - AC1, AC2: the shared catalog in both targets

    /// Both targets carry the shared catalog, in English and Russian, and
    /// both bundles list Russian among their localizations — which is what
    /// makes the system-language switch reach the extension too.
    @Test("AC1 Both targets carry the shared English and Russian catalog")
    func bothTargetsCarryTheSharedCatalog() throws {
        let appex = try shareExtensionBundle()
        for (name, bundle) in [("app", Bundle.main), ("extension", appex)] {
            #expect(bundle.localizations.contains("en"), "\(name) lacks English")
            #expect(bundle.localizations.contains("ru"), "\(name) lacks Russian")
            #expect(resolved("lookup.submit", language: "en", bundle: bundle) == "Look up",
                    "\(name) resolves English in the shared catalog")
            #expect(resolved("lookup.submit", language: "ru", bundle: bundle) == "Найти",
                    "\(name) resolves Russian in the shared catalog")
        }
    }

    // MARK: - AC2: the runtime resolution path

    /// The runtime resolution path itself: a resource resolved for one
    /// language reads the host bundle's compiled catalog, whichever language
    /// the simulator happens to run in — the mechanism every view's
    /// `String(localized:)` composition rides on.
    @Test("AC2 Resolved resources follow the requested language")
    func resolvedResourcesFollowTheLanguage() {
        #expect(String(localized: LocalizedStringResource(
            "lookup.submit", locale: Locale(identifier: "ru"))) == "Найти")
        #expect(String(localized: LocalizedStringResource(
            "lookup.submit", locale: Locale(identifier: "en"))) == "Look up")
        #expect(String(localized: LocalizedStringResource(
            "history.device", locale: Locale(identifier: "ru"))) == "На этом устройстве")
    }

    // MARK: - AC3, AC9: every key, both languages, no key fallback

    /// Every application-owned key resolves to a non-empty value in both
    /// languages, and no key ever resolves to itself — the visible fallback
    /// AC9 forbids. A key missing from either language fails here.
    @Test("AC3 Every key has an English and a Russian value; AC9 no key is its own fallback")
    func everyKeyResolvesInBothLanguages() {
        for key in Self.requiredKeys {
            for language in Self.languages {
                let value = resolved(key, language: language)
                #expect(!value.isEmpty, "\(key) resolves empty in \(language)")
                #expect(value != key, "\(key) falls back to its key in \(language)")
            }
        }
    }

    // MARK: - The ticket's pinned keys

    /// The wording the ticket pins, key by key, in both languages.
    @Test("The ticket's pinned keys resolve to their specified wording")
    func pinnedInterfaceKeys() {
        let pinned: [(key: String, english: String, russian: String)] = [
            ("lookup.submit", "Look up", "Найти"),
            ("lookup.provisional", "Preliminary result", "Предварительный результат"),
            ("lookup.offline", "No network connection", "Нет подключения к сети"),
            ("history.device", "On this device", "На этом устройстве"),
            ("editor.reload", "Reload current card", "Загрузить текущую версию"),
            ("editor.conflict", "This card has changed", "Карточка была изменена"),
            ("settings.backend", "Backend address", "Адрес сервера"),
        ]
        for entry in pinned {
            #expect(resolved(entry.key, language: "en") == entry.english,
                    "\(entry.key) English wording drifted")
            #expect(resolved(entry.key, language: "ru") == entry.russian,
                    "\(entry.key) Russian wording drifted")
        }
    }

    // MARK: - AC4, AC5: failures

    /// Every `MobileFailure` case — including each documented server code and
    /// a code from a newer backend — resolves to a localized message in both
    /// languages, and the pinned offline wording is the ticket's.
    @Test("AC4 Every MobileFailure case resolves to a localized message")
    func everyFailureCaseResolvesToALocalizedMessage() {
        let failures: [MobileFailure] = [
            .invalidInput,
            .notConfigured,
            .offline,
            .unreachable,
            .timeout,
            .interrupted,
            .invalidResponse,
            .storage,
            .generation(code: "unsupported_phrase", retryable: false),
            .generation(code: "invalid_provider_output", retryable: false),
            .generation(code: "provider_timeout", retryable: true),
            .generation(code: "lookup_in_progress", retryable: false),
            .generation(code: "busy", retryable: true),
            .generation(code: "provider_unavailable", retryable: true),
            .generation(code: "storage_failure", retryable: true),
            .generation(code: "a_code_from_a_newer_backend", retryable: true),
        ]
        for failure in failures {
            let resource = LocalizedFailure.message(for: failure)
            for language in Self.languages {
                let value = resolved(resource.key, language: language)
                #expect(!value.isEmpty, "\(failure) resolves empty in \(language)")
                #expect(value != resource.key,
                        "\(failure) falls back to its key in \(language)")
            }
        }
        #expect(LocalizedFailure.message(for: .offline).key == "lookup.offline")
        #expect(resolved("lookup.offline", language: "ru") == "Нет подключения к сети")
    }

    /// AC5: an unknown backend code — on the lookup surface or on the history
    /// and editor surfaces that carry the client envelope — resolves the
    /// generic localized message. The provider's prose never becomes a key
    /// and never reaches the screen as visible text.
    @Test("AC5 Unknown backend codes resolve to the generic localized message")
    func unknownCodesResolveToTheGenericMessage() {
        let generic = LocalizedFailure.message(
            for: MobileFailure.generation(code: "quota_exhausted", retryable: true))
        #expect(generic.key == "failure.generation.unknown")
        #expect(resolved(generic.key, language: "en")
                == "The backend could not complete this lookup.")
        #expect(resolved(generic.key, language: "ru")
                == "Серверу не удалось завершить поиск.")

        let envelopeFailure = LookupFailure(code: "quota_exhausted",
                                            message: "Daily quota reached.",
                                            retryable: true)
        let mapped = LocalizedFailure.message(for: envelopeFailure)
        #expect(mapped.key == "failure.generation.unknown")
        #expect(!mapped.key.contains("quota"), "the raw code became a key")
        for language in Self.languages {
            #expect(!resolved(mapped.key, language: language).contains("Daily quota"),
                    "the provider's prose reached the screen in \(language)")
        }

        // The device's own history and editor codes keep their own keys, and
        // the offline code keeps the pinned one.
        #expect(LocalizedFailure.message(for: LookupFailure(code: "storage", message: "",
                                                            retryable: true)).key
                == "failure.history.storage")
        #expect(LocalizedFailure.message(for: LookupFailure(code: "not_cached", message: "",
                                                            retryable: true)).key
                == "failure.history.notCached")
        #expect(LocalizedFailure.message(for: LookupFailure(code: "history_failed", message: "",
                                                            retryable: true)).key
                == "failure.history.failed")
        #expect(LocalizedFailure.message(for: LookupFailure(code: "offline", message: "",
                                                            retryable: true)).key
                == "lookup.offline")
    }

    // MARK: - AC6: the validation adapter

    /// AC6: the finite T-014 validator output displays localized equivalents.
    /// In English the composition reproduces the validator's own sentence —
    /// including the ticket's numbered-field example — and in Russian it
    /// resolves the localized equivalent. Anything the adapter does not know,
    /// including a backend envelope's prose, lands on the generic localized
    /// fallback; no backend text is parsed for behaviour.
    @Test("AC6 T-014 validation errors display localized equivalents")
    func validationErrorsDisplayLocalizedEquivalents() {
        let known: [String] = [
            "Source phrase is required.",
            "Meaning is required.",
            "German variant 2 register is required.",
            "English variant 3 example is required.",
            "German warning 1 phrase is required.",
            "English warning 2 note is required.",
            "Usage note 2 is required.",
            "Origin note is required.",
            "German variant 1 phrase must be at most 160 characters.",
            "English variant 2 register must be at most 60 characters.",
            "Meaning must be at most 400 characters.",
            "Origin note must not contain control characters.",
            "The source phrase cannot be edited.",
            "The source language cannot be edited.",
            "Targets must be German then English, unchanged.",
            "There must be at most 4 usage notes.",
            "Origin status must be imagery or unknown.",
            "German must have between 1 and 3 variants.",
            "English must have at most 3 warnings.",
        ]
        for message in known {
            #expect(String(localized: CardContentValidator.validationMessage(for: message))
                    == message,
                    "the English composition drifted for \(message)")
        }

        // The ticket's example, in Russian.
        let russian = CardContentValidator.validationMessage(
            for: "German variant 2 register is required.",
            locale: Locale(identifier: "ru"))
        #expect(String(localized: russian) == "немецкий вариант 2: регистр — обязательное поле.")

        // Unknown messages — a backend envelope's prose, a duplicate verdict,
        // a future template — are the generic localized fallback, never the
        // raw text.
        let prose = "The backend rejected the draft: one phrase duplicates another."
        let unknown = CardContentValidator.validationMessage(for: prose)
        #expect(unknown.key == "validation.generic")
        #expect(String(localized: unknown) == "The backend did not accept this card. Check for duplicate phrases, then save again.")
        let unknownRussian = CardContentValidator.validationMessage(
            for: prose, locale: Locale(identifier: "ru"))
        #expect(String(localized: unknownRussian)
                == "Сервер не принял эту карточку. Проверьте, нет ли повторяющихся фраз, и сохраните снова.")
    }

    // MARK: - AC7: card content stays verbatim

    /// AC7: the seed fixture's every stored field — source, meaning, variant
    /// phrases, registers, closeness notes, examples, warnings, usage notes
    /// and the origin note — shows up verbatim in the rendered card, while
    /// the labels around it are the catalog's and differ between the two
    /// languages. The content itself is never a catalog key.
    @Test("AC7 Original card content remains verbatim in both languages")
    func cardContentRemainsVerbatim() throws {
        let content = try Self.decodeContent(Self.seedFixture)
        let card = CardDetailView(card: Self.envelope(for: content), targets: .both)
        // The describing output of the reflected tree, with the escapes
        // reflection puts inside string literals resolved back — the same
        // reading the card-presentation tests use.
        let dump = String(describing: card.cardContent)
            .replacingOccurrences(of: "\\'", with: "'")
            .replacingOccurrences(of: "\\\"", with: "\"")

        var fields: [String] = [content.source.phrase, content.meaning]
        fields.append(contentsOf: content.usageNotes)
        fields.append(content.origin.note)
        for target in content.targets {
            for variant in target.variants {
                fields.append(contentsOf: [variant.phrase, variant.register,
                                           variant.closenessNote, variant.example])
            }
            for warning in target.warnings {
                fields.append(contentsOf: [warning.phrase, warning.note])
            }
        }
        for field in fields {
            #expect(dump.contains(field),
                    "the rendered card lost the verbatim content \(field.prefix(60))")
            #expect(!Self.requiredKeys.contains(field),
                    "card content became a catalog key: \(field.prefix(60))")
        }

        // The labels around the content localize; the content does not.
        #expect(resolved("card.language.de", language: "en")
                != resolved("card.language.de", language: "ru"))
        #expect(resolved("card.origin.imagery", language: "en")
                != resolved("card.origin.imagery", language: "ru"))
    }

    // MARK: - AC8: the permission explanation

    /// AC8: the local-network permission explanation is localized in both
    /// bundles — the app's and the extension's own, because an extension
    /// reads only its own Info.plist.
    @Test("AC8 Local-network permission explanations are localized")
    func localNetworkExplanationsAreLocalized() throws {
        let appex = try shareExtensionBundle()
        for (name, bundle) in [("app", Bundle.main), ("extension", appex)] {
            let english = resolvedPlist("NSLocalNetworkUsageDescription",
                                        language: "en", bundle: bundle)
            let russian = resolvedPlist("NSLocalNetworkUsageDescription",
                                        language: "ru", bundle: bundle)
            #expect(english.contains("local network access"),
                    "\(name) lost the English explanation")
            #expect(russian.contains("локальной сети"),
                    "\(name) lost the Russian explanation")
            #expect(english != russian, "\(name) shows one wording for both languages")
        }
    }

    // MARK: - AC10: identifiers are not translations

    /// AC10: the accessibility identifiers are literal strings the views
    /// carry unchanged — they survive every language, and they are not keys
    /// the catalog could rewrite.
    @Test("AC10 Accessibility identifiers remain independent of localization")
    func identifiersRemainIndependentOfLocalization() {
        let input = PhraseInputView(phrase: .constant("")) {}
        let inputStrings = collectedStrings(in: input)
        #expect(inputStrings.contains("lookup.input"))
        #expect(inputStrings.contains("lookup.submit"))

        let failure = FailureView(failure: .timeout, onRetry: { })
        let failureStrings = collectedStrings(in: failure)
        #expect(failureStrings.contains("failure.message"))
        #expect(failureStrings.contains("lookup.retry"))
    }
}

/// Resolves the bundle the fixtures were loaded from, the way the other
/// fixture-reading tests do.
private final class FixtureToken: NSObject {}