package app.phrasematch.http

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import org.slf4j.MarkerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.pattern.PathPattern

/**
 * One correlation ID per request, and exactly one redacted completion record for
 * it (#148). The record is what a maintainer greps for to find a request's
 * answer without the submitted phrase ever appearing in it: the phrase, the
 * query string, and every header value stay out of the event, because the event
 * reads no request body, no query string, and no header but its own ID.
 *
 * **Registration.** This filter is a [Component] rather than a
 * [FilterRegistrationBean] in [StreamingHttpConfiguration], so Boot registers it
 * for every request the application serves: Boot's own defaults for a bare
 * [Filter] bean are the catch-all URL pattern, every dispatcher type (it
 * special-cases [OncePerRequestFilter]), and async supported, which is what the
 * lookup route's MVC async processing needs. Its place in the chain is explicit
 * rather than an accident of bean ordering:
 * [StreamingHttpConfiguration.API_GUARD_ORDER] holds the one
 * [Ordered.HIGHEST_PRECEDENCE] slot, and this filter takes the next one, so it is
 * the first application filter to see a request that the §2/§4 guard let through.
 * A guard refusal is answered before it — no ID, no record — which is the honest
 * consequence of the guard's documented position as the chain's first reader of a
 * body.
 *
 * **The ID.** [HEADER_NAME] is set on the response before the chain runs, so it
 * is a header and not a body-write and it is in place before any handler can
 * commit the response. The same value is stored under [REQUEST_ID_ATTRIBUTE] for
 * the rest of the exchange, and request attributes survive MVC's async dispatches
 * because the container keeps one request object across them. The ID is minted
 * here unless the request already claimed one it could defend: exactly one
 * [HEADER_NAME] header whose value is 1–64 characters of `[A-Za-z0-9._-]`. That
 * is the whole incoming-ID rule — a claim is honored when it is unambiguous and
 * carries nothing that could distort a log line or a grep (a repeated or
 * conflicting header, an empty value, a space, a quote, a brace, or an over-long
 * value all fail it), and an ID this service minted is a random UUID. The
 * response header is written from the value the record will carry, so a rejected
 * claim never survives in the response as a second story about the same request.
 *
 * **One record, whenever the exchange ends.** A stream's initial dispatch returns
 * while its answer is still being produced, so recording when
 * [doFilterInternal]'s own call to the chain returns would log the wrong elapsed
 * time and a status the handler had not decided yet. [OncePerRequestFilter]
 * skips the async dispatch that later closes the stream, which means no dispatch
 * further down would record it either. So the filter hands the record to whatever
 * ends the exchange: when the request is in async processing it registers
 * [CompletionAsyncListener] on the container's `AsyncContext`, which records on
 * completion, timeout, or error; otherwise it records as soon as the chain
 * returns, including when the chain failed. The once-only guard is the exchange's
 * own [AtomicBoolean], carried in the request attribute rather than held by the
 * dispatch that installed it, because the filter is mapped for every dispatcher
 * type and a re-dispatch may well reach it a second time: the exchange travels
 * with the request, so whichever signal or dispatch arrives first is the one that
 * produces the record and the rest write nothing. A stream whose exchange ends
 * without any of those signals — a request the container abandoned — produces no
 * record; the record reports an exchange this service finished or gave up on.
 *
 * **What the record holds** is the approved allowlist and nothing else:
 * `requestId`, `method`, `route`, `status`, and `elapsedMs`, as JSON fields, under
 * the event name [EVENT_NAME] — which is also the log marker's name, so the
 * events are selectable independently of any pattern on the message text.
 * `route` is MVC's best matching pattern for the handler it chose, which is a
 * template: `/api/v1/cards/{id}`, never one card's ID, and never a query string.
 * A request MVC never routed — refused before mapping, or matched by nothing that
 * names a pattern — gets [UNCLASSIFIED_ROUTE] rather than a guess at the request
 * URI, because the URI is caller-supplied text and this event quotes no
 * caller-supplied text. Values are written by a JSON writer, so nothing in one
 * can fabricate a field or a line.
 */
@Component
@Order(RequestTelemetryFilter.TELEMETRY_ORDER)
class RequestTelemetryFilter : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val seen = request.getAttribute(EXCHANGE_ATTRIBUTE) as? TelemetryExchange
        val exchange = seen ?: startExchange(request, response)
        try {
            chain.doFilter(request, response)
        } catch (thrown: Exception) {
            // The dispatch produced no answer of its own. Record the exchange as
            // the failure it is — the container's own 500, unless a handler had
            // already chosen a status or the response was already on the wire —
            // and then let the failure travel to the container unchanged.
            exchange.route = routeOf(request)
            record(exchange, failureStatus(response))
            throw thrown
        }

        exchange.route = routeOf(request)
        if (request.isAsyncStarted) {
            attachToAsyncContext(request, response, exchange)
        } else {
            record(exchange, response.status)
        }
    }

    /**
     * The exchange's first act: mint or accept the ID, keep it where the rest of
     * the exchange can reach it ([REQUEST_ID_ATTRIBUTE] for the value itself,
     * [EXCHANGE_ATTRIBUTE] for the record-once guard and the clock), and state it
     * on the response before anything downstream can commit it. The method and the
     * start instant are captured here rather than at record time: a record written
     * from an async listener may run after the container has recycled the request,
     * and the listener's own thread is not the one the container read the method
     * on.
     */
    private fun startExchange(request: HttpServletRequest, response: HttpServletResponse): TelemetryExchange {
        val requestId = incomingRequestId(request) ?: UUID.randomUUID().toString()
        request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId)
        response.setHeader(HEADER_NAME, requestId)
        val exchange = TelemetryExchange(requestId, request.method, System.nanoTime())
        request.setAttribute(EXCHANGE_ATTRIBUTE, exchange)
        return exchange
    }

    /**
     * The container's async end-of-exchange: completion, timeout, and error all
     * close the exchange, and [CompletionAsyncListener] records the first of them.
     * Registration itself can lose a race — the stream can complete between the
     * `isAsyncStarted` check and the `AsyncContext` call, which answers with
     * [IllegalStateException] — and losing it means the exchange is over, so the
     * record is written here instead.
     */
    private fun attachToAsyncContext(
        request: HttpServletRequest,
        response: HttpServletResponse,
        exchange: TelemetryExchange,
    ) {
        val listener = CompletionAsyncListener(response, exchange)
        try {
            request.asyncContext.addListener(listener)
        } catch (@Suppress("SwallowedException") over: IllegalStateException) {
            record(exchange, response.status)
        }
    }

    /** Writes the exchange's one completion record, and only the first time here. */
    private fun record(exchange: TelemetryExchange, status: Int) {
        if (!exchange.recorded.compareAndSet(false, true)) {
            return
        }
        LOGGER.info(COMPLETION_MARKER, "{} {}", EVENT_NAME, fieldsOf(exchange, status))
    }

    /**
     * The container's own end-of-exchange signals, aimed at this exchange's record.
     *
     * Completion, timeout, and error all mean the same thing to this filter: the
     * exchange is over and its record is due. They arrive on the thread that ended
     * it — a lookup worker closing its emitter, the container's own timeout, a write
     * that met a client that went away — and only the first one produces a record,
     * because [TelemetryExchange.recorded] is already claimed by the time any later
     * one arrives. `onStartAsync` is a restarted async cycle, not an end, so it says
     * nothing.
     *
     * The listener reads nothing from the request beyond what the exchange already
     * holds: the container may recycle the request before or while these callbacks
     * run. Only the response is read, and only for its status.
     */
    private inner class CompletionAsyncListener(
        private val response: HttpServletResponse,
        private val exchange: TelemetryExchange,
    ) : AsyncListener {

        override fun onComplete(event: AsyncEvent) = recordNow()

        override fun onTimeout(event: AsyncEvent) = recordNow()

        override fun onError(event: AsyncEvent) = recordNow()

        override fun onStartAsync(event: AsyncEvent) = Unit

        private fun recordNow() {
            try {
                record(exchange, response.status)
            } catch (@Suppress("SwallowedException") reported: RuntimeException) {
                // Reporting a finished exchange is worth less than the signal that
                // ended it: a failure here would only move the failure from the
                // listener into the container's own completion path.
            }
        }
    }

    /** The allowlist's five fields as one JSON object, in the order the ticket names them. */
    private fun fieldsOf(exchange: TelemetryExchange, status: Int): String =
        try {
            FIELDS.writeValueAsString(
                linkedMapOf(
                    FIELD_REQUEST_ID to exchange.requestId,
                    FIELD_METHOD to exchange.method,
                    FIELD_ROUTE to exchange.route,
                    FIELD_STATUS to status,
                    FIELD_ELAPSED_MS to exchange.elapsedMillis(),
                ),
            )
        } catch (@Suppress("SwallowedException") unwritable: JsonProcessingException) {
            // Unreachable in practice: every field is a bounded ID, a token, a
            // pattern this application wrote, or a number, and none of them can
            // make a JSON writer fail. Losing the record is not worth failing a
            // request that already answered.
            "{}"
        }

    /**
     * The ID the request claimed, or null when it claimed none this service would
     * honor: two `X-Request-Id` headers are two claims and no rule picks between
     * them, and a value outside `[A-Za-z0-9._-]` or longer than 64 characters is
     * caller-supplied text of unknown shape. Neither is logged, and the response
     * header is written from the ID this service settled on either way.
     */
    private fun incomingRequestId(request: HttpServletRequest): String? {
        val claimed = request.getHeaders(HEADER_NAME)
        if (!claimed.hasMoreElements()) {
            return null
        }
        val value = claimed.nextElement()
        if (claimed.hasMoreElements()) {
            return null
        }
        return value.takeIf { INCOMING_ID.matches(it) }
    }

    /**
     * The route MVC chose for this request, as its pattern template. MVC stores a
     * [String] or a [PathPattern] depending on its matching strategy, and
     * [PathPattern] prints its own template text, so both forms arrive here as the
     * template. Absent means no route was ever matched — the request never reached
     * a handler mapping, or nothing it matched names a pattern — and that is what
     * [UNCLASSIFIED_ROUTE] says.
     */
    private fun routeOf(request: HttpServletRequest): String =
        when (val pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)) {
            is String -> pattern
            is PathPattern -> pattern.toString()
            else -> UNCLASSIFIED_ROUTE
        }

    /**
     * The status a failed dispatch leaves the container to answer with: its own
     * 500, unless the response already carries a status a handler chose or is
     * already partly on the wire, in which case what it carries is what was said.
     */
    private fun failureStatus(response: HttpServletResponse): Int =
        if (response.isCommitted || response.status != HttpServletResponse.SC_OK) {
            response.status
        } else {
            HttpServletResponse.SC_INTERNAL_SERVER_ERROR
        }

    companion object {
        /** The response header the correlation ID travels on, and the header an upstream may claim. */
        const val HEADER_NAME: String = "X-Request-Id"

        /** The name of the one completion event this filter writes. */
        const val EVENT_NAME: String = "http_request_completed"

        /**
         * The request attribute carrying the ID across dispatches: one request
         * object spans MVC's async dispatches, and its attributes with it.
         */
        const val REQUEST_ID_ATTRIBUTE: String = "app.phrasematch.http.requestId"

        /** The request attribute carrying the exchange's record-once guard and clock. */
        const val EXCHANGE_ATTRIBUTE: String = "app.phrasematch.http.requestTelemetryExchange"

        /** The `route` value for a request MVC did not route to any pattern. */
        const val UNCLASSIFIED_ROUTE: String = "unclassified"

        /** The fixed field names of the completion event, in the order they are written. */
        const val FIELD_REQUEST_ID: String = "requestId"
        const val FIELD_METHOD: String = "method"
        const val FIELD_ROUTE: String = "route"
        const val FIELD_STATUS: String = "status"
        const val FIELD_ELAPSED_MS: String = "elapsedMs"

        /** First application filter after the §2/§4 guard, which holds the one top slot. */
        const val TELEMETRY_ORDER: Int = Ordered.HIGHEST_PRECEDENCE + 1

        /** What a claimed [HEADER_NAME] must be to be honored: 1–64 characters of `[A-Za-z0-9._-]`. */
        private val INCOMING_ID: Regex = Regex("[A-Za-z0-9._-]{1,64}")

        /** The name the completion events are marked with, so they are selectable as events. */
        private val COMPLETION_MARKER: Marker = MarkerFactory.getMarker(EVENT_NAME)

        /** Writes the field object; the values are this service's own, never a caller's bytes. */
        private val FIELDS: ObjectMapper = ObjectMapper()

        private val LOGGER: Logger = LoggerFactory.getLogger(RequestTelemetryFilter::class.java)
    }
}

/**
 * One request's telemetry exchange: the ID it settled on, the method and route the
 * record will carry, the instant its dispatch started, and the flag that says the
 * one completion record has been written.
 *
 * [method] and [startedNanos] are fixed when the filter first sees the request
 * because the record may be written from an async listener on another thread,
 * after the container has recycled the request. [route] can only be read once the
 * dispatch has run — MVC stores it while mapping the handler — so it is filled in
 * when the chain returns and read from here by the async listener afterwards.
 * [recorded] is what makes "exactly one record" a property of the exchange rather
 * than of the dispatch that reaches it first.
 */
private class TelemetryExchange(
    val requestId: String,
    val method: String,
    private val startedNanos: Long,
) {

    /** MVC's pattern template for this request, or [RequestTelemetryFilter.UNCLASSIFIED_ROUTE]. */
    var route: String = RequestTelemetryFilter.UNCLASSIFIED_ROUTE

    /** Claimed by whichever signal ends the exchange first. */
    val recorded: AtomicBoolean = AtomicBoolean(false)

    /** Whole milliseconds from the start of the dispatch to now, never negative. */
    fun elapsedMillis(): Long = ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)
}

