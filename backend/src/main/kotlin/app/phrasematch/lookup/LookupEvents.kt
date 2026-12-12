package app.phrasematch.lookup

import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupStreamError
import java.io.IOException
import java.util.UUID

/**
 * The semantic stream events a lookup produces (§4), as [LookupService]
 * emits them — before anyone turns them into `event:`/`data:` frames. Each
 * case is exactly one §4 event name and payload:
 *
 * - [Accepted] is `accepted` with `{requestId}`: the first event of every
 *   started lookup, whatever follows it.
 * - [Preview] is `preview`, on a miss only, at most once, and only after the
 *   service has validated it against the §3 field rules — what §6 calls the
 *   "first valid preview" of a cold lookup.
 * - [Complete] is `complete`: the persisted card and what served it. A
 *   stored hit goes straight from accepted to complete with no preview.
 * - [Error] is `lookup_error`: the terminal failure of an open stream, with
 *   the code, message, and retry behavior the code carries (§4).
 *
 * [Complete] and [Error] are the terminal events: a lookup that runs to a
 * decision emits exactly one of them, and nothing after it.
 */
sealed interface LookupEvent {
    /** `accepted` — `{requestId}`, the lookup is in progress. */
    data class Accepted(val requestId: UUID) : LookupEvent

    /** `preview` — the provisional interpretation, labeled provisional by the client. */
    data class Preview(val preview: LookupPreview) : LookupEvent

    /** `complete` — the persisted card and `stored` or `generated`. */
    data class Complete(val complete: LookupComplete) : LookupEvent

    /** `lookup_error` — the terminal failure frame. */
    data class Error(val error: LookupStreamError) : LookupEvent
}

/**
 * Where a [LookupService] run sends its events. The sink is called on the
 * lookup's own thread, in event order, and is expected to make each event
 * visible (a transport sink flushes its frame) before returning.
 *
 * Throwing from [emit] means the stream is broken — the reader disconnected,
 * or the write failed. That is the only signal the service needs: it stops,
 * and §4 decides what the data does next ("if a failed send aborts the
 * request before persistence, there is no history entry"; a break after the
 * commit leaves the completed lookup persisted). A sink must not throw after
 * it has already delivered an event the client acted on and then pretend
 * nothing happened.
 *
 * The failure may arrive checked: a sink backed by a socket or a servlet
 * response reports a client that went away as [IOException] (`Broken pipe`),
 * and [emit] declares it so such a sink can surface its own transport failure
 * instead of inventing a wrapper. A transport sink is therefore expected to
 * let its write failures through, checked or not, and [LookupService] treats
 * every one of them as this stream being broken — no event it raises is
 * swallowed into a success, and none escapes a lookup that already decided what
 * its data does.
 */
fun interface LookupEventSink {
    /** Deliver [event]; a failure — [IOException] or any unchecked failure — ends the stream. */
    @Throws(IOException::class)
    fun emit(event: LookupEvent)
}
