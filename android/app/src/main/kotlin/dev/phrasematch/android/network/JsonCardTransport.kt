package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.WireJson
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// The revision-aware JSON transport (GH-58/2, GH-126): the card read, the
// revisioned correction, and the cursor-paged history over the shared OkHttp
// client. Every operation ends as a [FetchedCard], a [HistoryPage], or a
// typed [ClientFailure] — OkHttp, Okio, and serialization exceptions never
// reach the caller.
//
// Delivery rules:
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged;
// - coroutine cancellation is tied to the OkHttp call: cancelling the
//   coroutine calls `Call.cancel`, which closes the connection and every
//   response body (ticket #126 AC5);
// - the PUT body is a [OneShotJsonBody]: a save is transmitted exactly once;
// - a success is verified, not trusted: the body must decode as the card
//   envelope, the card's id must be the requested one, and the ETag must be
//   exactly one strong quoted positive unpadded decimal matching the returned
//   revision (AC3).

/** A card read together with the strong ETag that belongs to it: the value a
 *  later save must echo as `If-Match: "<revision>"`. */
data class FetchedCard(val card: CardEnvelope, val etag: String)

/** The JSON half of the backend client: `GET /history`, `GET /cards/{id}`,
 *  and `PUT /cards/{id}` against [ClientConfiguration.endpoint], over the
 *  injected [httpClient] (built by [newHttpClient] in production; tests
 *  inject a MockWebServer-backed client). */
internal class JsonCardTransport(
    private val configuration: ClientConfiguration,
    private val httpClient: OkHttpClient,
) {

    /** One page of lookup history: `GET <prefix>/api/v1/history?limit=<n>`
     *  with the exclusive decimal cursor [before] appended verbatim when
     *  present. The limit must sit in 1…100 (AC2); [before] travels exactly
     *  as given — the cursor is a decimal string end to end and never passes
     *  through a binary integer on the way out. */
    suspend fun history(limit: Int, before: String?): HistoryPage {
        require(limit in MIN_HISTORY_LIMIT..MAX_HISTORY_LIMIT) {
            "history limit must be within $MIN_HISTORY_LIMIT..$MAX_HISTORY_LIMIT, was: $limit"
        }
        val builder = configuration.endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments(HISTORY_PATH)
            .addQueryParameter("limit", limit.toString())
        if (before != null) builder.addQueryParameter("before", before)
        val request = Request.Builder()
            .url(builder.build())
            .header("Accept", "application/json")
            .get()
            .build()
        return send(request) { response ->
            response.use {
                requireSuccess(it)
                WireJson.decodeHistory(it.body.string())
            }
        }
    }

    /** `GET <prefix>/api/v1/cards/{id}`: the card with its strong ETag. The
     *  returned card's identity and ETag are verified against the request
     *  (AC3); a violation is [ClientFailure.InvalidResponse]. */
    suspend fun fetchCard(id: UUID): FetchedCard {
        val request = Request.Builder()
            .url(cardUrl(id))
            .header("Accept", "application/json")
            .get()
            .build()
        return send(request) { response ->
            response.use { cardFrom(it, id) }
        }
    }

    /** `PUT <prefix>/api/v1/cards/{id}` with the encoded [content] and the
     *  exact `If-Match: "<revision>"` precondition, sent once by a
     *  [OneShotJsonBody]. On a stale revision (412) the save ends as
     *  [ClientFailure.Conflict] after exactly that one PUT — no follow-up GET
     *  (AC4); the caller reloads the card deliberately. A successful save
     *  returns the stored card with its new ETag, verified as in
     *  [fetchCard]. Valid [content] is the caller's precondition:
     *  structurally invalid content throws [SerializationException] before
     *  any request is made. */
    suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard {
        val bytes = WireJson.encodeContent(content)
        val request = Request.Builder()
            .url(cardUrl(id))
            .header("Accept", "application/json")
            .header("If-Match", quotedRevision(revision))
            .put(OneShotJsonBody(bytes))
            .build()
        return send(request) { response ->
            response.use {
                if (it.code == HTTP_PRECONDITION_FAILED) throw ClientFailure.Conflict
                cardFrom(it, id)
            }
        }
    }

    // ---- exchange ----------------------------------------------------------

    /** Runs one request under the operation deadline and hands the response
     *  to [handle], which owns closing it (`response.use`). The call is
     *  cancelled when the calling coroutine is cancelled, and every response
     *  is closed on every path. */
    private suspend fun <T> send(request: Request, handle: (Response) -> T): T =
        try {
            withTimeout(configuration.requestDeadline) {
                suspendCancellableCoroutine { continuation ->
                    val call = httpClient.newCall(request)
                    // AC5: coroutine cancellation is tied to Call.cancel —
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

    /** Maps an OkHttp I/O failure onto the typed failure surface. The call
     *  timeout and a socket read timeout are both [ClientFailure.Timeout];
     *  an unrelated [InterruptedIOException] is [ClientFailure.Interrupted];
     *  a host that does not resolve, a refused connection, and a missing
     *  route are [ClientFailure.Unreachable]; anything else that broke the
     *  socket mid-exchange is [ClientFailure.Disconnected]. */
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

    /** Throws [ClientFailure.Http] with the decoded envelope error (or null)
     *  for any non-success status — including a 3xx, which the shared client
     *  never follows. */
    private fun requireSuccess(response: Response) {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, decodeError(response))
        }
    }

    private fun decodeError(response: Response): ApiError? = try {
        WireJson.decodeError(response.body.string())
    } catch (failure: Exception) {
        // A redirect, an empty body, or a non-conformant envelope carries no
        // decodable API error; the status alone is the verdict.
        null
    }

    /** Decodes the card envelope, verifies its identity against [id], and
     *  extracts its ETag (AC3). */
    private fun cardFrom(response: Response, id: UUID): FetchedCard {
        requireSuccess(response)
        val card = WireJson.decodeCard(response.body.string())
        if (card.id != id.toString()) throw ClientFailure.InvalidResponse
        return FetchedCard(card, requireMatchingETag(response, card.revision))
    }

    /** Exactly one `ETag` header, one strong quoted positive unpadded
     *  decimal, equal to the returned revision's quoted form. `W/"3"`,
     *  `"03"`, a missing or duplicated header, and a tag that names a
     *  different revision are all [ClientFailure.InvalidResponse]. */
    private fun requireMatchingETag(response: Response, revision: Long): String {
        val tags = response.headers.values("ETag")
        if (tags.size != 1) throw ClientFailure.InvalidResponse
        val tag = tags.single()
        val match = STRONG_REVISION_ETAG.matchEntire(tag)
            ?: throw ClientFailure.InvalidResponse
        if (match.groupValues[1].toLongOrNull() != revision) {
            throw ClientFailure.InvalidResponse
        }
        return tag
    }

    // ---- request building ----------------------------------------------------

    private fun cardUrl(id: UUID) = configuration.endpoint.baseUrl.newBuilder()
        .addEncodedPathSegments("$CARD_PATH/$id")
        .build()

    private fun quotedRevision(revision: Long) = "\"$revision\""

    private companion object {
        const val HISTORY_PATH = "api/v1/history"
        const val CARD_PATH = "api/v1/cards"
        const val HTTP_PRECONDITION_FAILED = 412
        const val MIN_HISTORY_LIMIT = 1
        const val MAX_HISTORY_LIMIT = 100

        /** §4's strong ETag form: one quoted, unpadded, positive decimal. */
        val STRONG_REVISION_ETAG = Regex("\"([1-9][0-9]*)\"")
    }
}