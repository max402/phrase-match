package dev.phrasematch.android.account

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.OneShotJsonBody
import dev.phrasematch.android.network.newHttpClient
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

// The OkHttp implementation of [IdentityClient] (GH-254; the four identity
// routes moved to /api/v1 in #288; the account deletion route of GH-258
// joined them), following
// network/JsonCardTransport.kt's delivery rules: the shared client built by
// [newHttpClient], path segments appended with `addEncodedPathSegments` under
// the endpoint's path prefix (never `resolve`), a one-shot body for the
// exchange POST and the deletion confirmation, the operation under
// [ClientConfiguration.requestDeadline], and coroutine cancellation tied to
// `Call.cancel`.
//
// Verdicts:
// - a non-success status (4xx, 5xx, or a 3xx the shared client never follows)
//   is [ClientFailure.Http] with the status and the decoded envelope error
//   when the body carries one. The `unauthorized` code is not in the Android
//   envelopeError set, so a 401 is classified by its HTTP status, never by
//   the envelope code — its error decodes to null and the status is the
//   verdict either way;
// - a success that is not the route's exact status (201 for the four
//   creation routes, 200 for the current route), a body missing a required
//   field, an unknown extra field, or an undecodable body is
//   [ClientFailure.InvalidResponse] (AC5);
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged.

/** [IdentityClient] over the shared OkHttp client: the five
 *  `/api/v1/sessions` routes and the `/api/v1/account` deletion route
 *  (GH-258), decoded with kotlinx.serialization and [ignoreUnknownKeys] left
 *  off (unknown properties are refusals, not forward-compatible extras), and
 *  every failure typed as a [ClientFailure]. */
class OkHttpIdentityClient(
    private val configuration: ClientConfiguration,
    private val httpClient: OkHttpClient = newHttpClient(configuration),
) : IdentityClient {

    override suspend fun createAnonymous(): IssuedSession {
        val request = Request.Builder()
            .url(pathUrl(ANONYMOUS_PATH))
            .header("Accept", "application/json")
            .post(EMPTY_BODY)
            .build()
        return send(request) { response ->
            response.use {
                val body = successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedSessionWire.serializer(), body)
                IssuedSession(wire.principalId, wire.credential, wire.expiresAt)
            }
        }
    }

    override suspend fun current(credential: String): CurrentSession {
        val request = Request.Builder()
            .url(pathUrl(CURRENT_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .get()
            .build()
        return send(request) { response ->
            response.use {
                val body = successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(CurrentSessionWire.serializer(), body)
                CurrentSession(wire.principalId, wire.expiresAt)
            }
        }
    }

    override suspend fun googleNonce(credential: String): IssuedNonce {
        val request = Request.Builder()
            .url(pathUrl(GOOGLE_NONCE_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(EMPTY_BODY)
            .build()
        return send(request) { response ->
            response.use {
                val body = successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedNonceWire.serializer(), body)
                IssuedNonce(wire.nonce, wire.expiresAt)
            }
        }
    }

    override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
        googleExchange(GOOGLE_EXCHANGE_PATH, credential, idToken)

    override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
        googleExchange(GOOGLE_RESTORE_PATH, credential, idToken)

    /** The one request behind both Google routes (GH-299): the exchange and
     *  the confirmation of a pending deletion differ only in the path they
     *  post to, so they share the body, the headers and the response decoding
     *  rather than copying them. */
    private suspend fun googleExchange(path: String, credential: String, idToken: String): IssuedSession {
        // The body is exactly {"idToken": "…"} — one property, and a
        // [OneShotJsonBody] so the token travels once and carries the concrete
        // application/json content type the route requires.
        val bytes = WIRE_JSON
            .encodeToString(ExchangeBody.serializer(), ExchangeBody(idToken))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(pathUrl(path))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        return send(request) { response ->
            response.use {
                val body = successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedSessionWire.serializer(), body)
                IssuedSession(wire.principalId, wire.credential, wire.expiresAt)
            }
        }
    }

    override suspend fun deleteAccount(credential: String) {
        // The deletion confirmation is exactly {"confirm":"DELETE"} — one
        // property, sent once by a [OneShotJsonBody] so a retrying transport
        // layer can never duplicate a deletion the backend already applied.
        val bytes = WIRE_JSON
            .encodeToString(ConfirmBody.serializer(), ConfirmBody(CONFIRM_DELETE))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(pathUrl(ACCOUNT_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .delete(OneShotJsonBody(bytes))
            .build()
        send(request) { response ->
            response.use {
                // The route answers 204 with no body; any other status — the
                // 401 of a credential the backend no longer knows included —
                // is a ClientFailure.Http verdict, and a 2xx that is not 204
                // is an invalid response.
                successBody(it, HTTP_NO_CONTENT)
            }
        }
    }

    // ---- exchange ----------------------------------------------------------

    /** Runs one request under the operation deadline and hands the response
     *  to [handle], which owns closing it (`response.use`). The call is
     *  cancelled when the calling coroutine is cancelled, and every response
     *  is closed on every path — the delivery rules of
     *  network/JsonCardTransport.kt, applied to the identity routes. */
    private suspend fun <T> send(request: Request, handle: (Response) -> T): T =
        try {
            withTimeout(configuration.requestDeadline) {
                suspendCancellableCoroutine { continuation ->
                    val call = httpClient.newCall(request)
                    // Coroutine cancellation is tied to Call.cancel —
                    // cancelling the caller closes the active operation.
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, failure: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWith(Result.failure(classify(failure)))
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (!continuation.isActive) {
                                response.close()
                                return
                            }
                            val result = try {
                                Result.success(handle(response))
                            } catch (failure: ClientFailure) {
                                Result.failure(failure)
                            } catch (failure: SerializationException) {
                                Result.failure(ClientFailure.InvalidResponse)
                            } catch (failure: IOException) {
                                Result.failure(classify(failure))
                            }
                            continuation.resumeWith(result)
                        }
                    })
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            // This operation's own deadline expired. An outer cancellation of
            // the calling coroutine (which also surfaces as a timeout-shaped
            // cancellation here) propagates unchanged instead.
            if (!coroutineContext.isActive) throw timeout else throw ClientFailure.Timeout
        }

    /** Maps an OkHttp I/O failure onto the typed failure surface, with the
     *  same ladder as the card transport: timeouts, unreachable hosts, and a
     *  broken socket stay distinct. */
    private fun classify(failure: IOException): ClientFailure = when (failure) {
        is SocketTimeoutException -> ClientFailure.Timeout
        is InterruptedIOException ->
            if (failure.message?.contains("timeout", ignoreCase = true) == true) {
                ClientFailure.Timeout
            } else {
                ClientFailure.Interrupted
            }

        is UnknownHostException,
        is ConnectException,
        is NoRouteToHostException,
        is PortUnreachableException,
        -> ClientFailure.Unreachable

        else -> ClientFailure.Disconnected
    }

    // ---- response verification ---------------------------------------------

    /** Returns the response body's text when the response is the exact
     *  [expectedStatus] this route answers 2xx with. Any other non-success
     *  status is [ClientFailure.Http] (the status is the verdict; the
     *  envelope error rides along when the body carries a recognized code);
     *  a 2xx with the wrong status is [ClientFailure.InvalidResponse]. */
    private fun successBody(response: Response, expectedStatus: Int): String {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, readError(response))
        }
        if (response.code != expectedStatus) throw ClientFailure.InvalidResponse
        return response.body.string()
    }

    /** The failure body's envelope error. A body that cannot be read carries
     *  none, so the status already received is still reported. */
    private fun readError(response: Response): ApiError? = try {
        decodeError(response.body.string())
    } catch (failure: IOException) {
        null
    }

    /** The envelope error when the failure body carries one this contract
     *  recognizes. A redirect, an empty body, or — as for the 401 routes — a
     *  code outside the envelopeError set (such as `unauthorized`) carries no
     *  decodable error; the status alone is the verdict. */
    private fun decodeError(text: String): ApiError? = try {
        WireJson.decodeError(text)
    } catch (failure: Exception) {
        null
    }

    // ---- request building ----------------------------------------------------

    private fun pathUrl(path: String) = configuration.endpoint.baseUrl.newBuilder()
        .addEncodedPathSegments(path)
        .build()

    private fun bearer(credential: String): String = "Bearer $credential"

    /** The POST body of the two no-body creation routes: zero bytes, sent
     *  once. */
    private object EMPTY_BODY : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = 0L

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) = Unit
    }

    // ---- wire models ---------------------------------------------------------

    // Strict by configuration: ignoreUnknownKeys stays at its default false,
    // so an unknown extra property is a decode failure — the same reading the
    // shared WireJson applies to the card contract.

    @Serializable
    private data class IssuedSessionWire(
        val principalId: String,
        val credential: String,
        val expiresAt: String,
    )

    @Serializable
    private data class CurrentSessionWire(
        val principalId: String,
        val expiresAt: String,
    )

    @Serializable
    private data class IssuedNonceWire(
        val nonce: String,
        val expiresAt: String,
    )

    @Serializable
    private data class ExchangeBody(val idToken: String)

    @Serializable
    private data class ConfirmBody(val confirm: String)

    private companion object {
        const val ANONYMOUS_PATH = "api/v1/sessions/anonymous"
        const val CURRENT_PATH = "api/v1/sessions/current"
        const val GOOGLE_NONCE_PATH = "api/v1/sessions/google/nonce"
        const val GOOGLE_EXCHANGE_PATH = "api/v1/sessions/google"
        const val GOOGLE_RESTORE_PATH = "api/v1/sessions/google/restore"
        const val ACCOUNT_PATH = "api/v1/account"

        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_NO_CONTENT = 204

        const val CONFIRM_DELETE = "DELETE"

        val WIRE_JSON = Json { ignoreUnknownKeys = false }
    }
}