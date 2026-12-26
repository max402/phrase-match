package dev.phrasematch.android.knowledge

import dev.phrasematch.android.contract.WireValidation
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.JsonExchange
import kotlin.time.Duration
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// #259: the OkHttp-backed client for the merged #151 route —
// `GET /api/v2/senses/{senseId}?targetLanguage=<de|en>`. The exchange runs on
// the shared network/JsonExchange.kt (GH-354): the request deadline, the
// cancellation tie to `Call.cancel`, the I/O failure ladder, and the response
// verification all live in the exchange, not restated here. Every exchange
// ends as a decoded [SenseProjection] or a typed [ClientFailure]: OkHttp,
// Okio, and serialization exceptions never reach the caller — except that a
// malformed sense id throws [SerializationException] before any request is
// made, on the precondition [SenseClient.sense] states.
//
// How the app gets the sense id (the ticket's open question, answered by the
// owner as A): the durable **v2 lookup result** carries the sense id and its
// counterpart ids, and the app reads them from there after it moves to lookup
// jobs (#158, #170, #172). This client is the read half only — it takes a
// sense id and answers that sense's projection; it never infers a sense id
// from a v1 card, which carries none.
//
// Delivery rules, on the shared exchange:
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
     *  with its counterparts in served rank order.
     *
     *  Precondition: [senseId] is a UUID string. An unchecked id would reach
     *  the request path as-is, and a segment such as `../history` would
     *  change the route; a malformed id therefore throws
     *  [SerializationException] before any request is sent. */
    suspend fun sense(senseId: String, targetLanguage: String): SenseProjection
}

/** The OkHttp-backed [SenseClient]: [configuration] decides the endpoint and
 *  the request budget, and [httpClient] is the transport the exchange is
 *  applied to — re-armed by [forSenseOperation], so the caller's dispatcher,
 *  connection pool, listeners and interceptors are kept while a default
 *  client's own redirects, retries and 10 s timeouts are not. */
class OkHttpSenseClient(
    configuration: ClientConfiguration,
    httpClient: OkHttpClient = OkHttpClient(),
) : SenseClient {

    // The sense route's transport and the shared exchange (GH-354): the
    // deadline, the cancellation tie, the failure ladder and the response
    // verification live in the exchange, not here.
    private val exchange = JsonExchange(
        configuration,
        httpClient.forSenseOperation(configuration.requestDeadline),
    )

    override suspend fun sense(senseId: String, targetLanguage: String): SenseProjection {
        // The precondition (GH-354): a non-UUID id must not reach the path,
        // where a segment such as `../history` would change the route. The
        // check is the first statement — a malformed id makes no request.
        WireValidation.requireUuid(senseId, "senseId")
        val request = Request.Builder()
            .url(
                exchange.pathUrl("$SENSES_PATH/$senseId").newBuilder()
                    .addQueryParameter("targetLanguage", targetLanguage)
                    .build()
            )
            .header("Accept", "application/json")
            .get()
            .build()
        return exchange.send(request) { response ->
            response.use { projectionFrom(it, senseId, targetLanguage) }
        }
    }

    /** Decodes the projection strictly and verifies the echo against the
     *  request: the document's senseId and targetLanguage are the ones the
     *  request named. A violation is [ClientFailure.InvalidResponse]. */
    private fun projectionFrom(response: Response, senseId: String, targetLanguage: String): SenseProjection {
        exchange.requireSuccess(response)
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