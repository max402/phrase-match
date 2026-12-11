package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupAccepted
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.RequestValidator
import app.phrasematch.lookup.LookupEvent
import app.phrasematch.lookup.LookupEventSink
import app.phrasematch.lookup.LookupService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.core.task.TaskRejectedException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter

/**
 * `POST /api/v1/lookups` (§4): the public lookup route, answered with a
 * `text/event-stream` response that carries [LookupService]'s semantic events as
 * SSE frames.
 *
 * The order of the method body *is* §4's requirement that "malformed, oversized,
 * unsupported media and disallowed-origin requests fail before starting lookup":
 * the origin guard ([ApiRequestGuard], which also applies §4's body cap to the
 * bytes before anything decodes them), the media-type check, the strict decode,
 * and [RequestValidator] all answer with the §4 envelope, and only a request that
 * has passed every one of them reaches a worker, a stream, the database, or the
 * provider. A failure therefore never arrives as a half-open stream, and never
 * costs a lookup that could not produce an answer.
 *
 * **Capacity, before the stream (§6: "refuse overload rather than accumulate
 * unbounded work").** The lookup run is submitted to [streamWorkers] — the pool
 * [StreamingHttpConfiguration] also gives to MVC's async support, four workers
 * and a queue of eight — and a submission that pool refuses because it is already
 * holding [StreamingHttpConfiguration.STREAM_CAPACITY] submissions running and
 * waiting is answered there with the §4 `busy` envelope, a 503 the client may
 * retry. Submission is what admits the request: the pool refuses rather than
 * blocking the request thread waiting for a worker, so overload is a decision
 * with a status code and a retry answer instead of a queue that grows until
 * everything is slow. It happens before the emitter is returned, so a refused
 * request never opens a stream and never leaves the client waiting on one.
 *
 * **The stream.** The handler returns a [ResponseBodyEmitter] and does none of the
 * lookup work on the request thread: §6's budgets (six seconds of provider work,
 * ten seconds of stream) are longer than a request thread should be held, and the
 * point of streaming is that the answer arrives in pieces. Each frame is written
 * and flushed as one write by [SseEventWriter], so a client that reads the socket
 * as it arrives can see the `preview` frame while the provider is still working —
 * §6's "first useful result" is a byte-level property of this writer, not only a
 * property of the service's ordering.
 *
 * The emitter is the plain one, not `SseEmitter`, because §4's frames are what this
 * class writes and `SseEmitter` treats the text handed to it as an event's *data*:
 * sending one of these frames through it put `data:` in front of every line of it,
 * so the stream arrived as `data:event: accepted` — a frame wrapped inside a frame,
 * which no fixture describes and no client asked for. `ResponseBodyEmitter` writes
 * the bytes it is given and flushes them, which is all of §4's framing rule, and
 * keeps the framing in one place: [frameOf], tested against the spelling the
 * published fixtures use.
 *
 * The stream headers are set at the start of the stream task rather than in the
 * handler: that thread is the one that writes the frames, so setting them there
 * is what guarantees they are on the response before the first byte the container
 * commits, with no race against the worker's first flush — and a request refused
 * for capacity leaves them unset entirely, so its 503 envelope is a plain JSON
 * response with nothing to contradict it. §4's "no-cache headers" is
 * `no-cache, no-store, no-transform`: the body is a single-use stream, and a
 * proxy that buffered or rewrote it would delay exactly the frames the client is
 * waiting on. `charset=UTF-8` is stated rather than left to the container
 * because §4's frames are UTF-8 JSON and §4's contract examples are authored
 * text.
 *
 * **Timeout and failure.** The emitter carries
 * [StreamingHttpConfiguration.STREAM_TIMEOUT] — §6's ten seconds — as this
 * request's async timeout, the same value MVC's async support defaults to. A
 * stream whose client stopped reading and whose provider never answers is ended
 * by that timeout, which releases the worker and the generation slot the lookup
 * held (§4: "Neither outcome may leave a partially saved card or a held slot"),
 * and the client sees the end of the response before a terminal event, which is
 * §4's other defined answer: an interrupted lookup, retried explicitly. A failed
 * write is not a lookup failure at all: [LookupService] treats a sink that throws
 * as "this stream is broken", stops emitting, and lets §4 decide what the data
 * does next — a card committed before the break stays committed and appears in
 * history, and nothing is ever half-written, because the only thing this class
 * writes is a whole frame.
 *
 * `Content-Type` is answered here rather than declared as a `produces` condition:
 * `produces` would also filter this route by the client's `Accept` header, and §4
 * defines no 406 answer for the lookup route — its one body-type code is the
 * `unsupported_media_type` refusal of the *request*, which this method checks
 * itself, on the same concrete-JSON rule as the card routes (a foreign type, a
 * missing type, or a wildcard that merely might be JSON, including a wildcard
 * inside a structured `+json` suffix).
 */
@RestController
@RequestMapping("/api/v1")
class LookupController(
    private val lookups: LookupService,
    private val streamWorkers: ThreadPoolTaskExecutor,
) {

    @PostMapping("/lookups")
    fun lookup(
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ResponseBodyEmitter {
        requireJsonContentType(contentType)
        val validated = validatedRequest(readBody(request))

        val emitter = ResponseBodyEmitter(StreamingHttpConfiguration.STREAM_TIMEOUT.toMillis())
        try {
            streamWorkers.execute { streamLookup(validated, emitter, response) }
        } catch (rejection: TaskRejectedException) {
            throw ApiException(
                ApiErrorCode.BUSY,
                "all $STREAM_CAPACITY lookup streams are running or waiting — try again shortly",
            )
        }
        return emitter
    }

    /**
     * One lookup's whole life on the stream: §4's headers, then the service's
     * events framed and flushed as they come, then the response closed.
     *
     * [LookupService.lookup] reports every outcome as a [app.phrasematch.lookup.LookupResult]
     * and lets no failure escape, so the catch below is for a failure that
     * violates that contract rather than for an expected case. It is handled the
     * way §4 handles a stream that ends before its terminal event: close the
     * response and let the client treat the lookup as interrupted. Nothing is
     * written after an unexpected failure, because the one thing this class writes
     * is a whole frame and a partial frame is the failure §4 forbids.
     */
    private fun streamLookup(validated: RequestValidator.Result.Valid, emitter: ResponseBodyEmitter, response: HttpServletResponse) {
        applyStreamHeaders(response)
        try {
            lookups.lookup(validated, SseEventWriter(emitter))
        } catch (@Suppress("TooGenericExceptionCaught") unexpected: RuntimeException) {
            // An interrupted lookup by §4's definition: close the response, write nothing else.
        }
        closeQuietly(emitter)
    }

    /** §4's response headers for a stream that has been admitted and is about to be written. */
    private fun applyStreamHeaders(response: HttpServletResponse) {
        response.contentType = SSE_MEDIA_TYPE.toString()
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, no-transform")
    }

    /**
     * Ends the async exchange. A completion that fails means the request is over
     * already — timed out, or the client went away — which is the state
     * [LookupService] already accounted for; there is nothing left to close.
     */
    private fun closeQuietly(emitter: ResponseBodyEmitter) {
        try {
            emitter.complete()
        } catch (@Suppress("SwallowedException") alreadyOver: RuntimeException) {
        } catch (@Suppress("SwallowedException") alreadyOver: java.io.IOException) {
        }
    }

    /**
     * §4's `unsupported_media_type` check, made here for the same reason the card
     * routes make it there rather than with a `consumes` condition: a refusal with
     * a handler behind it answers with the §4 envelope, where the container's own
     * media-type refusal would answer with an empty body.
     */
    private fun requireJsonContentType(contentType: String?) {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (@Suppress("SwallowedException") unparseable: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        val concreteJson =
            parsed != null &&
            parsed.isConcrete &&
            parsed.type.equals("application", ignoreCase = true) &&
            (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
        if (!concreteJson) {
            throw ApiException(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
    }

    /**
     * The request body as text, decoded strictly as UTF-8: a malformed byte
     * sequence is refused rather than replaced, so no surrogate the contract
     * never accepted can reach the store or the provider inside a document that
     * looked like the client's text.
     *
     * Reading it whole is bounded by [ApiRequestGuard], which has already capped
     * the API's bodies at [API_MAX_BODY_BYTES] bytes on the way in and handed the
     * buffered bytes over, so there is nothing here for the request to grow into.
     */
    private fun readBody(request: HttpServletRequest): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(request.inputStream.readAllBytes()))
                .toString()
        } catch (failure: CharacterCodingException) {
            throw ApiException(ApiErrorCode.INVALID_REQUEST, "the request body is not valid UTF-8 text")
        }

    /**
     * The body as a validated lookup: [DomainJson]'s strict wire rules first (the
     * architect note on T-004 puts them at the HTTP boundary, so unknown
     * properties, wrong types, padded language labels, and a second JSON document
     * are refusals here exactly as they are in storage), then [RequestValidator],
     * which owns the phrase rules and the fixed `de, en` order and derives the
     * canonical key the lookup runs on.
     */
    private fun validatedRequest(body: String): RequestValidator.Result.Valid {
        val request =
            try {
                DomainJson.mapper.readValue(body, LookupRequest::class.java)
            } catch (failure: Exception) {
                throw ApiException(
                    ApiErrorCode.INVALID_REQUEST,
                    "the request body is not one valid lookup request: ${clipMessage(failure.message)}",
                )
            }
        return when (val result = RequestValidator.validate(request)) {
            is RequestValidator.Result.Valid -> result
            is RequestValidator.Result.Invalid ->
                throw ApiException(
                    ApiErrorCode.INVALID_REQUEST,
                    "the lookup request does not satisfy the contract: ${result.violations.joinToString("; ")}",
                )
        }
    }

    private companion object {
        /** The capacity the lookup pool admits at once: everything it can hold running and waiting. */
        val STREAM_CAPACITY: Int = StreamingHttpConfiguration.STREAM_CAPACITY
    }
}

/**
 * The §4 SSE framing of one lookup's events, on the emitter that carries them.
 *
 * Each event becomes exactly the frame §4 defines — an `event:` line naming it,
 * one `data:` line holding one UTF-8 JSON object, and the blank line that
 * dispatches it — written as a **single** `send`, which [ResponseBodyEmitter]
 * flushes on return. One write per frame is what makes "the preview arrives before the
 * completion" a property of the bytes rather than an arrangement of them: a
 * client reading the socket as bytes arrive sees a frame whole or not at all,
 * never half of an event, and never the tail of one event merged into the start
 * of another by a writer that buffered two frames together. (Chunk boundaries may
 * still fall anywhere inside a frame — §4 says clients tolerate arbitrary byte
 * chunking — but a boundary never falls between an event and its own terminal
 * blank line, because the container frames what it was handed as one write.)
 *
 * The payloads are rendered by [wireBody], i.e. [DomainJson]'s strict wire
 * configuration, the same one the storage and provider layers use: one-line JSON,
 * contract field names, canonical UTC instants, and no lenient escape hatch that
 * could let a value the contract rejects reach the client. A payload with a line
 * break in it would split its own frame, and that is why the field rules
 * [app.phrasematch.lookup.LookupService] checks a preview against reject control
 * characters rather than encode them.
 *
 * A failed write is reported as the exception it is: [ResponseBodyEmitter] reports
 * a client that went away as `IOException` (`Broken pipe`), and
 * [LookupService.tryEmit] treats that as the stream being broken and stops. This
 * writer keeps no state of its own and adds no retry, so there is nothing here to
 * leave half-done between one failed write and the next.
 */
private class SseEventWriter(private val emitter: ResponseBodyEmitter) : LookupEventSink {

    override fun emit(event: LookupEvent) {
        emitter.send(frameOf(event), SSE_MEDIA_TYPE)
    }
}

/** §4's frame for one event: its name, its one JSON object, and the dispatching blank line. */
private fun frameOf(event: LookupEvent): String = when (event) {
    is LookupEvent.Accepted -> frame(EVENT_ACCEPTED, LookupAccepted(event.requestId))
    is LookupEvent.Preview -> frame(EVENT_PREVIEW, event.preview)
    is LookupEvent.Complete -> frame(EVENT_COMPLETE, event.complete)
    is LookupEvent.Error -> frame(EVENT_LOOKUP_ERROR, event.error)
}

private fun frame(name: String, payload: Any): String = "event: $name\ndata: ${wireBody(payload)}\n\n"

/**
 * The media type this route answers with, and the type every frame is written as:
 * §4's stream, explicitly UTF-8. Passing it with each frame is deliberate — it is
 * what makes the response's own `Content-Type` come out the same however the
 * container arrives at it, instead of inheriting the type of whatever converter
 * happened to be asked to write a string.
 */
private val SSE_MEDIA_TYPE: MediaType = MediaType("text", "event-stream", StandardCharsets.UTF_8)

private const val EVENT_ACCEPTED = "accepted"
private const val EVENT_PREVIEW = "preview"
private const val EVENT_COMPLETE = "complete"
private const val EVENT_LOOKUP_ERROR = "lookup_error"
