package app.phrasematch.knowledge

import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import java.util.UUID

/**
 * #167: the vector candidate-retrieval seam — a versioned query vector in,
 * the nearest stored senses out — plus the owner-approved policy constants
 * every implementation of it obeys.
 *
 * The owner's Default A for #167 (decision of 2026-12-20) fixes the
 * development setup this file names:
 *
 * - the agreed embedding dimension is [EMBEDDING_DIMENSION] (384), pinned
 *   structurally by V15's `vector(384)` column;
 * - the development adapter's model identifier is `fixture-384`;
 * - the distance is cosine, served as cosine **similarity** (1 minus pgvector's
 *   `<=>` cosine distance), and a candidate below [SIMILARITY_CUTOFF]
 *   similarity is not a candidate at all;
 * - one retrieval asks for at most [CANDIDATE_LIMIT] candidates.
 *
 * Retrieval is deliberately **separate from ranking**: this seam answers
 * "which stored senses are near this vector", and nothing more. Whether a
 * retrieved sense is served is [CounterpartRanker]'s business over directed
 * assertions — a near vector with no directed assertion never becomes a
 * published counterpart, and similarity alone admits no semantic edge
 * (#167's out-of-scope list).
 */

/** The agreed embedding dimension: every stored and queried vector has this many components. */
const val EMBEDDING_DIMENSION: Int = 384

/**
 * The approved minimum cosine similarity: a sense whose similarity to the
 * query vector is below this is not returned as a candidate (#167 Default A).
 */
const val SIMILARITY_CUTOFF: Double = 0.75

/** The approved maximum number of candidates one retrieval returns (#167 Default A). */
const val CANDIDATE_LIMIT: Int = 10

/**
 * The language labels candidate retrieval accepts, derived from the contract's
 * own vocabulary: the `ru` source and the `de`/`en` targets are the only
 * languages a card may carry, so a stored sense in any other language is
 * outside the approved scope and never a candidate.
 */
val APPROVED_CANDIDATE_LANGUAGES: List<String> = listOf(
    SourceLanguage.RU.wireValue,
    TargetLanguage.DE.wireValue,
    TargetLanguage.EN.wireValue,
)

/**
 * One versioned embedding vector: the model that produced it and its
 * [EMBEDDING_DIMENSION] components. The model version is part of the value —
 * a vector is only comparable with vectors of the version that wrote it —
 * and the dimension is checked here so a wrong-sized vector fails at
 * construction rather than inside the database.
 */
data class EmbeddingVector(
    val modelVersion: String,
    val values: List<Float>,
) {
    init {
        require(modelVersion.isNotBlank()) { "an embedding vector's model version is blank" }
        require(values.size == EMBEDDING_DIMENSION) {
            "an embedding vector has ${values.size} components, the agreed dimension is $EMBEDDING_DIMENSION"
        }
        require(values.all { it.isFinite() }) { "an embedding vector carries a non-finite component" }
    }
}

/**
 * One retrieved candidate: the stored sense nearest to the query vector and
 * its cosine similarity to it, at or above [SIMILARITY_CUTOFF]. This is a
 * retrieval fact, not a served counterpart — publication still comes from
 * directed assertions and their evidence.
 */
data class SenseCandidate(
    val senseId: UUID,
    val similarity: Double,
)

/**
 * The vector candidate-retrieval port (#167): a versioned query vector in,
 * the nearest compatible stored senses out, ordered by similarity descending
 * with the stable sense id as the deterministic tie-break (the #151 default's
 * ordering rule applied to retrieval).
 *
 * Implementations apply the approved scope in the query itself: only rows
 * whose stored model version equals the query's, only senses whose expression
 * carries an approved language ([APPROVED_CANDIDATE_LANGUAGES]), and only
 * senses at or above [SIMILARITY_CUTOFF] similarity. [JooqSenseCandidateSearch]
 * is the production implementation; the exact stored-hit branch of the
 * navigation flow bypasses this seam entirely — it is consulted only when
 * directed assertions cannot answer.
 */
interface SenseCandidateSearch {
    /**
     * The nearest candidates, at most [limit] of them (`1..CANDIDATE_LIMIT`).
     * Results cover all approved languages and may include the queried sense
     * itself, so a caller serving one target language needs a target-language
     * filter inside the query, before the limit is applied.
     */
    fun findCandidates(query: EmbeddingVector, limit: Int): List<SenseCandidate>
}