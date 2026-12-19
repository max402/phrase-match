package app.phrasematch.provider.live

import java.io.IOException
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow

/**
 * The one failure of the bounded draft response body (T-018): the response
 * ran past the configured cap. The message is fixed and carries neither the
 * cap, the byte count reached, nor any response text, and the cause is
 * deliberately absent — so the failure report, and any log line built from
 * it, leaks nothing about the model's output (AC4).
 */
internal class DraftResponseTooLargeException : IOException("Draft response exceeds the configured size limit.")

/**
 * The draft response body subscriber (T-018): buffers at most [maxBytes]
 * bytes of one HTTP response, completes [getBody] with the exact byte array
 * at end of stream, and fails with [DraftResponseTooLargeException] at the
 * first byte over the cap.
 *
 * Demand is incremental: one delivery is requested at a time — [onSubscribe]
 * and each consumed [onNext] request exactly one more — so a stalled or
 * oversized reply costs at most one in-flight delivery beyond the cap. The
 * JDK hands [onNext] a list of buffers per delivery; the whole delivery is
 * measured before any of it is copied: a delivery that would carry the
 * response past [maxBytes] fails the body and cancels the subscription
 * without copying a single byte of it (AC2), while exactly [maxBytes] bytes
 * across any number of buffers is the exact body (AC1). The measurement
 * compares each buffer with the bytes still unused instead of summing the
 * delivery, so a delivery that itself measures more than Int.MAX_VALUE bytes
 * is caught as an overflow rather than wrapping to a negative. A failure the
 * producer callbacks publish reaches [getBody] before the subscription is
 * cancelled — cancelling the JDK's own subscription can synchronously fail
 * the exchange with its own transport error (JDK 21 HTTP/1.1), and publishing
 * first keeps this subscriber's classification the body future's outcome,
 * which is what the adapter (#40) must consult when classifying a failed
 * send.
 *
 * [cancel] is the adapter's disposal hook — the attempt deadline, a busy
 * rejection, or a failed send calls it. It is safe from any thread at any
 * point of the lifecycle: a [cancel] that arrives before [onSubscribe] still
 * cancels the subscription when it registers, and a [cancel] after a
 * terminal event is a no-op, so no ordering can leave an active subscription
 * behind (AC3). A producer [onError] fails [getBody] with a fresh
 * [IOException] whose message is fixed and which carries no cause and no
 * suppressed exception: the producer's own throwable, any of whose message,
 * cause chain, or suppressed exceptions can hold response text, is dropped
 * (AC4). The buffered bytes are released on every failure and on
 * cancellation, and the terminal outcome — completion, failure, or
 * cancellation of [getBody] — happens exactly once, however the producer,
 * the error path, and [cancel] interleave.
 *
 * Status mapping, redirects, request serialization, and the whole-attempt
 * deadline are out of this class's scope; the adapter (#40) owns them.
 */
internal class BoundedDraftResponseSubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray> {

    companion object {
        // The producer failure the body future sees: fixed, content-free,
        // with no producer throwable attached — message, cause, and
        // suppressed exceptions of the producer's own error can all carry
        // response text (AC4).
        private const val PRODUCER_FAILURE_MESSAGE = "Draft response body failed."
    }

    private val body = CompletableFuture<ByteArray>()

    // Every field below is guarded by this instance's monitor: the JDK
    // delivers the subscriber callbacks on a transport thread while
    // [cancel] runs on the attempt's own thread.
    private var buffered: ByteArray? = ByteArray(0)
    private var totalBytes = 0
    private var subscription: Flow.Subscription? = null
    private var terminated = false

    init {
        require(maxBytes >= 0) { "The draft response cap must not be negative." }
    }

    override fun getBody(): CompletableFuture<ByteArray> = body

    /**
     * Cancels the response from the caller's side: [getBody] is cancelled,
     * the buffered bytes are released, and the subscription is cancelled —
     * now if it has arrived, or at registration if it has not (AC3). A call
     * after any terminal event changes nothing; the outcome stands exactly
     * once.
     */
    fun cancel() {
        synchronized(this) {
            if (terminated) {
                return
            }
            terminated = true
            subscription?.cancel()
            releaseBuffer()
            body.cancel(false)
        }
    }

    override fun onSubscribe(subscription: Flow.Subscription) {
        synchronized(this) {
            if (terminated) {
                // The cancellation — or another terminal event — won the
                // race against the registration: cancel the subscription
                // now so it can never deliver another byte (AC3).
                subscription.cancel()
                return
            }
            this.subscription = subscription
            subscription.request(1L)
        }
    }

    override fun onNext(items: List<ByteBuffer>) {
        synchronized(this) {
            if (terminated) {
                return
            }
            // Measure the whole delivery first: the JDK publishes a list of
            // buffers per call, and the first buffer that would carry the
            // response past the cap fails the body before a single byte of
            // the delivery is copied (AC2). The buffers' positions are left
            // untouched.
            var delivered = 0
            for (buffer in items) {
                val remaining = buffer.remaining()
                // The unused budget carries the comparison, never a running
                // sum: one delivery can measure more than Int.MAX_VALUE
                // bytes, and `delivered + remaining` would then wrap to a
                // negative and let the oversized delivery into the copy loop
                // below. The budget cannot wrap: totalBytes never exceeds
                // maxBytes, and delivered grows only while within the budget.
                if (remaining > maxBytes - totalBytes - delivered) {
                    terminateWith(DraftResponseTooLargeException())
                    return
                }
                delivered += remaining
            }
            val required = totalBytes + delivered
            var storage = checkNotNull(buffered)
            if (required > storage.size) {
                val capacity = maxOf(required.toLong(), storage.size.toLong() * 2)
                    .coerceAtMost(maxBytes.toLong()).toInt()
                storage = storage.copyOf(capacity)
                buffered = storage
            }
            var offset = totalBytes
            for (buffer in items) {
                val length = buffer.remaining()
                buffer.get(storage, offset, length)
                offset += length
            }
            totalBytes = required
            // One further delivery only after the whole list succeeded.
            subscription?.request(1L)
        }
    }

    override fun onError(error: Throwable) {
        synchronized(this) {
            if (terminated) {
                return
            }
            // The producer's throwable is dropped, not forwarded: its
            // message, cause, and suppressed exceptions can each carry
            // response text into getBody (AC4). A fresh content-free
            // IOException is reported instead; the subscription is cancelled
            // defensively so no terminal ordering can leave an active
            // subscription behind.
            terminateWith(IOException(PRODUCER_FAILURE_MESSAGE))
        }
    }

    override fun onComplete() {
        synchronized(this) {
            if (terminated) {
                return
            }
            terminated = true
            val storage = checkNotNull(buffered)
            val result = if (storage.size == totalBytes) storage else storage.copyOf(totalBytes)
            releaseBuffer()
            body.complete(result)
        }
    }

    /**
     * Ends the body with [failure]: releases the buffered bytes, completes
     * [getBody] exceptionally, and only then cancels the subscription.
     *
     * The completion precedes the cancellation deliberately: cancelling the
     * JDK's own subscription can, on JDK 21 HTTP/1.1, synchronously fail the
     * exchange with a generic IOException while the body future is still
     * pending. A subscriber that cancels first loses that race, and the
     * adapter would see a transport failure where it must classify the
     * oversized response. Publishing [failure] first pins it as the future's
     * outcome; a cancellation error the JDK surfaces afterwards cannot
     * replace it. When classifying a failed HTTP send, #40 must therefore
     * consult this subscriber's completed body future rather than the
     * exchange's own error.
     */
    private fun terminateWith(failure: Throwable) {
        terminated = true
        releaseBuffer()
        body.completeExceptionally(failure)
        subscription?.cancel()
    }

    private fun releaseBuffer() {
        buffered = null
    }
}
