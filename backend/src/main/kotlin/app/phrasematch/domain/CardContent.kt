package app.phrasematch.domain

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The wire spelling of the language labels the contract pins (§3-§4).
 * `@JsonProperty` on each constant fixes the spelling [DomainJson] writes, and
 * the exact-label deserializer it registers fixes the spelling it reads, so
 * only these strings ever decode — a padded `" ru "` is a wrong value, not a
 * whitespace typo to forgive, and an unknown label fails instead of slipping
 * through.
 */
enum class SourceLanguage(val wireValue: String) {
    @JsonProperty("ru")
    RU("ru"),
    ;
}

/** A card always answers both targets, in this fixed order (§3). */
enum class TargetLanguage(val wireValue: String) {
    @JsonProperty("de")
    DE("de"),

    @JsonProperty("en")
    EN("en"),
    ;
}

/** Origin treatment of the idiom imagery: acknowledged imagery, or history left unknown (§3). */
enum class OriginStatus(val wireValue: String) {
    @JsonProperty("imagery")
    IMAGERY("imagery"),

    @JsonProperty("unknown")
    UNKNOWN("unknown"),
    ;
}

/**
 * A card's whole content — the shape shared by provider final output,
 * persisted `content` JSONB, and PUT bodies (§3). Variant list position is
 * rank. Language labels are compile-time types, so a constructed value can
 * only ever carry a `ru` source and `de`/`en` targets, and documents with any
 * other label fail to parse; the fixed `de, en` *order* is not a parsing
 * matter — parsing would accept the two labels in either order — it is
 * enforced by schema validation, whose `prefixItems` pin position 0 to `de`
 * and position 1 to `en`.
 *
 * Structural JSON rules (required/unknown keys, lengths, the `de, en` array
 * shape) are pinned by the packaged schema in [CardContentSchema]; the rules
 * JSON cannot express — control characters, whitespace-only text, normalized
 * duplicates — live in [CardContentValidator]. Field names here match the
 * wire names exactly, which is what lets `CardContent` round-trip the shared
 * contract fixtures: `CardValidationTest` re-encodes each fixture and compares
 * it to the fixture as parsed JSON values, so a renamed or dropped field
 * fails the comparison.
 */
data class CardContent(
    val source: CardSource,
    val meaning: String,
    val targets: List<TargetCard>,
    val usageNotes: List<String>,
    val origin: Origin,
)

/** The phrase a card is keyed to, plus its language. Display form, not a key. */
data class CardSource(
    val phrase: String,
    val language: SourceLanguage,
)

/** One target language's ranked equivalents and its warnings (§3). */
data class TargetCard(
    val language: TargetLanguage,
    val variants: List<Variant>,
    val warnings: List<TargetWarning>,
)

/**
 * A ranked equivalent with its register, why it fits, and an example written
 * in the target language (§3).
 */
data class Variant(
    val phrase: String,
    val register: String,
    val closenessNote: String,
    val example: String,
)

/** A near-miss phrase a reader may confuse with an equivalent, and why (§3). */
data class TargetWarning(
    val phrase: String,
    val note: String,
)

/** Origin statement: its status plus the note explaining the treatment (§3). */
data class Origin(
    val status: OriginStatus,
    val note: String,
)
