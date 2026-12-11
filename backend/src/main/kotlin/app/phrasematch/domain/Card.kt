package app.phrasematch.domain

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import java.time.Instant
import java.util.UUID

/**
 * The wire `Card` envelope: `{id, revision, updatedAt, provenance, content}`
 * (§3) — what `GET /cards/{id}` and a successful PUT return, and what the SSE
 * `complete` event carries. A user save increments [revision] and keeps the
 * stored provenance and source; [updatedAt] is always a UTC instant, written
 * in the canonical form of [CanonicalUtc].
 */
data class Card(
    val id: UUID,
    val revision: Long,
    val updatedAt: Instant,
    val provenance: CardProvenance,
    val content: CardContent,
) {
    init {
        require(revision >= 1) { "revision must be at least 1, got $revision" }
    }
}

/**
 * Where a card's content came from (§3): curated seed data, or a provider
 * generation identified by provider, model, and prompt version. User saves
 * retain the provenance of the card they edit — this type has no third form.
 *
 * The `origin` property is the JSON discriminator, so a seed object carrying
 * provider fields, a generated one missing the model, or an unknown origin
 * label all fail to parse rather than decode into something the contract
 * never allows.
 */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "origin",
)
@JsonSubTypes(
    JsonSubTypes.Type(value = SeedProvenance::class, name = SeedProvenance.ORIGIN),
    JsonSubTypes.Type(value = GeneratedProvenance::class, name = GeneratedProvenance.ORIGIN),
)
sealed interface CardProvenance

/** Content curated by hand into the seed data. */
data object SeedProvenance : CardProvenance {
    const val ORIGIN = "seed"
}

/** Content produced by a provider run, identified so provenance stays auditable. */
data class GeneratedProvenance(
    val provider: String,
    val model: String,
    val promptVersion: String,
) : CardProvenance {
    init {
        require(provider.isNotBlank() && PhraseNormalization.codePointLength(provider) <= 120) {
            "provider must be 1-120 characters"
        }
        require(model.isNotBlank() && PhraseNormalization.codePointLength(model) <= 120) {
            "model must be 1-120 characters"
        }
        require(promptVersion.isNotBlank() && PhraseNormalization.codePointLength(promptVersion) <= 60) {
            "promptVersion must be 1-60 characters"
        }
    }

    companion object {
        const val ORIGIN = "generated"
    }
}

/** What served a `complete` event: the stored card, or fresh generation (§4). */
enum class ServedFrom(val wireValue: String) {
    @JsonProperty("stored")
    STORED("stored"),

    @JsonProperty("generated")
    GENERATED("generated"),
    ;
}
