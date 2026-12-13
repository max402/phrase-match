package app.phrasematch.provider.live

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow

/**
 * T-018's pinned suite for the bounded draft response body subscriber.
 * Everything runs against a controlled [Flow.Subscription] that records the
 * demand and the cancellations — no network, no transport, no threads: the
 * subscriber callbacks are invoked directly, in the orders the ticket names.
 *
 * The suite proves the four acceptance criteria: exactly the cap is the exact
 * body across several buffers (AC1), the first byte over the cap fails the
 * body and cancels the subscription without copying the offending buffer
 * (AC2), a cancellation before or after the subscription registers cannot
 * leave an active subscription behind (AC3), and every terminal outcome and
 * error the subscriber produces carries no response text (AC4).
 */
class BoundedDraftResponseSubscriberTest {

    /** Records every [request] and counts every [cancel]; drives nothing by itself. */
    private class ControlledSubscription : Flow.Subscription {
        val requested = mutableListOf<Long>()
        var cancelCount = 0

        override fun request(n: Long) {
            requested += n
        }

        override fun cancel() {
            cancelCount++
        }
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private fun bufferOf(vararg bytes: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })

    private fun filledBuffer(size: Int, fill: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(size) { fill.toByte() })

    /** The completed body, or the future's failure cause thrown unwrapped. */
    private fun completedBody(future: CompletableFuture<ByteArray>): ByteArray =
        try {
            future.get()
        } catch (failure: ExecutionException) {
            throw checkNotNull(failure.cause)
        }

    /** Pins the overflow failure's type, its fixed message, and its emptiness (AC4). */
    private fun assertTooLarge(future: CompletableFuture<ByteArray>): DraftResponseTooLargeException {
        val cause = checkNotNull(assertThrows(ExecutionException::class.java) { future.get() }.cause)
        assertTrue(cause is DraftResponseTooLargeException, "expected DraftResponseTooLargeException, got $cause")
        val tooLarge = cause as DraftResponseTooLargeException
        assertEquals("Draft response exceeds the configured size limit.", tooLarge.message)
        assertNull(tooLarge.cause, "the cause chain must not carry the response out")
        assertTrue(tooLarge.suppressed.isEmpty())
        return tooLarge
    }

    // ── AC1: exactly the cap is accepted ────────────────────────────────────

    @Test
    fun `exactly the cap across several buffers is the exact body`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2, 3))
        subscriber.onNext(bufferOf(4, 5, 6))
        subscriber.onNext(bufferOf(7, 8))
        subscriber.onComplete()

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), completedBody(subscriber.getBody()))

        // Incremental demand: one buffer at a time, one per delivery, none extra.
        assertEquals(listOf(1L, 1L, 1L, 1L), subscription.requested)
        assertEquals(0, subscription.cancelCount)
    }

    @Test
    fun `one byte under the cap is the exact body`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2, 3))
        subscriber.onNext(bufferOf(4, 5, 6, 7))
        subscriber.onComplete()

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7), completedBody(subscriber.getBody()))
        assertEquals(listOf(1L, 1L, 1L), subscription.requested)
        assertEquals(0, subscription.cancelCount)
    }

    @Test
    fun `an empty body completes with an empty array`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onComplete()

        assertArrayEquals(ByteArray(0), completedBody(subscriber.getBody()))
        assertEquals(0, subscription.cancelCount)
    }

    @Test
    fun `a zero cap accepts only the empty body`() {
        val empty = BoundedDraftResponseSubscriber(0)
        empty.onSubscribe(ControlledSubscription())
        empty.onComplete()
        assertArrayEquals(ByteArray(0), completedBody(empty.getBody()))

        val overflowing = BoundedDraftResponseSubscriber(0)
        overflowing.onSubscribe(ControlledSubscription())
        overflowing.onNext(bufferOf(1))
        assertTooLarge(overflowing.getBody())
    }

    @Test
    fun `a negative cap is rejected at construction`() {
        assertThrows(IllegalArgumentException::class.java) { BoundedDraftResponseSubscriber(-1) }
    }

    @Test
    fun `one mebibyte is the exact body`() {
        // The ticket's example at the production cap: 1,048,576 bytes across
        // three buffers, every byte preserved.
        val cap = 1_048_576
        val subscriber = BoundedDraftResponseSubscriber(cap)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(filledBuffer(500_000, 0x61))
        subscriber.onNext(filledBuffer(500_000, 0x62))
        subscriber.onNext(filledBuffer(cap - 1_000_000, 0x63))
        subscriber.onComplete()

        val expected = ByteArray(cap) { i ->
            when {
                i < 500_000 -> 0x61
                i < 1_000_000 -> 0x62
                else -> 0x63
            }.toByte()
        }
        assertArrayEquals(expected, completedBody(subscriber.getBody()))
        assertEquals(4, subscription.requested.size)
        assertTrue(subscription.requested.all { it == 1L })
    }

    // ── AC2: overflow cancels without copying the offending bytes ───────────

    @Test
    fun `the first byte over the cap fails the body and cancels once`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2, 3, 4, 5, 6, 7, 8))
        val offending = bufferOf(9, 10, 11, 12)
        subscriber.onNext(offending)

        assertTooLarge(subscriber.getBody())

        // The offending buffer was never copied: its position did not move.
        // The buffers before it were consumed to the cap.
        assertEquals(4, offending.remaining())
        assertEquals(0, offending.position())
        // Demand for the first buffer and for the next one after it; the
        // failing buffer is never followed by more demand.
        assertEquals(listOf(1L, 1L), subscription.requested)
        assertEquals(1, subscription.cancelCount)
    }

    @Test
    fun `a buffer straddling the cap is never copied`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        val straddling = filledBuffer(12, 0x7F)
        subscriber.onNext(straddling)

        assertTooLarge(subscriber.getBody())

        assertEquals(12, straddling.remaining())
        assertEquals(0, straddling.position())
        assertEquals(listOf(1L), subscription.requested)
        assertEquals(1, subscription.cancelCount)
    }

    @Test
    fun `one mebibyte is accepted and the next byte fails`() {
        // The ticket's example end to end: 1,048,576 received bytes, then the
        // next byte — DraftResponseTooLargeException and cancellation, the
        // offending single byte left uncopied.
        val cap = 1_048_576
        val subscriber = BoundedDraftResponseSubscriber(cap)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(filledBuffer(500_000, 0x61))
        subscriber.onNext(filledBuffer(500_000, 0x62))
        subscriber.onNext(filledBuffer(cap - 1_000_000, 0x63))
        val nextByte = bufferOf(0x64)
        subscriber.onNext(nextByte)

        assertTooLarge(subscriber.getBody())

        assertEquals(1, nextByte.remaining())
        assertEquals(1, subscription.cancelCount)
    }

    @Test
    fun `the overflow outcome is not repeated by later terminal events`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(filledBuffer(9, 0x41))
        val first = checkNotNull(assertThrows(ExecutionException::class.java) { subscriber.getBody().get() }.cause)

        // A late error, completion, cancellation, and delivery all stand aside.
        subscriber.onError(IOException("late"))
        subscriber.onComplete()
        subscriber.cancel()
        val late = filledBuffer(4, 0x42)
        subscriber.onNext(late)

        assertSame(first, checkNotNull(assertThrows(ExecutionException::class.java) { subscriber.getBody().get() }.cause))
        assertEquals(1, subscription.cancelCount)
        assertEquals(4, late.remaining())
    }

    // ── AC3: cancellation can never leave an active subscription ────────────

    @Test
    fun `cancel before subscribe cancels the subscription when it arrives`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        subscriber.cancel()
        assertTrue(subscriber.getBody().isCancelled)

        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)

        assertEquals(1, subscription.cancelCount)
        assertTrue(subscription.requested.isEmpty(), "a cancelled subscription is never given demand")

        // Late deliveries after the cancellation change nothing.
        subscriber.onNext(bufferOf(1, 2))
        subscriber.onComplete()
        subscriber.onError(IOException("late"))
        assertTrue(subscriber.getBody().isCancelled)
        assertEquals(1, subscription.cancelCount)
    }

    @Test
    fun `cancel after subscribe cancels the active subscription exactly once`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2, 3))

        subscriber.cancel()
        subscriber.cancel()

        assertTrue(subscriber.getBody().isCancelled)
        assertEquals(1, subscription.cancelCount)
        // The demand from onSubscribe and from the consumed delivery stands;
        // the cancellation adds none, and the late delivery below adds none.
        assertEquals(listOf(1L, 1L), subscription.requested)

        val late = filledBuffer(4, 0x43)
        subscriber.onNext(late)
        assertEquals(4, late.remaining(), "a cancelled subscriber copies nothing more")
        assertEquals(1, subscription.cancelCount)
    }

    @Test
    fun `cancel after completion is a no-op on the completed body`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2))
        subscriber.onComplete()
        val body = subscriber.getBody()

        subscriber.cancel()

        assertArrayEquals(byteArrayOf(1, 2), completedBody(body))
        assertEquals(0, subscription.cancelCount)
    }

    // ── the producer error ──────────────────────────────────────────────────

    @Test
    fun `a producer error fails the body exactly once with the producer error`() {
        val subscriber = BoundedDraftResponseSubscriber(8)
        val subscription = ControlledSubscription()
        subscriber.onSubscribe(subscription)
        subscriber.onNext(bufferOf(1, 2, 3))
        val failure = IOException("producer failed")
        subscriber.onError(failure)

        // The terminal outcome is the producer's error, exactly once: later
        // errors, completion, cancellation, and delivery cannot replace it.
        subscriber.onError(IOException("second"))
        subscriber.onComplete()
        subscriber.cancel()
        subscriber.onNext(bufferOf(4, 5))

        val cause = checkNotNull(assertThrows(ExecutionException::class.java) { subscriber.getBody().get() }.cause)
        assertSame(failure, cause)
        // The terminal outcome leaves no active subscription behind.
        assertEquals(1, subscription.cancelCount)
    }

    // ── AC4: no response text in any outcome ────────────────────────────────

    @Test
    fun `the overflow failure and its representation carry no response text`() {
        // Fragments that cannot occur in the fixed message or class name.
        val secret = "ZZQX-secret-token-7391".toByteArray(Charsets.UTF_8)
        val subscriber = BoundedDraftResponseSubscriber(8)
        subscriber.onSubscribe(ControlledSubscription())
        // The whole secret is over the cap: the offending buffer holds it.
        subscriber.onNext(ByteBuffer.wrap(secret))

        val tooLarge = assertTooLarge(subscriber.getBody())
        for (fragment in listOf("ZZQX", "secret", "token", "7391")) {
            assertFalse(checkNotNull(tooLarge.message).contains(fragment), "'$fragment' leaked into ${tooLarge.message}")
            assertFalse(tooLarge.toString().contains(fragment), "'$fragment' leaked into $tooLarge")
        }
    }

    @Test
    fun `the cancellation carries no response text`() {
        val subscriber = BoundedDraftResponseSubscriber(64)
        subscriber.onSubscribe(ControlledSubscription())
        subscriber.onNext(ByteBuffer.wrap("secret draft answer".toByteArray(Charsets.UTF_8)))
        subscriber.cancel()

        val cancellation = assertThrows(java.util.concurrent.CancellationException::class.java) {
            subscriber.getBody().get()
        }
        assertNull(cancellation.message, "the cancellation must not carry the response out")
    }
}