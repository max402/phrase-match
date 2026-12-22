package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.LookupRequest
import dev.phrasematch.android.contract.WireJson
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

// The full Android client (GH-58/3, #77): [lookup] is one cancellable
// POST /api/v1/lookups exchange per collection, framed by [SseParser],
// order-guarded by [LookupSequence], and delivered as a cold Flow; [history],
// [fetchCard] and [saveCard] delegate verbatim to the prerequisite
// [JsonCardTransport].
//
// The streaming exchange, end to end:
//
// - one POST per collection, with the submitted phrase verbatim,
//   `Accept: text/event-stream`, and the shared [OneShotJsonBody], so nothing
//   this transport does can transmit the submission twice;
// - the same policy the JSON transport runs on: neither redirect mode, no
//   response cache, no connection retry. A 3xx is a verdict, not a second
//   request;
// - the whole exchange — connection, header block, body — bounded by
//   [ClientConfiguration.lookupDeadline], measured once for the whole
//   operation from the start of the collection and armed into the client as
//   connect, read, write and call timeout alike, so no idle timeout shortens
//   the budget and a body that keeps trickling bytes cannot outrun it;
// - consumption off the collecting thread: the header block arrives through
//   `Call.enqueue`, on OkHttp's dispatcher, and the body is read on
//   [Dispatchers.IO]; the thread that collects the Flow runs neither;
// - delivery as frames complete, stopping at the first valid terminal event: a
//   server that keeps the connection open after `complete` does not hold the
//   Flow open, and the response is closed and the call cancelled on every
//   exit — terminal event, typed failure, deadline, or cancelled collector.
//
// Failures are typed by one rule shared with the JSON half: the SSE layer's own
// outcomes keep their meaning (a bad frame or a forbidden order is a response
// that violated the contract; a stream that ended before its terminal event is
// an interrupted lookup), anything that broke the socket is classified exactly
// as [JsonCardTransport] classifies it, the deadline outranks whatever a
// cancelled call reports, and a cancelled collector is cancellation, never a
// failure.

/** The OkHttp-backed [PhraseMatchClient]: [configuration] decides the endpoint
 *  and the two operation budgets, and [httpClient] is the transport they are
 *  applied to — re-armed per operation by [forOperation], so the caller's
 *  dispatcher, connection pool, listeners and interceptors are kept while a
 *  default client's own redirects, retries and 10 s timeouts are not. */
class OkHttpPhraseMatchClient(
    private val configuration: ClientConfiguration,
    httpClient: OkHttpClient = OkHttpClient(),
) : PhraseMatchClient {

    /** The JSON half, on the request budget. [JsonCardTransport] builds its own
     *  requests, so it needs only the client armed with `requestDeadline`. */
    private val jsonTransport =
        JsonCardTransport(configuration, httpClient.forOperation(configuration.requestDeadline))

    /** The streaming half, on the lookup budget. */
    private val streamClient = httpClient.forOperation(configuration.lookupDeadline)

    override suspend fun history(limit: Int, before: String?): HistoryPage =
        jsonTransport.history(limit, before)

    override suspend fun fetchCard(id: UUID): FetchedCard = jsonTransport.fetchCard(id)

    override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard =
        jsonTransport.saveCard(id, content, revision)

    override fun lookup(phrase: String): Flow<LookupEvent> =
        channelFlow { streamLookup(lookupRequest(phrase)) }

    // ---- request building ----------------------------------------------------

    /** The POST for one submission: the contract path appended to the endpoint
     *  prefix (never resolved against it), the stream requested by name, and
     *  the encoded request carried by a body that refuses a second transmission.
     *
     *  The phrase travels exactly as submitted. An invalid phrase makes
     *  [WireJson.encodeLookup] throw `SerializationException` here — before the
     *  call exists, so nothing is sent — exactly as [saveCard] refuses invalid
     *  content. */
    private fun lookupRequest(phrase: String): Request {
        val url = configuration.endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments(LOOKUPS_PATH)
            .build()
        return Request.Builder()
            .url(url)
            .header("Accept", EVENT_STREAM)
            .post(OneShotJsonBody(WireJson.encodeLookup(LookupRequest(phrase))))
            .build()
    }

    // ---- the streaming exchange ------------------------------------------------

    /** One collection of one lookup.
     *
     *  Cold by construction: this block *is* the exchange, and the Flow builder
     *  runs it once per collection with its own request, its own call, its own
     *  parser and its own sequence guard. Two collections are two lookups; one
     *  collection sends exactly one POST; an uncollected Flow sends nothing.
     *
     *  The reading runs on [Dispatchers.IO] so the collecting thread performs no
     *  network I/O at all, and this coroutine parks in [awaitClose], whose
     *  handler is the teardown of the transfer. [awaitClose] runs its handler
     *  when the channel closes — the collector going away, the terminal event, a
     *  typed failure, a deadline — when the producer coroutine resumes, on the
     *  collector's dispatcher, which is what reaches a reader parked in a socket
     *  read once its collector is gone: cancelling the call closes the response
     *  body, and that read. */
    private suspend fun ProducerScope<LookupEvent>.streamLookup(request: Request) {
        val started = TimeSource.Monotonic.markNow()
        val call = streamClient.newCall(request)
        val producer = this
        val reader = launch(Dispatchers.IO) { producer.readExchange(call, started) }
        awaitClose {
            reader.cancel()
            call.cancel()
        }
    }

    /** Reads one exchange through to its outcome and closes the channel with
     *  the typed failure it ended as, or cleanly when its terminal event was
     *  delivered. Cancellation of the collecting coroutine is rethrown, never
     *  typed as a failure. */
    private suspend fun ProducerScope<LookupEvent>.readExchange(call: Call, started: TimeMark) {
        val failure = try {
            awaitHeaderBlock(call).use { response ->
                requireEventStream(response)
                sendEvents(response.body, started)
            }
            null
        } catch (cancellation: CancellationException) {
            // A caller that went away outranks anything the transport reported,
            // including the deadline cancelling the call reports as a timeout.
            if (coroutineContext.isActive) ClientFailure.Interrupted else throw cancellation
        } catch (failure: Exception) {
            when {
                !coroutineContext.isActive ->
                    throw CancellationException("the lookup was cancelled", failure)

                // The budget elapsed: a call this client's own timeout cancelled
                // surfaces as whatever that cancellation looked like on the wire,
                // and it is the deadline that the caller needs to hear about.
                started.elapsedNow() >= configuration.lookupDeadline -> ClientFailure.Timeout

                else -> typedStreamFailure(failure)
            }
        }
        close(failure)
    }

    /** The response header block of [call], awaited without occupying a thread:
     *  `enqueue` runs the connection on OkHttp's dispatcher, and cancelling this
     *  coroutine cancels the call exactly as in the JSON transport. */
    private suspend fun awaitHeaderBlock(call: Call): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, failure: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(failure))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    // Cancelling this call races the header block: whoever loses
                    // closes the response it is holding.
                    continuation.resume(response) { _, abandoned, _ -> abandoned.close() }
                }
            })
        }

    /** Reads [body] incrementally, [send]s every contract event in stream order,
     *  and returns after the first valid terminal event.
     *
     *  The parser and the sequence guard belong to this stream alone: both hold
     *  state across reads, and two collections of one Flow must not share them.
     *  [started] is when this collection began — the lookup deadline is measured
     *  from it for the whole exchange, so a server that keeps bytes arriving
     *  cannot reset the budget the way an idle timeout resets. */
    private suspend fun ProducerScope<LookupEvent>.sendEvents(body: ResponseBody, started: TimeMark) {
        val parser = SseParser()
        val sequence = LookupSequence()
        val source = body.source()
        stream@ while (true) {
            if (started.elapsedNow() >= configuration.lookupDeadline) {
                throw ClientFailure.Timeout
            }
            // `request(1)` blocks until the stream's next byte and answers false
            // only at EOF, and the bytes it made available reach the parser in
            // bounded pieces: a frame is delivered as soon as the server has
            // dispatched it, not when the body ends.
            if (!source.request(1L)) break
            val chunk = source.buffer.readByteArray(minOf(source.buffer.size, CHUNK_BYTES))
            for (frame in parser.feed(chunk)) {
                // Unknown event names decode to null and are skipped; a known
                // name that the frame or order rules reject throws before any of
                // that frame can reach the collector.
                val event = frame.decodeEvent() ?: continue
                sequence.accept(event)
                send(event)
                if (sequence.isTerminal) break@stream
            }
        }
        // The stream's end. A pending frame whose dispatching blank line never
        // arrived was discarded by the parser, and the guard turns a stream that
        // stopped before its terminal event into SseIncompleteException.
        parser.finish()
        sequence.finish()
    }

    // ---- response verification and failure typing --------------------------------

    /** A non-success status is the JSON error the contract says it is — this
     *  route answers every pre-stream refusal with the envelope the JSON
     *  operations carry — and a success must be the stream this client reads. */
    private fun requireEventStream(response: Response) {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, decodeError(response))
        }
        val contentTypes = response.headers.values("Content-Type")
        val isEventStream = contentTypes.size == 1 &&
            contentTypes.single().lowercase().contains(EVENT_STREAM)
        if (!isEventStream) throw ClientFailure.InvalidResponse
    }

    private fun decodeError(response: Response): ApiError? = try {
        WireJson.decodeError(response.body.string())
    } catch (failure: Exception) {
        // A redirect, an empty body, or a body that is not this envelope carries
        // no decodable API error; the status alone is the verdict.
        null
    }

    /** Types what went wrong once the exchange is under way. The SSE layer's
     *  outcomes are the ticket's two distinct stream failures; everything that
     *  broke the socket keeps the JSON transport's classification, so one client
     *  reports one network the same way on both halves. */
    private fun typedStreamFailure(failure: Exception): ClientFailure = when (failure) {
        is ClientFailure -> failure
        is SseProtocolException -> ClientFailure.InvalidResponse
        is SseIncompleteException -> ClientFailure.Interrupted
        is IOException -> classify(failure)

        // Nothing else is expected on this path; an exception this contract does
        // not classify is reported as the interrupted call it looks like.
        else -> ClientFailure.Interrupted
    }

    /** [JsonCardTransport]'s classification of an OkHttp I/O failure, kept
     *  identical: the call timeout and a socket read timeout are
     *  [ClientFailure.Timeout]; an unrelated interrupted read is
     *  [ClientFailure.Interrupted]; an unresolving host, a refused connection and
     *  a missing route are [ClientFailure.Unreachable]; anything else that broke
     *  the exchange mid-flight is [ClientFailure.Disconnected]. The transport
     *  keeps its own copy private, so the rule is restated here rather than put
     *  behind a new shared type. */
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

    private companion object {
        const val LOOKUPS_PATH = "api/v1/lookups"

        /** Both spellings this client uses for the contract's stream: the `Accept`
         *  it asks for and the media type a success must carry. */
        const val EVENT_STREAM = "text/event-stream"

        const val CHUNK_BYTES = 8192L
    }
}

/** [source] re-armed as one PhraseMatch operation's client.
 *
 *  Every setting that decides *how* the transport reaches the backend —
 *  dispatcher, connection pool, interceptors, listeners, protocols — comes from
 *  [source] and survives; every setting that decides *what this contract allows*
 *  is set here: neither redirect mode, no response cache (a cached card or
 *  stream could hand the caller a revision and a provider verdict that are no
 *  longer stored), no connection retry (the one-shot body must not be
 *  retransmitted behind the caller's back), and [deadline] as the call timeout
 *  and as the connect, read and write timeout alike, so OkHttp's 10 s defaults
 *  can neither cut an operation short of its budget nor idle past it. */
private fun OkHttpClient.forOperation(deadline: Duration): OkHttpClient = newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .cache(null)
    .callTimeout(deadline)
    .connectTimeout(deadline)
    .readTimeout(deadline)
    .writeTimeout(deadline)
    .build()
