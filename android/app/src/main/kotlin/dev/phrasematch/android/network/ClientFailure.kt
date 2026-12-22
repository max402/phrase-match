package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError

/** The typed failure surface of [JsonCardTransport]: every way a JSON
 *  operation can end without a result, so callers never see an OkHttp or
 *  serialization exception. Each failure carries its own explanation. */
sealed class ClientFailure(message: String) : Exception(message) {

    /** The backend answered with a non-success status. [error] is the decoded
     *  envelope error when the body carried one this contract recognizes
     *  (a valid `ApiError` with an envelopeError code), and null otherwise —
     *  a redirect, an empty body, or a non-conformant envelope. */
    data class Http(val status: Int, val error: ApiError?) :
        ClientFailure("the backend answered HTTP $status")

    /** A card save met `412`: the stored card moved to a newer revision than
     *  the `If-Match` precondition stated. The save performed exactly one PUT
     *  and no follow-up GET; the caller reloads deliberately. */
    data object Conflict : ClientFailure("the stored card moved past the If-Match revision (412)")

    /** The connection to the backend broke mid-operation: the socket closed,
     *  reset, or went away while the exchange was in flight. */
    data object Disconnected : ClientFailure("the connection broke mid-operation")

    /** The backend could not be reached at all — the host does not resolve,
     *  the connection is refused, or there is no route to it. */
    data object Unreachable : ClientFailure("the backend could not be reached")

    /** The operation's deadline elapsed before the exchange completed. */
    data object Timeout : ClientFailure("the operation deadline elapsed")

    /** The underlying call was interrupted for a reason this contract does
     *  not classify further. */
    data object Interrupted : ClientFailure("the call was interrupted")

    /** A success response violated the contract: an undecodable body, a card
     *  whose identity is not the requested one, or an ETag that is not
     *  exactly one strong quoted positive unpadded decimal matching the
     *  returned revision. */
    data object InvalidResponse : ClientFailure("the response violated the card contract")
}