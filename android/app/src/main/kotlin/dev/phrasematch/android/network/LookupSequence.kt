package dev.phrasematch.android.network

import dev.phrasematch.android.contract.LookupEvent

/** The single protocol-failure type of an SSE lookup stream, thrown by
 *  both the frame-decoding boundary and the order guard: [SseParser]
 *  raises it for a line whose UTF-8 is malformed, [SseFrame.decodeEvent]
 *  raises it for a known event whose payload WireJson rejects (wrapping
 *  the serialization failure as [cause]), and [LookupSequence.accept]
 *  raises it for an invalid event order. The stream followed a contract
 *  event that the order rules forbid: a duplicate or late `accepted`, a
 *  `preview` before the first `accepted` or a second one, or a terminal
 *  event ([LookupEvent.Complete] / [LookupEvent.LookupError]) out of
 *  position or twice. Unknown event names never reach the guard —
 *  WireJson.decodeEvent answers null for them and the caller skips them —
 *  so an order violation always names a contract event. */
class SseProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The stream reached EOF before any terminal event arrived (an empty
 *  stream, or one that stopped after `accepted` or after `preview`). This
 *  is a distinct outcome from [SseProtocolException]: the frames seen so
 *  far were in a valid order, the stream was simply interrupted. */
class SseIncompleteException(message: String) : Exception(message)

/** Sequence guard for one lookup stream (GH-58/5, extracted from #77).
 *
 *  The contract's order rules: exactly one initial `accepted`, then at most
 *  one `preview`, then exactly one terminal event — `complete` on success,
 *  `lookup_error` on failure — which must be the last frame. Events arrive
 *  already decoded by WireJson; unknown event names are filtered to null
 *  there and are never presented to this guard.
 *
 *  An invalid frame or order throws [SseProtocolException] at the offending
 *  event, before any terminal result can be emitted ([isTerminal] stays
 *  false). EOF without a terminal event throws [SseIncompleteException]
 *  from [finish], keeping the interrupted-stream outcome distinct from a
 *  protocol failure. After a terminal event [finish] returns cleanly and
 *  [isTerminal] stays true; frames accepted after the terminal event are
 *  protocol failures. */
class LookupSequence {

    private enum class Stage {
        /** Nothing seen yet: only `accepted` is valid. */
        EXPECT_ACCEPTED,

        /** `accepted` seen: `preview` or a terminal event is valid. */
        OPEN,

        /** `accepted` and one `preview` seen: only a terminal event. */
        PREVIEWED,

        /** Terminal event seen; the stream is complete. */
        TERMINAL,
    }

    private var stage = Stage.EXPECT_ACCEPTED

    /** True once a terminal event (`complete` or `lookup_error`) has been
     *  accepted and passed the order rules. */
    val isTerminal: Boolean
        get() = stage == Stage.TERMINAL

    /** Presents one decoded event in stream order. Throws
     *  [SseProtocolException] when the event's position violates the order
     *  rules; the stage does not advance on a rejected event. */
    fun accept(event: LookupEvent) {
        when (event) {
            is LookupEvent.Accepted -> {
                if (stage != Stage.EXPECT_ACCEPTED) {
                    throw SseProtocolException(
                        "accepted must be the first event of the stream; got a second accepted at $stage"
                    )
                }
                stage = Stage.OPEN
            }

            is LookupEvent.Preview -> {
                if (stage != Stage.OPEN) {
                    throw SseProtocolException(
                        "preview must follow the first accepted and appear at most once; got a preview at $stage"
                    )
                }
                stage = Stage.PREVIEWED
            }

            is LookupEvent.Complete, is LookupEvent.LookupError -> {
                if (stage != Stage.OPEN && stage != Stage.PREVIEWED) {
                    throw SseProtocolException(
                        "the terminal event must follow accepted (and at most one preview) exactly once; " +
                            "got a terminal event at $stage"
                    )
                }
                stage = Stage.TERMINAL
            }
        }
    }

    /** Signals EOF. Returns cleanly when the stream ended on a terminal
     *  event; otherwise throws [SseIncompleteException] — the stream was
     *  interrupted before its terminal event, which is not a protocol
     *  failure. */
    fun finish() {
        if (stage != Stage.TERMINAL) {
            throw SseIncompleteException(
                "the stream ended before a terminal event (complete or lookup_error); last stage: $stage"
            )
        }
    }
}