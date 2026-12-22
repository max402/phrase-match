package dev.phrasematch.android.network

import dev.phrasematch.android.configuration.BackendEndpoint
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient

/** The endpoint a client talks to plus its two operation deadlines.
 *
 *  The deadlines are independent budgets (ticket #126): [lookupDeadline] is
 *  the streaming lookup's whole-operation budget and [requestDeadline] is one
 *  JSON request's budget, so a slow stream can never inherit the JSON
 *  request's ceiling or vice versa. Both must be finite and positive; the
 *  defaults are the mobile clients' established values (120 s for a
 *  generated lookup stream, 15 s for a single JSON request). */
data class ClientConfiguration(
    val endpoint: BackendEndpoint,
    val lookupDeadline: Duration = 120.seconds,
    val requestDeadline: Duration = 15.seconds,
) {
    init {
        require(lookupDeadline.isFinite() && lookupDeadline.isPositive()) {
            "lookupDeadline must be finite and positive, was: $lookupDeadline"
        }
        require(requestDeadline.isFinite() && requestDeadline.isPositive()) {
            "requestDeadline must be finite and positive, was: $requestDeadline"
        }
    }
}

/** Builds the shared [OkHttpClient] for this configuration: no redirects
 *  (a 3xx is a [ClientFailure.Http] verdict, never a silent second request),
 *  no response cache (a cached card could hand the editor a revision that is
 *  no longer stored), and no connection retries (the one-shot PUT body must
 *  not be retransmitted behind the caller's back).
 *
 *  [deadline] is the call timeout the client enforces, and also its connect,
 *  read, and write timeouts so OkHttp's 10 s defaults cannot cut an operation
 *  short of it — the JSON transport
 *  passes its [ClientConfiguration.requestDeadline] by default; the streaming
 *  transport passes [ClientConfiguration.lookupDeadline]. The transport also
 *  enforces its own deadline in coroutines, so this is the network-layer
 *  backstop rather than the only guarantee. */
fun newHttpClient(
    configuration: ClientConfiguration,
    deadline: Duration = configuration.requestDeadline,
): OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .callTimeout(deadline)
    .connectTimeout(deadline)
    .readTimeout(deadline)
    .writeTimeout(deadline)
    .build()