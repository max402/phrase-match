import Foundation
import PhraseMatchCore

/// The app's user-facing wording, resolved from the shared string catalog
/// (GH-71).
///
/// Every application-owned visible string lives in
/// `Shared/Resources/Localizable.xcstrings` — one catalog compiled into both
/// the app and the Share extension — with an English development-language
/// value and a complete Russian translation. The views compose `Text` from
/// these resources resolved in the device's current language, so following
/// the system UI language is the catalog's job and no view carries a second
/// wording of its own.
///
/// Card content — phrases, meanings, examples, registers, closeness notes,
/// usage notes, origin notes and the writer's own drafts — never enters the
/// catalog: it travels as a verbatim interpolation argument or as itself, so
/// a language change re-labels the screen without touching a single stored
/// character (AC7). Accessibility identifiers stay literal strings in the
/// views, independent of any catalog (AC10).
///
/// Two rules govern what reaches a screen from a failure:
///
/// - A code is mapped to a *stable catalog key*, never used as one. The
///   backend's own code and prose stay out of the sentence: an unknown code
///   resolves the generic localized fallback, and provider prose is never
///   shown raw (AC5).
/// - Only the local `CardContentValidator`'s own finite message templates
///   are recognized here. The adapter matches those forms and nothing else;
///   any other message — a backend `400` envelope's prose, a future
///   validator string — resolves the generic localized validation fallback.
///   No backend message text is parsed to decide behaviour (AC6).
extension LocalizedStringResource {
    /// The text this resource names, resolved now against the main bundle in
    /// the device's current language.
    ///
    /// Views compose `Text` from this resolved string so the rendered surface
    /// — and the reflection the view tests read — carries the wording the
    /// writer sees, in whichever language the device is set to.
    var resolved: String {
        String(localized: self)
    }
}

/// The catalog keys behind the failures the screens can show.
///
/// `MobileFailure` is the lookup surface's decision (see its type
/// documentation); `LocalizedFailure` is the wording half: an exhaustive
/// switch that maps every case to a stable catalog key, with the backend's
/// documented generation codes mapped one by one and everything else — a
/// code from a newer backend, an HTTP body's code, the device's own
/// history and editor failures — landing on a key that names the situation
/// rather than the token. The raw code and the provider's prose never become
/// a localization key and never reach the screen as visible text.
enum LocalizedFailure {
    /// The localized message for a lookup-surface failure.
    static func message(for failure: MobileFailure) -> LocalizedStringResource {
        message(for: failure, locale: .current)
    }

    /// The same mapping resolved for one explicit language.
    static func message(for failure: MobileFailure, locale: Locale)
        -> LocalizedStringResource {
        switch failure {
        case .invalidInput:
            LocalizedStringResource("failure.invalidInput", locale: locale)
        case .notConfigured:
            LocalizedStringResource("failure.notConfigured", locale: locale)
        case .offline:
            LocalizedStringResource("lookup.offline", locale: locale)
        case .unreachable:
            LocalizedStringResource("failure.unreachable", locale: locale)
        case .timeout:
            LocalizedStringResource("failure.timeout", locale: locale)
        case .interrupted:
            LocalizedStringResource("failure.interrupted", locale: locale)
        case .invalidResponse:
            LocalizedStringResource("failure.invalidResponse", locale: locale)
        case .storage:
            LocalizedStringResource("failure.storage", locale: locale)
        case let .generation(code, _):
            serverCodeMessage(code, locale: locale)
        }
    }

    /// The localized message for the history and editor failure surfaces,
    /// which carry the shared client's `LookupFailure` envelope rather than
    /// the lookup screen's `MobileFailure`.
    ///
    /// The client-classified codes take the same keys the `MobileFailure`
    /// mapping gives them; the device's own history and save failures have
    /// keys of their own because their advice differs from the lookup
    /// surface's; a backend code takes its documented key or the generic
    /// fallback. The envelope's `message` — provider prose on a backend
    /// failure — is never shown: the code decides the wording, exactly as on
    /// the lookup surface.
    static func message(for failure: LookupFailure) -> LocalizedStringResource {
        message(for: failure, locale: .current)
    }

    /// The same mapping resolved for one explicit language.
    static func message(for failure: LookupFailure, locale: Locale)
        -> LocalizedStringResource {
        switch failure.code {
        case "invalid_request":
            LocalizedStringResource("failure.invalidInput", locale: locale)
        case "not_configured":
            LocalizedStringResource("failure.notConfigured", locale: locale)
        case "offline":
            LocalizedStringResource("lookup.offline", locale: locale)
        case "unreachable", "transport":
            LocalizedStringResource("failure.unreachable", locale: locale)
        case "timeout":
            LocalizedStringResource("failure.timeout", locale: locale)
        case "interrupted":
            LocalizedStringResource("failure.interrupted", locale: locale)
        case "malformed_event", "invalid_response":
            LocalizedStringResource("failure.invalidResponse", locale: locale)
        case "storage":
            LocalizedStringResource("failure.history.storage", locale: locale)
        case "not_cached":
            LocalizedStringResource("failure.history.notCached", locale: locale)
        case "save_failed":
            LocalizedStringResource("failure.editor.saveFailed", locale: locale)
        case "http_error":
            LocalizedStringResource("failure.editor.httpError", locale: locale)
        case "payload_too_large":
            // The key names the situation; the limit itself stays in the
            // catalog's wording (the core's byte cap is internal to
            // PhraseMatchCore, and its own envelope message already carries
            // the number for the log).
            LocalizedStringResource("failure.editor.payloadTooLarge", locale: locale)
        default:
            serverCodeMessage(failure.code, locale: locale)
        }
    }

    /// The backend's documented generation codes, one key each; every other
    /// code — from a newer backend or an HTTP body — resolves the generic
    /// localized fallback (AC5).
    private static func serverCodeMessage(_ code: String, locale: Locale)
        -> LocalizedStringResource {
        switch code {
        case "unsupported_phrase":
            LocalizedStringResource("failure.server.unsupportedPhrase", locale: locale)
        case "invalid_provider_output":
            LocalizedStringResource("failure.server.invalidProviderOutput", locale: locale)
        case "provider_timeout":
            LocalizedStringResource("failure.server.providerTimeout", locale: locale)
        case "lookup_in_progress":
            LocalizedStringResource("failure.server.lookupInProgress", locale: locale)
        case "busy":
            LocalizedStringResource("failure.server.busy", locale: locale)
        case "provider_unavailable":
            LocalizedStringResource("failure.server.providerUnavailable", locale: locale)
        case "storage_failure":
            LocalizedStringResource("failure.server.storageFailure", locale: locale)
        default:
            LocalizedStringResource("failure.generation.unknown", locale: locale)
        }
    }
}

extension CardPresentation {
    /// The target language's section name as catalog-backed text (GH-71):
    /// the two contract languages have their own keys, and any other code is
    /// shown as it arrived, verbatim — the same rule `languageName` follows,
    /// with the label localized.
    static func localizedLanguageName(_ language: String) -> String {
        switch language {
        case germanLanguage:
            return LocalizedStringResource("card.language.de").resolved
        case englishLanguage:
            return LocalizedStringResource("card.language.en").resolved
        default:
            return language
        }
    }

    /// The origin status label as catalog-backed text (GH-71): the two
    /// statuses the contract defines have their own keys, and any other
    /// status is shown as it arrived — the same rule `originLabel` follows,
    /// with the label localized.
    static func localizedOriginLabel(_ status: String) -> String {
        switch status {
        case "imagery":
            return LocalizedStringResource("card.origin.imagery").resolved
        case "unknown":
            return LocalizedStringResource("card.origin.unknown").resolved
        default:
            return status
        }
    }
}

/// The iOS validation-message adapter for the local validator's output
/// (GH-71, T-014).
///
/// `CardContentValidator.validate` produces a finite set of English message
/// templates: whole messages for the structural rules, and one of three rule
/// suffixes — *is required.*, *must be at most N characters.*, *must not
/// contain control characters.* — appended to a field name built from a
/// fixed vocabulary, including numbered fields ("German variant 2 register",
/// "Usage note 3") and the same rule repeated across fields. This adapter
/// recognizes exactly those forms and composes the localized equivalent:
/// a rule key plus a field-name key, interpolated so the number and the
/// field travel as arguments and the catalog owns the wording of every
/// language. In English the composition reproduces the validator's own
/// sentence character for character.
///
/// Nothing else is recognized. A message the adapter does not know — a
/// backend `400 invalid_request` envelope's prose reported through `runSave`,
/// a duplicate-phrase verdict, a future validator string — resolves the
/// generic localized validation fallback. The adapter never parses backend
/// message text to decide behaviour: it maps messages to wording, and the
/// editor's behaviour stays the coordinator's and the view model's.
extension CardContentValidator {
    /// The localized equivalent of one local validation message.
    static func validationMessage(for localValidationError: String)
        -> LocalizedStringResource {
        validationMessage(for: localValidationError, locale: .current)
    }

    /// The same mapping composed for one explicit language.
    static func validationMessage(for localValidationError: String, locale: Locale)
        -> LocalizedStringResource {
        // The structural rules: whole messages, each its own key.
        switch localValidationError {
        case "The source phrase cannot be edited.":
            return LocalizedStringResource("validation.source.phrase", locale: locale)
        case "The source language cannot be edited.":
            return LocalizedStringResource("validation.source.language", locale: locale)
        case "Targets must be German then English, unchanged.":
            return LocalizedStringResource("validation.targets.order", locale: locale)
        case "There must be at most 4 usage notes.":
            return LocalizedStringResource("validation.usageNotes.max", locale: locale)
        case "Origin status must be imagery or unknown.":
            return LocalizedStringResource("validation.origin.status", locale: locale)
        case "German must have between 1 and 3 variants.":
            return LocalizedStringResource("validation.variants.count.de", locale: locale)
        case "English must have between 1 and 3 variants.":
            return LocalizedStringResource("validation.variants.count.en", locale: locale)
        case "German must have at most 3 warnings.":
            return LocalizedStringResource("validation.warnings.max.de", locale: locale)
        case "English must have at most 3 warnings.":
            return LocalizedStringResource("validation.warnings.max.en", locale: locale)
        default:
            break
        }

        // The three rule forms, each with the field name it was built from.
        let requiredSuffix = " is required."
        if localValidationError.hasSuffix(requiredSuffix) {
            let field = String(localValidationError.dropLast(requiredSuffix.count))
            if let fieldResource = fieldResource(for: field, locale: locale) {
                return LocalizedStringResource(
                    "validation.rule.required \(fieldResource)", locale: locale)
            }
            return LocalizedStringResource("validation.generic", locale: locale)
        }

        let controlSuffix = " must not contain control characters."
        if localValidationError.hasSuffix(controlSuffix) {
            let field = String(localValidationError.dropLast(controlSuffix.count))
            if let fieldResource = fieldResource(for: field, locale: locale) {
                return LocalizedStringResource(
                    "validation.rule.controlCharacters \(fieldResource)", locale: locale)
            }
            return LocalizedStringResource("validation.generic", locale: locale)
        }

        let lengthPrefix = " must be at most "
        let lengthSuffix = " characters."
        if localValidationError.hasSuffix(lengthSuffix),
           let marker = localValidationError.range(of: lengthPrefix),
           marker.upperBound < localValidationError.index(
               localValidationError.endIndex, offsetBy: -lengthSuffix.count) {
            let field = String(localValidationError[localValidationError.startIndex
                ..< marker.lowerBound])
            let numberText = String(localValidationError[marker.upperBound
                ..< localValidationError.index(
                    localValidationError.endIndex, offsetBy: -lengthSuffix.count)])
            if let maxLength = Int(numberText),
               let fieldResource = fieldResource(for: field, locale: locale) {
                return LocalizedStringResource(
                    "validation.rule.tooLong \(fieldResource) \(maxLength)", locale: locale)
            }
        }

        // Anything else — backend prose, a future template — is generic.
        return LocalizedStringResource("validation.generic", locale: locale)
    }

    /// One of the validator's field names as a catalog-backed resource, or
    /// nil when the name is not one of the known local forms.
    private static func fieldResource(for field: String, locale: Locale)
        -> LocalizedStringResource? {
        switch field {
        case "Source phrase":
            return LocalizedStringResource("validation.field.sourcePhrase", locale: locale)
        case "Meaning":
            return LocalizedStringResource("validation.field.meaning", locale: locale)
        case "Origin note":
            return LocalizedStringResource("validation.field.originNote", locale: locale)
        default:
            break
        }

        if field.hasPrefix("Usage note "),
           let index = Int(field.dropFirst("Usage note ".count)) {
            return LocalizedStringResource("validation.field.usageNote \(index)",
                                           locale: locale)
        }

        // The two languages the validator names its numbered fields by. Each
        // language resource is built from a literal key: a catalog key is a
        // literal, never a runtime string.
        let numberedLanguages: [(prefix: String, resource: LocalizedStringResource)] = [
            ("German ", LocalizedStringResource("validation.language.de", locale: locale)),
            ("English ", LocalizedStringResource("validation.language.en", locale: locale)),
        ]
        for language in numberedLanguages where field.hasPrefix(language.prefix) {
            let rest = String(field.dropFirst(language.prefix.count))
            if rest.hasPrefix("variant "),
               let (index, kind) = splitNumber(rest.dropFirst("variant ".count)),
               let kindResource = variantKindResource(kind, locale: locale) {
                return LocalizedStringResource(
                    "validation.field.variant \(index) \(language.resource) \(kindResource)",
                    locale: locale)
            }
            if rest.hasPrefix("warning "),
               let (index, kind) = splitNumber(rest.dropFirst("warning ".count)),
               let kindResource = warningKindResource(kind, locale: locale) {
                return LocalizedStringResource(
                    "validation.field.warning \(index) \(language.resource) \(kindResource)",
                    locale: locale)
            }
        }
        return nil
    }

    /// Splits "2 register" into its number and the field kind that follows.
    private static func splitNumber(_ text: Substring) -> (Int, Substring)? {
        guard let space = text.firstIndex(of: " ") else { return nil }
        guard let number = Int(text[text.startIndex..<space]) else { return nil }
        return (number, text[text.index(after: space)...])
    }

    /// The field kinds a numbered *variant* carries.
    private static func variantKindResource(_ kind: Substring, locale: Locale)
        -> LocalizedStringResource? {
        switch kind {
        case "phrase":
            return LocalizedStringResource("validation.field.phrase", locale: locale)
        case "register":
            return LocalizedStringResource("validation.field.register", locale: locale)
        case "closeness note":
            return LocalizedStringResource("validation.field.closenessNote", locale: locale)
        case "example":
            return LocalizedStringResource("validation.field.example", locale: locale)
        default:
            return nil
        }
    }

    /// The field kinds a numbered *warning* carries.
    private static func warningKindResource(_ kind: Substring, locale: Locale)
        -> LocalizedStringResource? {
        switch kind {
        case "phrase":
            return LocalizedStringResource("validation.field.phrase", locale: locale)
        case "note":
            return LocalizedStringResource("validation.field.note", locale: locale)
        default:
            return nil
        }
    }
}