package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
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

// The OkHttp implementation of [CommunityClient] (GH-261; the #160 routes),
// following account/OkHttpIdentityClient.kt's delivery rules: the shared
// client built by [newHttpClient], path segments appended with
// `addEncodedPathSegments` under the endpoint's path prefix (never
// `resolve`), one-shot bodies for the two POST bodies, the operation under
// [ClientConfiguration.requestDeadline], and coroutine cancellation tied to
// `Call.cancel`.
//
// The writes authenticate as the caller's session: the credential comes from
// [AccountSessionManager.session], and a 401 answer invalidates exactly that
// credential through [AccountSessionManager.invalidate] — the backend no
// longer knows it — with no second request of any kind. The thread read
// carries no credential at all: the merged route takes none, and anonymous
// readers may read.
//
// Verdicts, on the identity client's ladder:
// - a non-success status (4xx, 5xx, or a 3xx the shared client never follows)
//   is [ClientFailure.Http] with the status and the decoded envelope error
//   when the body carries one. The `unauthorized` and `terms_required` codes
//   are not in the Android envelopeError set, so those refusals are
//   classified by their HTTP status, never by the envelope code;
// - a success that is not the route's exact status (204 for the acceptance,
//   200 for the like and the thread read, 201 for the comment POST), a body
//   missing a required field, an unknown extra field, or an undecodable body
//   is [ClientFailure.InvalidResponse];
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged.

/** The OkHttp-backed [CommunityClient]: [configuration] decides the endpoint
 *  and the request budget, [sessions] is the session the writes authenticate
 *  as and the owner of the 401 invalidation, and [httpClient] is the shared
 *  transport [newHttpClient] builds for this configuration. */
class OkHttpCommunityClient(
    private val configuration: ClientConfiguration,
    private val sessions: AccountSessionManager,
    private val httpClient: OkHttpClient = newHttpClient(configuration),
) : CommunityClient {

    override suspend fun acceptTerms() {
        val credential = sessions.session().credential
        // The body is exactly {"termsId":"dev-1"} — the development terms id
        // the merged route offers, one property and a [OneShotJsonBody] so it
        // travels once under the concrete application/json content type.
        val bytes = WIRE_JSON
            .encodeToString(TermsAcceptanceBody.serializer(), TermsAcceptanceBody(DEVELOPMENT_TERMS_ID))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(pathUrl(TERMS_ACCEPTANCE_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        // 204 carries no body; any other verdict is typed below.
        sendWithInvalidation(credential, request) { response ->
            response.use { successBody(it, HTTP_NO_CONTENT) }
        }
    }

    override suspend fun setLike(variantId: String, liked: Boolean): LikeState {
        val credential = sessions.session().credential
        val builder = Request.Builder()
            .url(pathUrl("$VARIANTS_PATH/$variantId/like"))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
        // A like is the PUT and the unlike the DELETE of the same route; both
        // answer 200 with the stored {liked, count} document.
        if (liked) builder.put(EMPTY_BODY) else builder.delete()
        return sendWithInvalidation(credential, builder.build()) { response ->
            response.use {
                val body = successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(LikeStateWire.serializer(), body)
                LikeState(wire.liked, wire.count)
            }
        }
    }

    override suspend fun thread(senseId: String): CommentThread {
        // No credential and no session read: the merged thread route takes
        // none, and anonymous readers may read.
        val request = Request.Builder()
            .url(pathUrl("$SENSES_PATH/$senseId/comments"))
            .header("Accept", "application/json")
            .get()
            .build()
        return send(request) { response ->
            response.use {
                val body = successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(CommentPageWire.serializer(), body)
                CommentThread(
                    wire.items.map { item ->
                        Comment(item.id, item.senseId, item.authorPrincipalId, item.body, item.createdAt)
                    },
                    wire.nextBefore,
                )
            }
        }
    }

    override suspend fun addComment(senseId: String, text: String): Comment {
        val credential = sessions.session().credential
        // The body is exactly {"body":"…"} — one property, sent once.
        val bytes = WIRE_JSON
            .encodeToString(CommentBody.serializer(), CommentBody(text))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(pathUrl("$SENSES_PATH/$senseId/comments"))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        return sendWithInvalidation(credential, request) { response ->
            response.use {
                val body = successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(CommentWire.serializer(), body)
                Comment(wire.id, wire.senseId, wire.authorPrincipalId, wire.body, wire.createdAt)
            }
        }
    }

    // ---- the 401 rule ---------------------------------------------------------

    /** Runs one authenticated request and, when the backend answers 401,
     *  invalidates the credential the request used and rethrows the typed
     *  failure — the backend no longer knows that credential, and no second
     *  request is made on any verdict. */
    private suspend fun <T> sendWithInvalidation(credential: String, request: Request, handle: (Response) -> T): T =
        try {
            send(request, handle)
        } catch (failure: ClientFailure.Http) {
            if (failure.status == HTTP_UNAUTHORIZED) {
                sessions.invalidate(credential)
            }
            throw failure
        }

    // ---- exchange ----------------------------------------------------------

    /** Runs one request under the operation deadline and hands the response
     *  to [handle], which owns closing it (`response.use`). The call is
     *  cancelled when the calling coroutine is cancelled, and every response
     *  is closed on every path — the delivery rules of
     *  account/OkHttpIdentityClient.kt, applied to the community routes. */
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
     *  same ladder as the identity client: timeouts, unreachable hosts, and a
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
     *  recognizes. A redirect, an empty body, or — as for the 401 and 403
     *  refusals — a code outside the envelopeError set (such as
     *  `unauthorized` or `terms_required`) carries no decodable error; the
     *  status alone is the verdict. */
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

    /** The body of the like's PUT: zero bytes, sent once. */
    private object EMPTY_BODY : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = 0L

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) = Unit
    }

    // ---- wire models ---------------------------------------------------------

    // Strict by configuration: ignoreUnknownKeys stays at its default false,
    // so an unknown extra property is a decode failure — the same reading the
    // identity client applies to the session routes.

    @Serializable
    private data class TermsAcceptanceBody(val termsId: String)

    @Serializable
    private data class CommentBody(val body: String)

    @Serializable
    private data class LikeStateWire(val liked: Boolean, val count: Long)

    @Serializable
    private data class CommentWire(
        val id: Long,
        val senseId: String,
        val authorPrincipalId: String,
        val body: String,
        val createdAt: String,
    )

    @Serializable
    private data class CommentPageWire(val items: List<CommentWire>, val nextBefore: Long?)

    private companion object {
        const val TERMS_ACCEPTANCE_PATH = "api/v1/terms/acceptance"
        const val VARIANTS_PATH = "api/v1/variants"
        const val SENSES_PATH = "api/v1/senses"

        /** The development terms id the merged acceptance route offers. */
        const val DEVELOPMENT_TERMS_ID = "dev-1"

        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_CREATED = 201

        /** The status that says the credential this app held is no longer
         *  known: the write invalidates it and is not retried. */
        const val HTTP_UNAUTHORIZED = 401

        val WIRE_JSON = Json { ignoreUnknownKeys = false }
    }
}
