package dev.phrasematch.android.account

// The backend session surface (GH-254, part of #4): the `/api/v1` identity
// routes of backend http/IdentityController.kt — plus the account deletion
// route of http/AccountDeletionController.kt (GH-258) — as one interface.
//
// - POST /api/v1/sessions/anonymous -> 201 {"principalId","credential","expiresAt"}
// - GET  /api/v1/sessions/current   -> 200 {"principalId","expiresAt"} (Bearer)
// - POST /api/v1/sessions/google/nonce -> 201 {"nonce","expiresAt"} (Bearer)
// - POST /api/v1/sessions/google    -> 201 like anonymous (Bearer + {"idToken":…})
// - POST /api/v1/sessions/google/restore -> 201 like the exchange (GH-299)
// - DELETE /api/v1/account          -> 204, no body (Bearer + {"confirm":"DELETE"})
//
// Every method ends either as its decoded value or as a
// [dev.phrasematch.android.network.ClientFailure]: OkHttp, Okio, and
// serialization exceptions never reach the caller. Timestamps travel and are
// returned as the exact strings the backend sent — this client neither parses
// nor reformats them.

/** A session the backend just issued: the anonymous creation and the Google
 *  exchange answer 201 with these three values, and the credential is its one
 *  and only appearance on the wire. */
data class IssuedSession(
    val principalId: String,
    val credential: String,
    val expiresAt: String,
)

/** The caller's resolved session: what GET /api/v1/sessions/current answers
 *  200 with for a presented credential. */
data class CurrentSession(
    val principalId: String,
    val expiresAt: String,
)

/** The single-use sign-in nonce minted for the caller's current session, with
 *  how long it is spendable. */
data class IssuedNonce(
    val nonce: String,
    val expiresAt: String,
)

/** Obtains and resolves backend sessions over the five `/api/v1` identity
 *  routes, and deletes the account with DELETE `/api/v1/account`. Failures
 *  surface as
 *  [dev.phrasematch.android.network.ClientFailure] — a non-success status as
 *  [dev.phrasematch.android.network.ClientFailure.Http], a success that does
 *  not carry the route's exact shape as
 *  [dev.phrasematch.android.network.ClientFailure.InvalidResponse]. */
interface IdentityClient {

    /** POST /api/v1/sessions/anonymous: issues one anonymous session. */
    suspend fun createAnonymous(): IssuedSession

    /** GET /api/v1/sessions/current: resolves [credential] to its principal. */
    suspend fun current(credential: String): CurrentSession

    /** POST /api/v1/sessions/google/nonce: mints one sign-in nonce for the
     *  session [credential] holds, for the Google exchange below. */
    suspend fun googleNonce(credential: String): IssuedNonce

    /** POST /api/v1/sessions/google: exchanges the session [credential] holds
     *  and Google ID token [idToken] for an account session. */
    suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession

    /** POST /api/v1/sessions/google/restore (GH-299): the user's confirmation
     *  of a pending deletion, sent as the very request [exchangeGoogle] just
     *  refused with the 409 `account_deletion_pending` restore offer. */
    suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession

    /** DELETE /api/v1/account (GH-258): soft-deletes the account the session
     *  [credential] holds, sending the confirmation body
     *  `{"confirm":"DELETE"}` exactly once. Completes only on the route's 204;
     *  a 401 (the backend no longer knows an account session here) and any
     *  other non-success status are both
     *  [dev.phrasematch.android.network.ClientFailure.Http] classified by the
     *  status, and a 2xx that is not 204 is
     *  [dev.phrasematch.android.network.ClientFailure.InvalidResponse]. */
    suspend fun deleteAccount(credential: String)
}
