package app.phrasematch.provider.live

/**
 * Where one draft came from (T-018): the runtime that produced it, the model
 * name it was asked of, and the version of the prompt that shaped it — the
 * three facts a reviewer needs to judge a draft again later, and the same
 * triple the published card's provenance carries (§3).
 *
 * The values are reportable by design: they name the run, not its input. The
 * endpoint, the bearer key, and the prompt text are configuration the adapter
 * never puts into a result, so printing a [DraftProvenance] reveals the runtime
 * label and the two settings the review record is meant to keep.
 */
internal data class DraftProvenance(
    val runtime: String,
    val model: String,
    val promptVersion: String,
)

/**
 * The complete set of reasons one owner draft attempt can end without a draft
 * (T-018). A code is the *whole* failure report: every name here is safe to log
 * and to show the owner, because the reason a draft failed is decided from
 * things that are already public — the request's own validity, the lock's
 * answer, the HTTP status, the byte caps, the clock, and the decoder's verdict —
 * and never from the response body, the endpoint, the bearer key, or the prompt.
 *
 * The split matters downstream, so the codes stay distinct rather than collapsing
 * into "unavailable": [BUSY] means the owner has another draft in flight,
 * [RATE_LIMITED] means the runtime refused this attempt, [TIMEOUT] means the
 * attempt spent its ten-minute budget, [INTERRUPTED] means the caller stopped
 * it, and [UNAVAILABLE] means nothing answered as a live endpoint.
 */
internal enum class DraftFailureCode {
    /** The submitted lookup request is outside what `POST /lookups` accepts. */
    INVALID_INPUT,

    /** Another draft holds the owner's attempt lock. */
    BUSY,

    /** The encoded request body would pass 65,536 UTF-8 bytes. */
    REQUEST_TOO_LARGE,

    /** The response body passed 1,048,576 bytes, so it was never buffered whole. */
    RESPONSE_TOO_LARGE,

    /** The attempt spent its elapsed budget before a validated draft could be published. */
    TIMEOUT,

    /** The calling thread was interrupted; its interrupt flag is set on return. */
    INTERRUPTED,

    /** The run hit its completion-token ceiling, so the answer was truncated. */
    OUTPUT_LIMIT,

    /** The endpoint answered 429: it refused the attempt rather than serving it. */
    RATE_LIMITED,

    /** The model's clean "this is not a set phrase" verdict. */
    UNSUPPORTED_PHRASE,

    /** The response could not become a draft: malformed, truncated, or refused. */
    INVALID_OUTPUT,

    /** The endpoint was unreachable, answered non-2xx other than 429, or redirected. */
    UNAVAILABLE,
    ;
}

/**
 * The terminal outcome of one bounded draft attempt (T-018): the validated draft
 * with the provenance that identifies its run, or one [DraftFailureCode].
 *
 * There is no third form and no message field on purpose. A draft is only ever
 * published as [Success.cardJson] — the compact JSON of the inner object the
 * decoder validated, envelope and reasoning excluded (AC5) — and a failure is
 * only ever a code, so nothing that reached the runtime or came back from it can
 * ride into a log line, a review record, or the CLI's report.
 */
internal sealed interface DraftResult {
    /**
     * A validated draft and where it came from.
     *
     * [toString] is a constant for the same reason [DraftDecodeResult.Card]
     * overrides its own: the card text is the model's answer, and only
     * [cardJson] is meant to reach a reviewer. The values a log line needs are
     * [provenance].
     */
    data class Success(val cardJson: String, val provenance: DraftProvenance) : DraftResult {
        override fun toString(): String = "Success"
    }

    /** The attempt ended without a draft, for the reason [code] names. */
    data class Failed(val code: DraftFailureCode) : DraftResult
}
