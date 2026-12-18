package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.TargetLanguage
import java.time.Duration

/**
 * What the lookup layer hands a [LookupProvider] on a cache miss (§2, §5):
 * the normalized lookup context plus the monotonic deadline the adapter's
 * work must honor. [deadlineNanos] lives in the [System.nanoTime] domain —
 * monotonic within one JVM, so it never jumps with wall-clock adjustments;
 * compare it against [System.nanoTime], never across processes.
 * [ProviderRequest.of] derives it from a timeout; the lookup layer owns the
 * six-second provider budget (§6) and passes the result through unchanged.
 *
 * [targetLanguages] is the request's fixed `de, en` selection in order; the
 * fake adapter always answers both, a live adapter must answer exactly these.
 */
data class ProviderRequest(
    val key: LookupKey,
    val targetLanguages: List<TargetLanguage>,
    val deadlineNanos: Long,
) {
    companion object {
        /** A request whose deadline is [timeout] from now on the monotonic clock. */
        fun of(key: LookupKey, targetLanguages: List<TargetLanguage>, timeout: Duration): ProviderRequest =
            ProviderRequest(key, targetLanguages, System.nanoTime() + timeout.toNanos())
    }
}

/**
 * The provisional first result of a miss (§4): the adapter calls this at most
 * once, before its final result, and only when it has something genuinely
 * useful to show — a preview is the first useful content of a cold lookup
 * (§6), so an adapter must not emit one it would not stand behind.
 */
fun interface PreviewSink {
    fun onPreview(preview: LookupPreview)
}

/**
 * The typed provider failures (§4, §6). Each maps to exactly one stream
 * error code, and that mapping is a property of the failure, not of the
 * caller: `unsupported_phrase` is the non-retryable "the model cannot help
 * with this input" verdict, while timeout and unavailability are retryable
 * because the input was never judged.
 *
 * Interruption and deadline expiry are the adapter's to absorb: an adapter
 * must not throw [InterruptedException] across the port, it ends its bounded
 * wait and reports [Timeout], restoring the interrupt flag it consumed.
 */
sealed interface ProviderFailure {
    /** The §4 stream code this failure surfaces as on an open stream. */
    val streamCode: LookupStreamErrorCode

    /** The input is outside what generation can serve; no output is fabricated. */
    data object UnsupportedPhrase : ProviderFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.UNSUPPORTED_PHRASE
    }

    /** The deadline passed or the wait was interrupted before final content. */
    data object Timeout : ProviderFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.PROVIDER_TIMEOUT
    }

    /** The provider could not be reached or is not accepting work. */
    data object Unavailable : ProviderFailure {
        override val streamCode: LookupStreamErrorCode = LookupStreamErrorCode.PROVIDER_UNAVAILABLE
    }
}

/**
 * The terminal outcome of one provider call. [Generated] carries the final
 * content and the provenance that identifies the run — provider, model, and
 * prompt version — so the persisted card stays auditable (§3); the card
 * envelope itself (id, revision, updatedAt) is assembled by the lookup layer
 * at persistence time, never by the adapter. The calling layer validates the
 * content before it commits (§5 step 4); schema validity does not certify
 * linguistic accuracy (§5 step 3).
 */
sealed interface ProviderResult {
    data class Generated(val content: CardContent, val provenance: GeneratedProvenance) : ProviderResult
    data class Failed(val failure: ProviderFailure) : ProviderResult
}

/**
 * The backend-only provider port (§2): normalized request context in, an
 * optional structured preview, then final content with provenance or a typed
 * failure. Provider-specific formats, configuration, and credentials stay
 * inside an adapter — nothing below this interface may mention a model SDK,
 * a URL, or an API key.
 *
 * [generate] is a blocking call on the caller's thread; adapters honor
 * [ProviderRequest.deadlineNanos] and thread interruption, and return
 * promptly when either ends their work. An adapter may call [PreviewSink]
 * zero or one times, before returning.
 */
interface LookupProvider {
    fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult
}