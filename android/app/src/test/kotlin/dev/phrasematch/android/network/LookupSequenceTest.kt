package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.PreviewEvent
import dev.phrasematch.android.contract.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** GH-58/5: the lookup stream's sequence guard, extracted from #77. Every
 *  acceptance criterion maps to a test here:
 *  - AC1 the three original wire fixtures satisfy the guard end to end when
 *    their bytes go through [SseParser] and WireJson, at any chunking —
 *    including byte by byte, where the terminal only becomes true on the
 *    final frame's dispatch
 *    (fixtureStreamsSatisfyTheGuardEndToEnd,
 *    byteByByteFixtureStreamReachesTerminalInOrder);
 *  - AC3 invalid event order is rejected with [SseProtocolException] at the
 *    offending event, before any terminal result is emitted — duplicate
 *    accepted, duplicate or early preview, misplaced or second terminal
 *    (the *Rejected* tests);
 *  - AC4 EOF before a terminal throws [SseIncompleteException], a distinct
 *    type from the protocol failure
 *    (eofBeforeTerminal*, finishAfterTerminal*). */
class LookupSequenceTest {

    // ---- AC1 + AC3: the fixtures satisfy the guard end to end ---------------

    @Test
    fun fixtureStreamsSatisfyTheGuardEndToEnd() {
        // generated.sse: accepted -> preview -> complete.
        val generated = runStream("wire/generated.sse")
        assertEquals(
            listOf(
                LookupEvent.Accepted::class.java,
                LookupEvent.Preview::class.java,
                LookupEvent.Complete::class.java,
            ),
            generated.events.map { it::class.java },
        )
        assertTrue(generated.sequence.isTerminal)
        generated.sequence.finish() // EOF on a terminal event is clean.

        // stored.sse: accepted -> complete, no preview.
        val stored = runStream("wire/stored.sse")
        assertEquals(
            listOf(LookupEvent.Accepted::class.java, LookupEvent.Complete::class.java),
            stored.events.map { it::class.java },
        )
        assertTrue(stored.sequence.isTerminal)
        stored.sequence.finish()

        // error.sse: accepted -> lookup_error, the non-retryable terminal.
        val errored = runStream("wire/error.sse")
        assertEquals(
            listOf(LookupEvent.Accepted::class.java, LookupEvent.LookupError::class.java),
            errored.events.map { it::class.java },
        )
        assertTrue(errored.sequence.isTerminal)
        errored.sequence.finish()
    }

    @Test
    fun byteByByteFixtureStreamReachesTerminalInOrder() {
        // The full pipeline at the harshest chunking: generated.sse fed one
        // byte at a time, every dispatched frame decoded by WireJson and
        // presented to the guard. The stream is not terminal until the
        // complete frame's blank line has arrived, and EOF afterwards is
        // clean.
        val bytes = FixtureLoader.bytes("wire/generated.sse")
        val parser = SseParser()
        val sequence = LookupSequence()

        assertFalse("a fresh sequence is not terminal", sequence.isTerminal)
        var sawAccepted = false
        var sawPreview = false
        for (byte in bytes) {
            for (frame in parser.feed(byteArrayOf(byte))) {
                val event = WireJson.decodeEvent(frame.event, frame.data) ?: continue
                sequence.accept(event)
                when (event) {
                    is LookupEvent.Accepted -> {
                        assertFalse("accepted is not terminal", sequence.isTerminal)
                        sawAccepted = true
                    }

                    is LookupEvent.Preview -> {
                        assertTrue("preview requires the accepted first", sawAccepted)
                        assertFalse("preview is not terminal", sequence.isTerminal)
                        sawPreview = true
                    }

                    else -> assertTrue("the stream is terminal now", sequence.isTerminal)
                }
            }
        }
        parser.finish()
        assertTrue(sawAccepted && sawPreview)
        assertTrue(sequence.isTerminal)
        sequence.finish() // EOF after the terminal event does not throw.
    }

    @Test
    fun unknownEventNamesAreIgnoredBeforeTheGuard() {
        // An unknown event name decodes to null in WireJson and never
        // reaches the guard: a future event between accepted and complete
        // leaves the contract order intact.
        val stream = buildString {
            append("event: accepted\n")
            append("data: {\"requestId\":\"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27\"}\n")
            append("\n")
            append("event: future_widget\n")
            append("data: {\"who\":\"knows\"}\n")
            append("\n")
            append("event: complete\n")
            append("data: ").append(fixtureData("wire/generated.sse", "complete")).append("\n")
            append("\n")
        }.toByteArray(Charsets.UTF_8)

        val frames = SseParser().feed(stream)
        assertEquals(listOf("accepted", "future_widget", "complete"), frames.map { it.event })

        val sequence = LookupSequence()
        val presented = ArrayList<LookupEvent>()
        for (frame in frames) {
            // WireJson answers null for the unknown name; the guard never
            // sees it.
            val event = WireJson.decodeEvent(frame.event, frame.data)
            if (event != null) {
                sequence.accept(event)
                presented.add(event)
            }
        }
        assertEquals(
            listOf(LookupEvent.Accepted::class.java, LookupEvent.Complete::class.java),
            presented.map { it::class.java },
        )
        assertTrue(sequence.isTerminal)
        sequence.finish()
    }

    // ---- AC3: invalid order is rejected before a terminal result ------------

    @Test
    fun duplicateAcceptedIsRejected() {
        val sequence = LookupSequence()
        sequence.accept(accepted())
        assertFalse(sequence.isTerminal)

        // A second accepted is a protocol failure, not a terminal result.
        assertProtocolFailure("duplicate accepted") { sequence.accept(accepted()) }
        assertFalse("no terminal may have been emitted", sequence.isTerminal)

        // A late accepted after a preview is the same failure.
        val withPreview = LookupSequence()
        withPreview.accept(accepted())
        withPreview.accept(preview())
        assertProtocolFailure("accepted after preview") { withPreview.accept(accepted()) }
        assertFalse(withPreview.isTerminal)
    }

    @Test
    fun duplicatePreviewIsRejected() {
        val sequence = LookupSequence()
        sequence.accept(accepted())
        sequence.accept(preview())

        // A second preview before the terminal event is a protocol failure,
        // and the stream is still not terminal.
        assertProtocolFailure("duplicate preview") { sequence.accept(preview()) }
        assertFalse(sequence.isTerminal)

        // The valid terminal still follows and completes the stream: a
        // rejected event does not advance the stage.
        sequence.accept(complete())
        assertTrue(sequence.isTerminal)
        sequence.finish()
    }

    @Test
    fun previewBeforeAcceptedIsRejected() {
        val sequence = LookupSequence()
        assertProtocolFailure("preview first") { sequence.accept(preview()) }
        assertFalse(sequence.isTerminal)
    }

    @Test
    fun terminalBeforeAcceptedIsRejected() {
        assertProtocolFailure("complete first") {
            val sequence = LookupSequence()
            sequence.accept(complete())
        }
        assertProtocolFailure("lookup_error first") {
            val sequence = LookupSequence()
            sequence.accept(lookupError())
        }
    }

    @Test
    fun secondTerminalIsRejected() {
        // accepted -> complete -> lookup_error: the terminal must be last.
        val afterComplete = LookupSequence()
        afterComplete.accept(accepted())
        afterComplete.accept(complete())
        assertTrue(afterComplete.isTerminal)
        assertProtocolFailure("second terminal after complete") { afterComplete.accept(lookupError()) }

        // accepted -> complete -> preview: a frame after the terminal is a
        // protocol failure.
        val afterTerminal = LookupSequence()
        afterTerminal.accept(accepted())
        afterTerminal.accept(lookupError())
        assertProtocolFailure("preview after terminal") { afterTerminal.accept(preview()) }
    }

    // ---- AC4: EOF before a terminal is a distinct outcome -------------------

    @Test
    fun eofBeforeTerminalIsIncompleteNotProtocolFailure() {
        // An empty stream.
        assertIncomplete("empty stream") { LookupSequence().finish() }

        // EOF after accepted.
        val afterAccepted = LookupSequence()
        afterAccepted.accept(accepted())
        assertIncomplete("EOF after accepted") { afterAccepted.finish() }

        // EOF after preview — the ticket's example.
        val afterPreview = LookupSequence()
        afterPreview.accept(accepted())
        afterPreview.accept(preview())
        assertIncomplete("EOF after preview") { afterPreview.finish() }
        assertFalse(afterPreview.isTerminal)
    }

    @Test
    fun protocolFailureAndIncompleteStreamAreDistinctOutcomes() {
        // The same prefix (accepted, then EOF) yields the incomplete-stream
        // outcome, while an invalid frame in that prefix yields the protocol
        // failure — the two exception types never overlap.
        val incomplete = try {
            val sequence = LookupSequence()
            sequence.accept(accepted())
            sequence.finish()
            fail("expected SseIncompleteException")
            null
        } catch (e: SseIncompleteException) {
            e
        }
        val protocol = try {
            val sequence = LookupSequence()
            sequence.accept(accepted())
            sequence.accept(accepted())
            fail("expected SseProtocolException")
            null
        } catch (e: SseProtocolException) {
            e
        }
        assertTrue("the outcomes must be distinguishable by type", incomplete !is SseProtocolException)
        assertTrue("the outcomes must be distinguishable by type", protocol !is SseIncompleteException)
    }

    @Test
    fun finishAfterTerminalIsCleanForBothTerminals() {
        val withComplete = LookupSequence()
        withComplete.accept(accepted())
        withComplete.accept(preview())
        withComplete.accept(complete())
        assertTrue(withComplete.isTerminal)
        withComplete.finish()

        val withLookupError = LookupSequence()
        withLookupError.accept(accepted())
        withLookupError.accept(lookupError())
        assertTrue(withLookupError.isTerminal)
        withLookupError.finish()
    }

    // ---- helpers -------------------------------------------------------------

    private class StreamRun(val sequence: LookupSequence, val events: List<LookupEvent>)

    /** Feeds a fixture through the parser and the guard at once (whole
     *  buffer), returning the presented events and the sequence. */
    private fun runStream(path: String): StreamRun {
        val frames = SseParser().feed(FixtureLoader.bytes(path))
        val sequence = LookupSequence()
        val events = ArrayList<LookupEvent>()
        for (frame in frames) {
            val event = requireNotNull(WireJson.decodeEvent(frame.event, frame.data)) {
                "$path frame ${frame.event} must decode as a contract event"
            }
            sequence.accept(event)
            events.add(event)
        }
        return StreamRun(sequence, events)
    }

    private fun accepted() = LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27")

    private fun preview() = LookupEvent.Preview(
        PreviewEvent(
            meaning = "m",
            language = "de",
            variant = CardVariant("p", "r", "c", "e"),
        )
    )

    private fun complete(): LookupEvent.Complete =
        WireJson.decodeEvent("complete", fixtureData("wire/generated.sse", "complete"))
            as LookupEvent.Complete

    private fun lookupError() = LookupEvent.LookupError(
        ApiError("unsupported_phrase", "m", false)
    )

    private fun fixtureData(path: String, eventName: String): String {
        val frames = SseParser().feed(FixtureLoader.bytes(path))
        for (frame in frames) {
            if (frame.event == eventName) return frame.data
        }
        throw AssertionError("fixture $path carries no $eventName frame")
    }

    private inline fun assertProtocolFailure(name: String, block: () -> Unit) {
        try {
            block()
            fail("expected SseProtocolException for: $name")
        } catch (expected: SseProtocolException) {
            // The order violation is reported as a protocol failure.
        }
    }

    private inline fun assertIncomplete(name: String, block: () -> Unit) {
        try {
            block()
            fail("expected SseIncompleteException for: $name")
        } catch (expected: SseIncompleteException) {
            // The interrupted stream is reported as incomplete, never as a
            // protocol failure.
        }
    }
}