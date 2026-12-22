package dev.phrasematch.android.lookup

// Why a lookup did not give the user an answer, in the form the Android lookup
// surface can act on (ADR 0001, "Failure codes and retryability").
//
// [dev.phrasematch.android.network.ClientFailure] and
// [dev.phrasematch.android.contract.ApiError] are the wire layer's view of the
// same question — an envelope, or a typed transport outcome — and both are wrong
// for a screen: a screen decides *what to offer the user*, and the only thing
// that decision needs is which of a handful of situations this is and whether
// trying again is a real option. [FailureMapper] is the one mapping between the
// two. Two rules decide its shape:
//
// - A failure this **device** classified has no server envelope behind it, so it
//   gets its own variant and its own fixed flag. The shared vectors read all of
//   them as `failureCode: null` with `retryable: true`: an interrupted lookup, an
//   offline hit and an offline miss all end that way, because the user may
//   explicitly resubmit and nothing resubmits by itself.
// - A failure the **backend** reported stays itself: [MobileFailure.Generation]
//   and [MobileFailure.Http] carry the server's code and the server's flag
//   verbatim, in both directions, because only the backend knows whether the
//   provider timed out or the phrase simply is not in its seed data.
//
// No variant carries a message. The words belong to the display layer.

/** Why this lookup has no answer, and whether an explicit retry is on the
 *  table. */
sealed interface MobileFailure {

    /** Whether the user may ask for this same submission again. Never a
     *  decision to send anything: only [LookupViewModel.retry] acts on it, and
     *  only when the user asks. */
    val retryable: Boolean

    /** The text is not something the backend would admit — blank, blank once
     *  normalized, over 160 code points, or carrying a control character. The
     *  same text reaches the same refusal, so nothing is offered until the text
     *  changes. */
    data object InvalidInput : MobileFailure {
        override val retryable: Boolean = false
    }

    /** No backend is configured, so there is no address to submit to. Configuring
     *  one is the fix; a retry without one is the same submission nowhere. */
    data object NotConfigured : MobileFailure {
        override val retryable: Boolean = false
    }

    /** The device has no usable network, so this lookup never left the device.
     *  A cached snapshot can still be on screen beside it (item 11), and
     *  resubmitting once the network is back is what turns that snapshot back
     *  into a live lookup. */
    data object Offline : MobileFailure {
        override val retryable: Boolean = true
    }

    /** Nothing answered at the configured address: the host resolves nowhere, no
     *  service listens at it, or a gateway in front of it answered with nothing
     *  usable. */
    data object Unreachable : MobileFailure {
        override val retryable: Boolean = true
    }

    /** The lookup ran out its deadline. Generation on a local model can take
     *  tens of seconds, so this happens occasionally and trying again is a
     *  normal answer. */
    data object Timeout : MobileFailure {
        override val retryable: Boolean = true
    }

    /** The stream ended before its terminal event: a dropped connection, an EOF
     *  with no `complete` and no `lookup_error`, or a call interrupted for a
     *  reason this contract does not classify further. Whatever the backend may
     *  have committed server-side, this device never saw the result. */
    data object Interrupted : MobileFailure {
        override val retryable: Boolean = true
    }

    /** The backend answered a lookup stream with its own terminal refusal —
     *  `unsupported_phrase`, `provider_timeout`, `busy`, `storage_failure`, …
     *  — and with its own judgement about whether a retry helps. Both travel
     *  exactly as they arrived. */
    data class Generation(
        /** The `lookup_error` envelope's own code. */
        val code: String,
        override val retryable: Boolean,
    ) : MobileFailure

    /** The backend answered the request itself with a non-success status and an
     *  envelope this contract recognizes — a `429 busy`, an `unauthorized`. The
     *  code and flag are the server's, kept verbatim. */
    data class Http(
        /** The error envelope's own code. */
        val code: String,
        override val retryable: Boolean,
    ) : MobileFailure

    /** A success answer that did not satisfy the contract: an undecodable frame
     *  or body, a forbidden event order, a response that is not an event stream
     *  at all, or a status with no recognizable envelope behind it. Nothing on
     *  the wire says whether the same submission would fare better, so no retry
     *  is offered for a verdict this device cannot explain. */
    data object InvalidResponse : MobileFailure {
        override val retryable: Boolean = false
    }

    /** The card arrived and is readable; saving it into this backend's scope did
     *  not (item 8 of the ADR's write counts). The lookup itself succeeded, so
     *  the result stays on screen and this is said *beside* it, never as its
     *  replacement. The phrase was fine, so saving it again may simply come off
     *  next time. */
    data object Storage : MobileFailure {
        override val retryable: Boolean = true
    }
}

/** The vectors' `failureCode` for one [MobileFailure]: the server's own code
 *  when a server envelope exists behind the failure, and null for the failures
 *  this device classified itself — where no envelope exists to report. */
internal val MobileFailure.scenarioCode: String?
    get() = when (this) {
        is MobileFailure.Generation -> code
        is MobileFailure.Http -> code
        else -> null
    }

/** The failure part of a transition log line: this client's own case name, or
 *  the fixed `generation`/`http` token with the server's retryable flag.
 *
 *  A server's code string is deliberately absent: it is an unrestricted field
 *  off the wire, and a malformed or unexpected envelope could put the very text
 *  the lookup was about into it. The screen keeps the code for its own decisions;
 *  the log gets the situation and the one flag it needs to say whether a retry
 *  is on the table. */
internal val MobileFailure.logToken: String
    get() = when (this) {
        is MobileFailure.InvalidInput -> " failure=invalidInput"
        is MobileFailure.NotConfigured -> " failure=notConfigured"
        is MobileFailure.Offline -> " failure=offline"
        is MobileFailure.Unreachable -> " failure=unreachable"
        is MobileFailure.Timeout -> " failure=timeout"
        is MobileFailure.Interrupted -> " failure=interrupted"
        is MobileFailure.InvalidResponse -> " failure=invalidResponse"
        is MobileFailure.Storage -> " failure=storage"
        is MobileFailure.Generation -> " failure=generation retryable=$retryable"
        is MobileFailure.Http -> " failure=http retryable=$retryable"
    }
