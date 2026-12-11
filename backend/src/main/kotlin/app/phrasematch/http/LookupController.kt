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
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.Future
import org.springframework.core.task.TaskRejectedException
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter

/**
 * `POST /api/v1/lookups` (§4): the public lookup route, answered with a
 * `text/event-stream` response that carries [LookupService]'s semantic events
 * as SSE frames.
 *
 * **Everything refuses before the stream.** [ApiRequestGuard]'s Host, Origin,
 * and body-cap checks run in the filter; the media-type check, the strict
 * decode, and [RequestValidator] run here in that order; and capacity is
 * decided by the submission: a lookup run the bounded pool refuses because it
 * already holds [StreamingHttpConfiguration.STREAM_CAPACITY] submissions is §4's
 * retryable `busy` 503. Every refusal is a plain envelope, never a half-open
 * stream, and none of them costs a lookup that could not answer.
 *
 * **The stream is an MVC async exchange, and the job is tied to it.** The
 * handler returns `ResponseEntity<ResponseBodyEmitter>`: §4's headers ride on
 * the `ResponseEntity` and MVC applies them as it starts async processing, and
 * a `ResponseBodyEmitter` holds sends until the response is ready — so a
 * worker's first frame can never overtake the status and headers MVC writes.
 * The submitted task is cancelled from the exchange's lifecycle callbacks:
 * `onTimeout` and `onCompletion` fire when the request ends without the job
 * having finished, cancelling the task — a still-queued job is dropped and a
 * running one is interrupted at its next blocking point, releasing its worker
 * and its generation slot (§4: "Neither outcome may leave a partially saved
 * card or a held slot") — and `onError` fires when a write fails, which is
 * how a client that went away shows up. The same ten seconds bound the queue
 * as well as the stream: a job compares its own exchange's deadline when it
 * gets a worker and does not start a lookup for an exchange already out of
 * time (see [streamLookup]). A stream whose client stopped reading and whose
 * provider never answers is therefore *ended* at ten seconds: the client's
 * last read returns after its frames and no terminal event, which is §4's
 * interrupted lookup, retried explicitly.
 *
 * The emitter is the plain one, not `SseEmitter`: §4's frames name their own
 * events, and `SseEmitter` treats its argument as an event's data — sending a
 * frame through it would put `data:` in front of the frame's `event:` line.
 *
 * **Frames** are written by [SseEventWriter], one `send` per frame: what
 * makes "the preview arrives before the completion" a property of the bytes
 * rather than an arrangement of them. Chunk boundaries may fall anywhere
 * inside a frame (§4's clients tolerate arbitrary byte chunking); a payload
 * with a line break in it would split its own frame, and that is why the
 * service checks previews against rules that reject control characters rather
 * than encode them. The emitter carries each frame as [SSE_MEDIA_TYPE] so the
 * response's own type comes out the same however the container arrives at it.
 *
 * The request `Content-Type` is checked here rather than with a `consumes`
 * condition, for the same reason the card routes check theirs: a `consumes`
 * refusal answers with an empty body, §4 defines no 406 for this route, and
 * its one body-type code is this method's `unsupported_media_type` refusal —
 * the same concrete-JSON rule the card routes use (a foreign type, a missing
 * type, or a wildcard that merely might be JSON).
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
    ): ResponseEntity<ResponseBodyEmitter> {
        requireJsonContentType(contentType)
        val validated = validatedRequest(readBody(request))

        val emitter = ResponseBodyEmitter(StreamingHttpConfiguration.STREAM_TIMEOUT.toMillis())
        // The same deadline the container enforces from above, read from below:
        // a job dequeued after it does not start its lookup.
        val deadlineNanos = System.nanoTime() + StreamingHttpConfiguration.STREAM_TIMEOUT.toMillis() * 1_000_000L
        // The callbacks see `job` after the assignment below because they run
        // when the exchange ends, never during the handler; registering them
        // first means no completion can pass by unobserved.
        var job: Future<*>? = null
        emitter.onTimeout {
            job?.cancel(true)
            runCatching { emitter.complete() }
        }
        emitter.onError { job?.cancel(true) }
        emitter.onCompletion { job?.cancel(true) }
        try {
            job = streamWorkers.submit { streamLookup(validated, emitter, deadlineNanos) }
        } catch (rejection: TaskRejectedException) {
            throw ApiException(
                ApiErrorCode.BUSY,
                "all $STREAM_CAPACITY lookup streams are running or waiting — try again shortly",
            )
        }
        return ResponseEntity.ok().headers(streamHeaders()).body(emitter)
    }

    /**
     * One lookup's whole life on the stream: the service's events framed and
     * flushed as they come, then the response closed.
     *
     * A job dequeued after its exchange's [deadlineNanos] does not start its
     * lookup: §6's ten seconds bound the wait in the queue as well as the
     * stream, so a worker freed by some other exchange's expiry never begins
     * work for one that is already out of time. (The narrow case the deadline
     * cannot rule out is a job handed to that freed worker in the sub-millisecond
     * gap before *its own* expiry is dispatched — cancellation then interrupts
     * it inside its first blocking point, before any storage read completes or
     * the provider is reached, which is the same §4 outcome the deadline check
     * enforces from the other side.)
     *
     * [LookupService.lookup] reports every outcome as a
     * [app.phrasematch.lookup.LookupResult] and lets no failure escape, so the
     * unchecked catch is for a failure that violates that contract, and
     * [InterruptedException] is the cancellation the async lifecycle signals
     * into this thread. Both are §4's interrupted-lookup case: close the
     * response and write nothing else — the one thing this class writes is a
     * whole frame, and a partial frame is the failure §4 forbids.
     */
    private fun streamLookup(validated: RequestValidator.Result.Valid, emitter: ResponseBodyEmitter, deadlineNanos: Long) {
        if (System.nanoTime() - deadlineNanos < 0L) {
            try {
                lookups.lookup(validated, SseEventWriter(emitter))
            } catch (@Suppress("TooGenericExceptionCaught") unexpected: RuntimeException) {
            } catch (@Suppress("SwallowedException") canceled: InterruptedException) {
            }
        }
        closeQuietly(emitter)
    }

    /** §4's headers for an admitted stream, applied by MVC as it starts the async exchange. */
    private fun streamHeaders(): HttpHeaders =
        HttpHeaders().apply {
            contentType = SSE_MEDIA_TYPE
            set(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, no-transform")
        }

    /**
     * Ends the async exchange. A completion that fails means the request is
     * over already — timed out, cancelled, or the client went away — which is
     * the state the service already accounted for; there is nothing to close.
     */
    private fun closeQuietly(emitter: ResponseBodyEmitter) {
        try {
            emitter.complete()
        } catch (@Suppress("SwallowedException") alreadyOver: RuntimeException) {
        } catch (@Suppress("SwallowedException") alreadyOver: IOException) {
        }
    }

    /**
     * §4's `unsupported_media_type` check, made here so the refusal carries the
     * §4 envelope where the container's own media-type refusal would answer
     * with an empty body.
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
     * never accepted reaches the store or the provider. Reading it whole is
     * bounded by [ApiRequestGuard], which capped the API's bodies at
     * [API_MAX_BODY_BYTES] bytes on the way in and handed the buffered bytes
     * over.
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
     * The body as a validated lookup: [DomainJson]'s strict wire rules first
     * (the architect note on T-004 puts them at the HTTP boundary), then
     * [RequestValidator], which owns the phrase rules, the fixed `de, en`
     * order, and the canonical key the lookup runs on.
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
 * Each event becomes exactly the frame §4 defines — an `event:` line, one
 * `data:` line holding one UTF-8 JSON object, and the blank line that
 * dispatches it — written as a **single** `send` the emitter flushes on
 * return, so a client reading the socket as bytes arrive sees a frame whole
 * or not at all, never half of one. The payloads are rendered by [wireBody] —
 * [DomainJson]'s strict wire configuration — so no value the contract rejects
 * reaches the client. A failed write is reported as the exception it is:
 * [ResponseBodyEmitter] reports a client that went away as `IOException`, and
 * [LookupService.tryEmit] treats that as the stream being broken and stops;
 * this writer keeps no state of its own, so there is nothing half-done
 * between one failed write and the next.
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
 * The media type this route answers with, and the type every frame is written
 * as: §4's stream, explicitly UTF-8.
 */
private val SSE_MEDIA_TYPE: MediaType = MediaType("text", "event-stream", StandardCharsets.UTF_8)

private const val EVENT_ACCEPTED = "accepted"
private const val EVENT_PREVIEW = "preview"
private const val EVENT_COMPLETE = "complete"
private const val EVENT_LOOKUP_ERROR = "lookup_error"
