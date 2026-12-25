package dev.phrasematch.android.knowledge

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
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

// #259: the OkHttp-backed client for the merged #151 route —
// `GET /api/v2/senses/{senseId}?targetLanguage=<de|en>`. Every exchange ends
// as a decoded [SenseProjection] or a typed [ClientFailure]: OkHttp, Okio,
// and serialization exceptions never reach the caller.
//
// How the app gets the sense id (the ticket's open question, answered by the
// owner as A): the durable **v2 lookup result** carries the sense id and its
// counterpart ids, and the app reads them from there after it moves to lookup
// jobs (#158, #170, #172). This client is the read half only — it takes a
// sense id and answers that sense's projection; it never infers a sense id
// from a v1 card, which carries none.
//
// Delivery rules, on the JsonCardTransport convention:
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged, tied to `Call.cancel`;
// - a non-success status is [ClientFailure.Http] carrying the decoded
//   envelope error when the body carries one this contract recognizes, and
//   null otherwise — a 404 for an unknown sense id arrives that way;
// - a success is verified, not trusted: the body must decode strictly as the
//   projection contract, and the echoed senseId and targetLanguage must be
//   the requested ones — a violation is [ClientFailure.InvalidResponse].

/** Reads stored sense projections: one exact sense in, its ranked
 *  counterpart projection out. Navigation is by sense id alone — following a
 *  counterpart means requesting the sense id the previous projection named. */
interface SenseClient {
    /** The projection served for [senseId] filtered to [targetLanguage],
     *  with its counterparts in served rank order. */
    suspend fun sense(senseId: String, targetLanguage: String): SenseProjection
}

/** The OkHttp-backed [SenseClient]: [configuration] decides the endpoint and
 *  the request budget, and [httpClient] is the transport it is applied to —
 *  re-armed by [forSenseOperation], so the caller's dispatcher, connection
 *  pool, listeners and interceptors are kept while a default client's own
 *  redirects, retries and 10 s timeouts are not. */
class OkHttpSenseClient(
    private val configuration: ClientConfiguration,
    httpClient: OkHttpClient = OkHttpClient(),
) : SenseClient {

    private val client = httpClient.forSenseOperation(configuration.requestDeadline)

    override suspend fun sense(senseId: String, targetLanguage: String): SenseProjection {
        val request = Request.Builder()
            .url(
                configuration.endpoint.baseUrl.newBuilder()
                    .addEncodedPathSegments("$SENSES_PATH/$senseId")
                    .addQueryParameter("targetLanguage", targetLanguage)
                    .build()
            )
            .header("Accept", "application/json")
            .get()
            .build()
        return send(request) { response ->
            response.use { projectionFrom(it, senseId, targetLanguage) }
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
                    val call = client.newCall(request)
                    // Cancelling the caller closes the active operation.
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

    /** Maps an OkHttp I/O failure onto the typed failure surface, on the one
     *  rule the JSON transport runs on: the call timeout and a socket read
     *  timeout are [ClientFailure.Timeout]; an unrelated
     *  [InterruptedIOException] is [ClientFailure.Interrupted]; a host that
     *  does not resolve, a refused connection, and a missing route are
     *  [ClientFailure.Unreachable]; anything else that broke the socket
     *  mid-exchange is [ClientFailure.Disconnected]. That transport keeps its
     *  copy private, so the rule is restated here rather than put behind a
     *  new shared type. */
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

    /** Decodes the projection strictly and verifies the echo against the
     *  request: the document's senseId and targetLanguage are the ones the
     *  request named. A violation is [ClientFailure.InvalidResponse]. */
    private fun projectionFrom(response: Response, senseId: String, targetLanguage: String): SenseProjection {
        requireSuccess(response)
        val projection = SenseProjectionJson.decode(response.body.string())
        // The schema UUID pattern allows either hex case; the backend echoes
        // UUID.toString() in lowercase, so the sense ids compare without case.
        if (!projection.senseId.equals(senseId, ignoreCase = true) ||
            projection.targetLanguage != targetLanguage
        ) {
            throw ClientFailure.InvalidResponse
        }
        return projection
    }

    private companion object {
        const val SENSES_PATH = "api/v2/senses"
    }
}

/** [source] re-armed as one sense-navigation operation's client, on the same
 *  policy the card client's operations run: neither redirect mode, no
 *  response cache, no connection retry, and [deadline] as the call timeout
 *  and as the connect, read and write timeout alike, so OkHttp's 10 s
 *  defaults can neither cut an operation short of its budget nor idle past
 *  it. */
private fun OkHttpClient.forSenseOperation(deadline: Duration): OkHttpClient = newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .cache(null)
    .callTimeout(deadline)
    .connectTimeout(deadline)
    .readTimeout(deadline)
    .writeTimeout(deadline)
    .build()
