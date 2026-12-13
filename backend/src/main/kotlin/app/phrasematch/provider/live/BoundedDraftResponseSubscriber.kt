package app.phrasematch.provider.live

import java.io.ByteArrayOutputStream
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
 * Demand is incremental: one buffer is requested at a time — [onSubscribe]
 * and each consumed [onNext] request exactly one more — so a stalled or
 * oversized reply costs at most one in-flight buffer beyond the cap. [onNext]
 * counts a buffer's bytes before copying any of them: a buffer that would
 * carry the response past [maxBytes] fails the body and cancels the
 * subscription without copying a single one of its bytes (AC2), while
 * exactly [maxBytes] bytes across any number of buffers is the exact body
 * (AC1).
 *
 * [cancel] is the adapter's disposal hook — the attempt deadline, a busy
 * rejection, or a failed send calls it. It is safe from any thread at any
 * point of the lifecycle: a [cancel] that arrives before [onSubscribe] still
 * cancels the subscription when it registers, and a [cancel] after a
 * terminal event is a no-op, so no ordering can leave an active subscription
 * behind (AC3). The buffered bytes are released on every failure and on
 * cancellation, and the terminal outcome — completion, failure, or
 * cancellation of [getBody] — happens exactly once, however the producer,
 * the error path, and [cancel] interleave.
 *
 * Status mapping, redirects, request serialization, and the whole-attempt
 * deadline are out of this class's scope; the adapter (#40) owns them.
 */
internal class BoundedDraftResponseSubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray> {

    private val body = CompletableFuture<ByteArray>()

    // Every field below is guarded by this instance's monitor: the JDK
    // delivers the subscriber callbacks on a transport thread while
    // [cancel] runs on the attempt's own thread.
    private var buffered: ByteArrayOutputStream? = ByteArrayOutputStream()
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

    override fun onNext(item: ByteBuffer) {
        synchronized(this) {
            if (terminated) {
                return
            }
            val remaining = item.remaining()
            if (remaining > maxBytes - totalBytes) {
                // The first byte over the cap is in this buffer: fail and
                // cancel without copying any of it (AC2). The buffer's
                // position is left untouched.
                terminateWith(DraftResponseTooLargeException())
                return
            }
            val chunk = ByteArray(remaining)
            item.get(chunk)
            checkNotNull(buffered).write(chunk)
            totalBytes += remaining
            subscription?.request(1L)
        }
    }

    override fun onError(error: Throwable) {
        synchronized(this) {
            if (terminated) {
                return
            }
            // The producer's own error is passed through untouched; the
            // subscription is cancelled defensively so no terminal ordering
            // can leave an active subscription behind.
            terminateWith(error)
        }
    }

    override fun onComplete() {
        synchronized(this) {
            if (terminated) {
                return
            }
            terminated = true
            val result = checkNotNull(buffered).toByteArray()
            releaseBuffer()
            body.complete(result)
        }
    }

    /** Ends the body with [failure], cancelling the subscription and releasing the buffered bytes. */
    private fun terminateWith(failure: Throwable) {
        terminated = true
        subscription?.cancel()
        releaseBuffer()
        body.completeExceptionally(failure)
    }

    private fun releaseBuffer() {
        buffered = null
    }
}