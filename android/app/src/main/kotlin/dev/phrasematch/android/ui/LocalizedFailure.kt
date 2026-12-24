package dev.phrasematch.android.ui

import androidx.annotation.StringRes
import dev.phrasematch.android.R
import dev.phrasematch.android.lookup.MobileFailure

/** The one exhaustive mapping from a [MobileFailure] to the localized resource
 *  that says it (ticket #86, GH-58/12).
 *
 *  Every [MobileFailure] variant the device classified itself has its own
 *  message. The two variants that carry the backend's own code map through
 *  [serverCodeMessage], which distinguishes the envelope codes that name a
 *  situation more specific than "answered with an error"; every remaining
 *  contract code — `storage_failure`, `invalid_request`, `forbidden_origin`,
 *  `stale_revision`, `payload_too_large`, `unsupported_media_type`,
 *  `precondition_required` — and every code this build has never seen keeps
 *  the generic wording of its variant. That fallback is a fixed localized
 *  string: the raw code, and any prose behind it, never reaches the screen,
 *  because the code is an unrestricted field off the wire and the log carries
 *  it (see [MobileFailure.logToken]).
 *
 *  Retryability is [MobileFailure.retryable]'s decision alone and stays out
 *  of this mapping; the words only name the situation. */
object LocalizedFailure {

    /** The localized resource that says why [failure] gave no answer. */
    @StringRes
    fun messageId(failure: MobileFailure): Int = when (failure) {
        is MobileFailure.InvalidInput -> R.string.failure_invalid_input
        is MobileFailure.NotConfigured -> R.string.failure_not_configured
        is MobileFailure.Offline -> R.string.lookup_offline
        is MobileFailure.Unreachable -> R.string.failure_unreachable
        is MobileFailure.Timeout -> R.string.failure_timeout
        is MobileFailure.Interrupted -> R.string.failure_interrupted
        is MobileFailure.InvalidResponse -> R.string.failure_invalid_response
        is MobileFailure.Storage -> R.string.failure_storage
        is MobileFailure.Generation -> serverCodeMessage(failure.code, R.string.failure_generation)
        is MobileFailure.Http -> serverCodeMessage(failure.code, R.string.failure_http)
    }

    /** The code-to-resource mapping for a failure with a server envelope
     *  behind it. [fallback] is the generic wording of the variant the code
     *  arrived on, and what every code outside the named list maps to. */
    @StringRes
    private fun serverCodeMessage(code: String, fallback: Int): Int = when (code) {
        "not_found" -> R.string.failure_not_found
        "busy" -> R.string.failure_busy
        "unsupported_phrase" -> R.string.failure_unsupported_phrase
        "invalid_provider_output" -> R.string.failure_invalid_provider_output
        "provider_timeout" -> R.string.failure_provider_timeout
        "provider_unavailable" -> R.string.failure_provider_unavailable
        "lookup_in_progress" -> R.string.failure_lookup_in_progress
        else -> fallback
    }
}