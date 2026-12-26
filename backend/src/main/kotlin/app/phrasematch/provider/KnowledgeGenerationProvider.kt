package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.TargetLanguage

/**
 * GH-166: what the durable generation pipeline hands a
 * [KnowledgeGenerationProvider] on a stored miss — the job's canonical lookup
 * key and the request's target-language selection, in the submitted order.
 *
 * The key is [LookupKey]'s: `(source_language, normalized_phrase)`, the pair
 * `card_documents` is keyed on and the pair the job row carries, so the
 * provider is asked for exactly the phrase the job was admitted for. The
 * provider answer is validated back against that same key before anything is
 * committed (§5 step 4's rule), which is why the request carries it rather
 * than free text.
 */
data class KnowledgeGenerationRequest(
    val key: LookupKey,
    val targetLanguages: List<TargetLanguage>,
)

/**
 * The fixed typed failures of the knowledge-generation port (#166). Each maps
 * to exactly one stream error code, and that mapping is a property of the
 * failure, not of the caller — the same shape [ProviderFailure] gives the
 * synchronous lookup port, for the durable job path.
 *
 * The pipeline itself adds two verdicts of its own: quota exhaustion (an
 * [Unavailable] answer from the allowance, not from the model) surfaces as
 * [LookupStreamErrorCode.PROVIDER_UNAVAILABLE], and a
 * [KnowledgeGenerationResult.Generated] that fails the agreed knowledge
 * schema surfaces as [LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT], the
 * code [InvalidOutput] gives an answer the adapter could not read as card
 * content at all — an invalid answer is a typed failure of the job, never a
 * stored card.
 */
sealed interface KnowledgeGenerationFailure {

    /** The §4/§8 stream code this failure surfaces as on the job's terminal frame. */
    val streamCode: LookupStreamErrorCode

    /** The input is outside what generation can serve; no output is fabricated. */
    data object UnsupportedPhrase : KnowledgeGenerationFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.UNSUPPORTED_PHRASE
    }

    /** The deadline passed or the wait was interrupted before final content. */
    data object Timeout : KnowledgeGenerationFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.PROVIDER_TIMEOUT
    }

    /** The provider could not be reached or is not accepting work. */
    data object Unavailable : KnowledgeGenerationFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.PROVIDER_UNAVAILABLE
    }

    /** The provider answered, but the answer cannot be read as card content. */
    data object InvalidOutput : KnowledgeGenerationFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT
    }
}

/**
 * The terminal outcome of one knowledge-generation call: the generated facts
 * with the provenance that identifies the run, or one fixed typed failure
 * (#166's interface rule).
 *
 * [Generated.content] is the card content — the generated-fact schema the
 * owner approved under Default A is the card contract itself, the same schema
 * [app.phrasematch.domain.CardContentValidator.validateGeneratedContent]
 * checks and `contract/card-content.schema.json` pins. The calling pipeline
 * validates it against the job's key before anything reaches
 * [app.phrasematch.lookup.JobResultCommit]; schema validity does not certify
 * linguistic accuracy. [Generated.provenance] is the §3 generated form, so a
 * committed card stays auditable; the envelope (id, revision, updatedAt) is
 * the database's to assign, never the adapter's.
 */
sealed interface KnowledgeGenerationResult {

    /** Validated-by-no-one-yet generation: the facts and the run that produced them. */
    data class Generated(val content: CardContent, val provenance: GeneratedProvenance) : KnowledgeGenerationResult

    /** The adapter's typed verdict; nothing was fabricated. */
    data class Failed(val failure: KnowledgeGenerationFailure) : KnowledgeGenerationResult
}

/**
 * The durable-path generation port (#166), the counterpart of [LookupProvider]
 * for the job pipeline: a normalized request in, an optional structured
 * preview, then the generated facts with their provenance or one typed
 * failure. Provider-specific formats, configuration and credentials stay
 * inside an adapter — nothing below this interface may mention a model SDK, a
 * URL, or an API key.
 *
 * [generate] is a blocking call on the caller's thread. The pipeline runs it
 * *outside* any database transaction — external provider work happens outside
 * the transactions that write results (§7) — and an adapter must not assume a
 * transaction is active. [onPreview] may be called zero or one times, before
 * the final result is returned, and only with content the adapter would stand
 * behind; the pipeline validates the preview against the request's target
 * languages with the card contract's own field rules, and a preview that does
 * not hold its shape is invalid output, not a preview.
 */
interface KnowledgeGenerationProvider {
    fun generate(request: KnowledgeGenerationRequest, onPreview: (LookupPreview) -> Unit): KnowledgeGenerationResult
}