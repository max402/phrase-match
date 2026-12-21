package app.phrasematch.provider.live

import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.RequestValidator
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The one bounded owner draft attempt (T-018): a validated [LookupRequest] in,
 * a validated compact card with its provenance or one [DraftFailureCode] out.
 * Nothing else about the attempt is observable, and nothing here starts a
 * second attempt, queues one, or touches ordinary lookups — the request encoder
 * (#116), the response decoder (#92), the process lock (#93), and the bounded
 * body subscriber (#117) are all injected or already extracted, and this class
 * only orchestrates them within one lease and one elapsed budget.
 *
 * ## Order, and why it is this order
 *
 * 1. **Validate first, before the owner's lock is touched** (AC1): the request
 *    goes through the same [RequestValidator] `POST /lookups` uses, and an
 *    invalid one is [DraftFailureCode.INVALID_INPUT] without admission — so
 *    without a lock file, a connection, or a POST.
 * 2. **Admit**, through [#93's nonblocking lock][DraftAdmission]:
 *    [DraftAdmission.Acquisition.Busy] → [DraftFailureCode.BUSY],
 *    [DraftAdmission.Acquisition.Unavailable] →
 *    [DraftFailureCode.UNAVAILABLE],
 *    [DraftAdmission.Acquisition.Interrupted] →
 *    [DraftFailureCode.INTERRUPTED]. Admission is where an already-interrupted
 *    caller is caught, and it never waits.
 * 3. **Read the clock once, after admission and before encoding**, then encode
 *    the body — under the lease, which the ticket holds across encoding,
 *    transport, decoding, and cleanup. An encoder refusal is
 *    [DraftFailureCode.REQUEST_TOO_LARGE] with zero POSTs, and a caller already
 *    interrupted or a budget already spent at the gate before the send is
 *    [DraftFailureCode.INTERRUPTED] or [DraftFailureCode.TIMEOUT] with nothing
 *    ever handed to the transport.
 * 4. **Send exactly one POST** through a JDK [HttpClient] built with redirects
 *    disabled, a direct connection, and no authenticator, so nothing in the
 *    transport can resend, and no application-level retry exists here either
 *    (AC2). The status arrives with the headers and decides which body subscriber
 *    runs: only a 2xx body reaches [BoundedDraftResponseSubscriber], so a 429,
 *    any other non-2xx, or a redirect is answered without a single response byte
 *    being retained.
 * 5. **Settle every outcome** through [settle], which rechecks interruption
 *    first and expiry second before publishing anything: the budget, not the
 *    last thing that happened, decides what the owner is told.
 * 6. **Release the lease** when the attempt ends, however it ended.
 *
 * ## The one budget
 *
 * [timeout] is spent as elapsed time, exactly as the lookup layer's provider
 * budget is: [settle] and [await] subtract the single [nanoTime] reading taken
 * after admission from the reading in hand and compare the difference with the
 * budget, never `now >= start + budget`. [System.nanoTime] values are signed and
 * arbitrary, so a start reading near the `Long` ceiling would make an absolute
 * deadline wrap far into the past while the budget was still full; a difference
 * is the same small positive number on both sides of the wrap. The same
 * difference bounds response receipt — through the wait's own timeout — and the
 * decoder's work, which runs on a cancellable task of its own: the wait is only
 * for what the budget leaves, and a decoder that outlasts it, or whose caller is
 * interrupted while it runs, receives a cancellation request under the lease.
 * Its result is discarded, and the decoder stops cooperatively.
 *
 * On expiry or interruption the exchange, the body subscriber and a running
 * decoder task are all cancelled, whatever stage they are at: the subscriber's
 * [cancel][BoundedDraftResponseSubscriber.cancel] reaches a subscription that
 * has not registered yet, and cancelling a future that has already completed
 * changes nothing, so no ordering leaves a live subscription or a pending
 * exchange behind. A consumed interrupt flag is put back before returning (AC4);
 * this class never clears the flag for the caller.
 */
internal class FlashNextDraftAdapter(
    private val config: DraftConfig,
    private val nanoTime: () -> Long = System::nanoTime,
    private val timeout: Duration = Duration.ofMinutes(10),
    private val admission: DraftAdmission = DraftAdmission.forCurrentUser(),
    private val decodeResponse: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = DraftCardDecoder::decodeResponse,
) {

    /**
     * Makes one bounded attempt for [request] on the calling thread.
     *
     * Blocking and single-attempt: it returns as soon as the request is invalid,
     * admission is refused, or the endpoint answers — and no later than its
     * budget. Interruption and budget expiry end it early with
     * [DraftFailureCode.INTERRUPTED] and [DraftFailureCode.TIMEOUT]; an
     * interrupted caller gets its interrupt flag back, set, on return.
     */
    fun generate(request: LookupRequest): DraftResult {
        // AC1 — the input is judged before the owner's lock is touched, so an
        // invalid request never creates the lock container and never connects.
        if (RequestValidator.validate(request) !is RequestValidator.Result.Valid) {
            return DraftResult.Failed(DraftFailureCode.INVALID_INPUT)
        }
        return when (val acquisition = admission.tryAcquire()) {
            is DraftAdmission.Acquisition.Acquired -> acquisition.lease.use { attempt(request) }
            DraftAdmission.Acquisition.Busy -> DraftResult.Failed(DraftFailureCode.BUSY)
            DraftAdmission.Acquisition.Unavailable -> DraftResult.Failed(DraftFailureCode.UNAVAILABLE)
            DraftAdmission.Acquisition.Interrupted -> DraftResult.Failed(DraftFailureCode.INTERRUPTED)
        }
    }

    /** One attempt, made while the lease is held: encode, gate, send once, decode, settle. */
    private fun attempt(request: LookupRequest): DraftResult {
        // The budget's single start reading: after admission, before encoding.
        val startNanos = nanoTime()
        val body = DraftRequestEncoder.encode(config, request)
            ?: return settle(startNanos, DraftResult.Failed(DraftFailureCode.REQUEST_TOO_LARGE))

        val subscriber = BoundedDraftResponseSubscriber(MAX_RESPONSE_BYTES)
        // A fresh client per attempt: nothing here reuses a pooled exchange or a
        // connection across attempts, and the shutdown below releases the
        // transport this attempt opened instead of leaving its threads behind.
        val client = newClient()
        var exchange: CompletableFuture<HttpResponse<ByteArray>>? = null
        return try {
            val post = postRequest(body)
            val handler = bodyHandler(subscriber)
            // Count transport setup in the budget before submitting any work.
            if (Thread.currentThread().isInterrupted) {
                return settle(startNanos, DraftResult.Failed(DraftFailureCode.INTERRUPTED))
            }
            if (nanoTime() - startNanos >= timeout.toNanos()) {
                return settle(startNanos, DraftResult.Failed(DraftFailureCode.TIMEOUT))
            }
            val future = client.sendAsync(post, handler)
            exchange = future
            settle(startNanos, await(future, subscriber, startNanos))
        } finally {
            // Cleanup runs whatever the outcome was, and at every stage of the
            // two futures: cancel the body (releasing any buffered bytes and a
            // subscription that registers later), cancel the exchange, and stop
            // the transport. Each one is a no-op once its subject is already done.
            subscriber.cancel()
            exchange?.cancel(true)
            client.shutdownNow()
        }
    }

    /**
     * The transport this attempt may use: [HttpClient.Redirect.NEVER] so a 3xx
     * is an outcome rather than a second POST, and a direct connection so no
     * system proxy property can reroute the owner's LAN endpoint. No
     * authenticator is set — the builder's own default — so a 401 challenge
     * cannot quietly become a retried POST either, which
     * `LiveLookupProviderTest` proves against a real 401.
     */
    private fun newClient(): HttpClient =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .build()

    /** The one POST: the encoded body, the bearer key, and JSON on both sides. */
    private fun postRequest(body: ByteArray): HttpRequest =
        HttpRequest.newBuilder(config.completionsUri)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", JSON_MEDIA_TYPE)
            .header("Accept", JSON_MEDIA_TYPE)
            .build()

    /**
     * The subscriber choice that keeps a refused attempt body-free. The status
     * is already known when the JDK asks for a body subscriber, so a non-2xx
     * body — a 429's, a redirect's, an error page's — is dropped as it arrives
     * and never retained, and only a 2xx body is buffered, up to
     * [MAX_RESPONSE_BYTES], for the decoder.
     */
    private fun bodyHandler(subscriber: BoundedDraftResponseSubscriber): HttpResponse.BodyHandler<ByteArray> =
        HttpResponse.BodyHandler { responseInfo ->
            if (responseInfo.statusCode() in 200..299) {
                subscriber
            } else {
                HttpResponse.BodySubscribers.replacing(EMPTY_BODY)
            }
        }

    /**
     * Waits for [future] within the budget that is left, and reports what the
     * endpoint's answer means. A budget that is already spent never starts a
     * wait; a wait that ends because its own timeout fired reports
     * [DraftFailureCode.TIMEOUT], and an interrupt is put back on the caller
     * before it is reported (AC4). Every value here is only a *candidate*:
     * [settle] has the last word.
     */
    private fun await(
        future: CompletableFuture<HttpResponse<ByteArray>>,
        subscriber: BoundedDraftResponseSubscriber,
        startNanos: Long,
    ): DraftResult {
        val remainingNanos = timeout.toNanos() - (nanoTime() - startNanos)
        if (remainingNanos <= 0L) {
            return DraftResult.Failed(DraftFailureCode.TIMEOUT)
        }
        return try {
            verdictFor(future.get(remainingNanos, TimeUnit.NANOSECONDS), subscriber, startNanos)
        } catch (@Suppress("SwallowedException") expired: TimeoutException) {
            DraftResult.Failed(DraftFailureCode.TIMEOUT)
        } catch (@Suppress("SwallowedException") interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            DraftResult.Failed(DraftFailureCode.INTERRUPTED)
        } catch (@Suppress("SwallowedException") failed: ExecutionException) {
            transportVerdict(subscriber)
        } catch (@Suppress("SwallowedException") cancelled: CancellationException) {
            transportVerdict(subscriber)
        }
    }

    /**
     * What a completed exchange means: the oversized 2xx body the subscriber
     * published on its own future first (429 is the runtime's own refusal, any
     * other non-2xx — a redirect included — is an endpoint that did not serve
     * the attempt), and a 2xx body that fit goes to the decoder with the
     * request's own source language and the D1 token cap. The subscriber never
     * runs for a non-2xx, so its future can only carry the cap refusal here.
     */
    private fun verdictFor(
        response: HttpResponse<ByteArray>,
        subscriber: BoundedDraftResponseSubscriber,
        startNanos: Long,
    ): DraftResult =
        when {
            responseOverflowed(subscriber) -> DraftResult.Failed(DraftFailureCode.RESPONSE_TOO_LARGE)
            response.statusCode() == STATUS_RATE_LIMITED -> DraftResult.Failed(DraftFailureCode.RATE_LIMITED)
            response.statusCode() !in 200..299 -> DraftResult.Failed(DraftFailureCode.UNAVAILABLE)
            else -> decodeVerdict(response.body(), startNanos)
        }

    /**
     * The decoder's four verdicts as the four codes they mean, produced on a
     * cancellable task: validation runs on a daemon thread of its own so a
     * decoder that stalls cannot hold the attempt, or the lease, open past the
     * budget. A reading before the task is handed off keeps a spent budget from
     * submitting it at all. The task is then waited on only for what a fresh
     * reading, taken immediately before the wait and inside the cancellation
     * cleanup, still leaves; a budget that closed during the hand-off is spent
     * before any wait begins, and the cleanup cancels a decoder that already
     * started. A wait that ends first — by expiry, or by the caller's interrupt,
     * which is put back before it is reported — ends the attempt as
     * [DraftFailureCode.TIMEOUT] or [DraftFailureCode.INTERRUPTED] and cancels
     * the task with an interrupt, cancelling a finished task changing nothing.
     * Cancellation is requested under the lease. A running decoder can continue
     * until it observes the interrupt or finishes. If decoding throws before
     * settlement, the attempt propagates the cause.
     */
    private fun decodeVerdict(body: ByteArray, startNanos: Long): DraftResult {
        val remainingNanos = timeout.toNanos() - (nanoTime() - startNanos)
        if (remainingNanos <= 0L) {
            return DraftResult.Failed(DraftFailureCode.TIMEOUT)
        }
        val decoderPool = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "draft-decode").apply { isDaemon = true }
        }
        val task = decoderPool.submit(Callable { decodeResponse(body, DraftLanguage.RUSSIAN, TOKEN_CAP) })
        return try {
            try {
                // Re-measure the budget with a fresh reading now that the task
                // is handed off: the wait is for what the single start reading
                // still leaves, so a budget that closed during the hand-off is
                // spent before any wait begins, and the finally below cancels a
                // decoder that already started rather than waiting on it.
                val waitNanos = timeout.toNanos() - (nanoTime() - startNanos)
                if (waitNanos <= 0L) {
                    DraftResult.Failed(DraftFailureCode.TIMEOUT)
                } else when (val decoded = task.get(waitNanos, TimeUnit.NANOSECONDS)) {
                    is DraftDecodeResult.Card -> DraftResult.Success(decoded.cardJson, provenance())
                    DraftDecodeResult.UnsupportedPhrase -> DraftResult.Failed(DraftFailureCode.UNSUPPORTED_PHRASE)
                    DraftDecodeResult.OutputLimit -> DraftResult.Failed(DraftFailureCode.OUTPUT_LIMIT)
                    DraftDecodeResult.InvalidOutput -> DraftResult.Failed(DraftFailureCode.INVALID_OUTPUT)
                }
            } catch (@Suppress("SwallowedException") expired: TimeoutException) {
                DraftResult.Failed(DraftFailureCode.TIMEOUT)
            } catch (@Suppress("SwallowedException") interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                DraftResult.Failed(DraftFailureCode.INTERRUPTED)
            } catch (failed: ExecutionException) {
                throw failed.cause ?: failed
            }
        } finally {
            // Request interruption and executor shutdown while holding the lease.
            // A running decoder must cooperate with interruption to stop early.
            task.cancel(true)
            decoderPool.shutdownNow()
        }
    }

    /**
     * What a failed exchange means: an oversized response the subscriber already
     * published on its own body future outranks the transport error the JDK
     * surfaces alongside it — the subscriber completes that future before it
     * cancels the subscription precisely so that this ordering is fixed — and
     * anything else is an endpoint that did not answer.
     */
    private fun transportVerdict(subscriber: BoundedDraftResponseSubscriber): DraftResult =
        if (responseOverflowed(subscriber)) {
            DraftResult.Failed(DraftFailureCode.RESPONSE_TOO_LARGE)
        } else {
            DraftResult.Failed(DraftFailureCode.UNAVAILABLE)
        }

    /**
     * Whether the body future's own outcome is the cap refusal. `getNow` reports
     * a failed future as a [CompletionException] and a cancelled one as a
     * [CancellationException], and the subscriber's refusal is what it publishes
     * before it cancels its own subscription, so the cause chain is where the
     * verdict lives.
     */
    private fun responseOverflowed(subscriber: BoundedDraftResponseSubscriber): Boolean =
        try {
            subscriber.getBody().toCompletableFuture().getNow(EMPTY_BODY)
            false
        } catch (@Suppress("SwallowedException") failed: CompletionException) {
            generateSequence<Throwable>(failed.cause ?: failed) { it.cause }
                .any { it is DraftResponseTooLargeException }
        } catch (@Suppress("SwallowedException") cancelled: CancellationException) {
            false
        }

    /**
     * The last word on every outcome (Task 3): interruption first, then expiry,
     * and only then the candidate the transport or the decoder produced. An
     * attempt whose decode ran past the budget, and one the caller interrupted
     * mid-decode, end as [DraftFailureCode.TIMEOUT] and
     * [DraftFailureCode.INTERRUPTED] instead of publishing a result that arrived
     * too late to mean anything.
     */
    private fun settle(startNanos: Long, candidate: DraftResult): DraftResult =
        when {
            Thread.currentThread().isInterrupted -> DraftResult.Failed(DraftFailureCode.INTERRUPTED)
            nanoTime() - startNanos >= timeout.toNanos() -> DraftResult.Failed(DraftFailureCode.TIMEOUT)
            else -> candidate
        }

    /** The run this draft came from: the fixed runtime label plus the two configured names. */
    private fun provenance(): DraftProvenance = DraftProvenance(RUNTIME, config.model, config.promptVersion)

    companion object {
        /** The runtime label a draft reports: the owner's Mac Studio LAN runtime (D1). */
        private const val RUNTIME = "mac-studio"

        /** The D1 per-attempt completion-token cap, reasoning and answer alike. */
        private const val TOKEN_CAP = 16_000

        /** The D1 response limit: 1 MiB, which is also the cap the decoder reads a body up to. */
        private const val MAX_RESPONSE_BYTES = 1_048_576

        private const val STATUS_RATE_LIMITED = 429

        private const val JSON_MEDIA_TYPE = "application/json"

        /** What a non-2xx body is replaced with: the empty array, never the bytes. */
        private val EMPTY_BODY = ByteArray(0)
    }
}
