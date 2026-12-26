package app.phrasematch.provider

import app.phrasematch.knowledge.EMBEDDING_DIMENSION
import app.phrasematch.knowledge.EmbeddingVector
import java.security.MessageDigest
import org.springframework.stereotype.Component

/**
 * #167: one embedding request — the text to embed. The owner's Default A for
 * #167 permits exactly one input to reach the adapter: the **normalized
 * expression text** ([app.phrasematch.domain.PhraseNormalization.normalize]'s
 * output). Glosses, display forms, user input beyond the expression, and
 * anything else stay behind the caller; [EmbeddingRequest] carries the
 * normalized form and nothing else.
 */
data class EmbeddingRequest(
    val normalizedText: String,
) {
    init {
        require(normalizedText.isNotBlank()) { "an embedding request's normalized text is blank" }
    }
}

/**
 * The outcome of one embedding call: the versioned vector the adapter
 * produced. The vector carries the adapter's own model identifier, so the
 * caller never has to know which model answered — the stored rows and later
 * queries are matched on that version, never on trust.
 */
data class EmbeddingResult(
    val vector: EmbeddingVector,
)

/**
 * The embedding port (#167): normalized expression text in, its versioned
 * vector out. This is the seam candidate retrieval's query side arrives
 * through; provider-specific formats, models and credentials stay inside an
 * adapter — nothing below this interface mentions a model SDK, a URL, or an
 * API key, the same rule [KnowledgeGenerationProvider] states for generation.
 *
 * [embed] is a blocking call on the caller's thread, like the other provider
 * ports. An exact stored hit never reaches it (#167 Default A: an exact
 * stored hit skips embeddings) — it is consulted only when the stored
 * directed assertions cannot answer and a vector query must be built.
 */
interface EmbeddingProvider {
    fun embed(request: EmbeddingRequest): EmbeddingResult
}

/**
 * #167's approved development adapter — the deterministic, network-free
 * fixture the owner's Default A selects ("a deterministic fixture adapter
 * for development; dimension 384; model ID `fixture-384`"), registered by
 * default so retrieval works without a model, key, or network.
 *
 * The vector is deterministic by construction: every component is derived
 * from a SHA-256 digest of the model identifier, the normalized text, and
 * the component index, mapped into [-1, 1]. SHA-256 is specified, so the
 * same request gets the same vector on every JVM, every run, and every
 * machine — which is what makes the retrieval fixture's pinned order
 * decidable, the same property [FixtureKnowledgeGenerationProvider]'s
 * replay has for generation.
 *
 * Two different texts produce effectively unrelated vectors (each component
 * is an independent digest), so the fixture is honest about what it is: a
 * stand-in for the adapter's shape, not for a model's semantics. The model
 * identifier it stamps on every vector is [FIXTURE_MODEL_ID]; a row stored
 * under any other version is incompatible with a query from this adapter.
 */
@Component
class FixtureEmbeddingProvider : EmbeddingProvider {

    override fun embed(request: EmbeddingRequest): EmbeddingResult =
        EmbeddingResult(EmbeddingVector(FIXTURE_MODEL_ID, vectorFor(FIXTURE_MODEL_ID, request.normalizedText)))

    companion object {

        /** The model identifier #167's Default A approves for the development fixture. */
        const val FIXTURE_MODEL_ID: String = "fixture-384"

        /**
         * The deterministic vector: component `i` is the first four bytes of
         * `SHA-256(modelVersion, normalizedText, i)` scaled into [-1, 1].
         */
        internal fun vectorFor(modelVersion: String, normalizedText: String): List<Float> {
            val digest = MessageDigest.getInstance("SHA-256")
            return (0 until EMBEDDING_DIMENSION).map { index ->
                val bytes = digest.digest("$modelVersion|$normalizedText|$index".toByteArray(Charsets.UTF_8))
                val bits = ((bytes[0].toInt() and 0xFF) shl 24) or
                    ((bytes[1].toInt() and 0xFF) shl 16) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or
                    (bytes[3].toInt() and 0xFF)
                bits / 2147483648f
            }
        }
    }
}