package app.phrasematch.http

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.provider.LookupProvider
import app.phrasematch.provider.PreviewSink
import app.phrasematch.provider.ProviderFailure
import app.phrasematch.provider.ProviderRequest
import app.phrasematch.provider.ProviderResult
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletResponse
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.Logger as Slf4jLogger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.mock.web.MockAsyncContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.pattern.PathPatternParser
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * #148: one correlation ID per request, and exactly one redacted completion
 * record for it.
 *
 * The records are read from the log the service actually writes: a
 * [ListAppender] on the root logger, attached fresh for each test and left
 * additive, so what a test inspects is the event stream Logback was handed — the
 * marker, the message text, and the JSON field object — and what it checks for
 * absence is every line this application authored during the exchange, not just
 * the one it is looking at.
 *
 * Two harnesses, because the two ends of the claim are different claims.
 *
 * - Over real requests: the whole production application on a real Tomcat at a
 *   loopback port, on its own PostgreSQL 18 + pgvector Testcontainer, driven by
 *   the JDK [HttpClient]. The synchronous case is a plain `GET /health`. The
 *   asynchronous case is a real `POST /api/v1/lookups` exchange: MVC's async
 *   stack, [LookupController]'s emitter, [app.phrasematch.lookup.LookupService]
 *   and the JDBC store, with only the provider replaced by
 *   [HeldGenerationProvider] — a double that reports the moment a lookup reaches
 *   it and then holds its final content until the test releases it. That hold is
 *   what turns "the record comes after async completion" from a hope about timing
 *   into something a test can look at: while the gate is shut the exchange is
 *   provably still open, so a record that had already been written would be a
 *   failure rather than a race. The stream itself is read as bytes to its end, so
 *   "the stream completed" is an observation about the response.
 * - By calling the filter directly with servlet mocks, where the shapes a real
 *   exchange reaches only by waiting are put there on purpose: an arriving
 *   `X-Request-Id` in every spelling — every one of them refused, because the
 *   service generates every ID — an async cycle
 *   ended by completion, timeout, or error, a body that raises if anything reads
 *   it, a dispatch that fails, and a request run through the filter a second time
 *   the way a re-dispatch runs it. The container's real async wiring is the real
 *   request suite's part; these tests aim the terminal signals themselves.
 *
 * Every wait here is bounded and every bounded wait says what it was waiting for
 * when it times out. [SETTLE_MILLIS] exists because "exactly one record" is a
 * claim about the absence of a second one, and an absence needs a moment to be
 * seen.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(RequestTelemetryFilterTest.HeldGeneration::class)
class RequestTelemetryFilterTest {

    /**
     * Replaces the deterministic fake provider with the one gate this suite
     * closes and opens. It is `@Primary`, so [app.phrasematch.lookup.LookupService]
     * picks it; the store, the controller, MVC's async stack, and the filter under
     * test are all production code.
     */
    @TestConfiguration
    open class HeldGeneration {

        @Bean
        @Primary
        open fun heldGenerationProvider(): LookupProvider = HeldGenerationProvider()
    }

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** The one document the double knows, re-sourced to whatever key it is asked about. */
        private const val HELD_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        /** The prefix of this application's own loggers, which is the set a sentinel must stay out of. */
        private const val APP_LOGGER_PREFIX = "app.phrasematch"

        /** A lookup is held no longer than this: §6's provider budget is six seconds, and expiring here is the double's own `provider_timeout`. */
        private val HOLD_CEILING: Duration = Duration.ofSeconds(5)

        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(12)

        /** Long enough for a whole exchange's stream, which the server itself ends within §6's ten-second ceiling. */
        private val STREAM_BUDGET: Duration = Duration.ofSeconds(12)

        /** How long a test waits for a record it has every reason to expect, and how often it looks. */
        private val RECORD_WAIT: Duration = Duration.ofSeconds(5)
        private const val RECORD_POLL_MILLIS = 25L

        /** The quiet period a test demands before calling a record count final. */
        private const val SETTLE_MILLIS = 400L

        /** The three pieces of request data a completion record must never repeat. */
        private const val QUERY_SENTINEL = "telemetry-note-7c4a1e"
        private const val AUTHORIZATION_SENTINEL = "telemetry-token-5b8d3f"
        private const val PHRASE_SENTINEL = "телеметрический слон 4f9b2a"
        private val SENTINELS = listOf(QUERY_SENTINEL, AUTHORIZATION_SENTINEL, PHRASE_SENTINEL)

        /** A cold phrase for the asynchronous case: no seed owns it, so the lookup really does reach the provider. */
        private const val COLD_PHRASE = "гнать в три шеи"

        /**
         * The image the repository pins for every database-backed suite (#146),
         * named here rather than as a `POSTGRES_TEST_IMAGE` import because that
         * constant is not on this base yet. It is what compose.yaml runs once that
         * change lands, and what `V2__enable_vector.sql` needs: the extension the
         * plain postgres image does not carry, without which Flyway would fail this
         * suite's own startup on the tree this branch merges into.
         */
        private const val POSTGRES_IMAGE_TAG = "pgvector/pgvector:1.0.0-pg18"

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE_TAG))
            .withDatabaseName("phrasematch")
            .withUsername("phrasematch")
            .withPassword("phrasematch")

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
            }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
        }
    }

    // ── the capture ─────────────────────────────────────────────────────────

    private val captured: ListAppender<ILoggingEvent> = ListAppender()

    private val filter = RequestTelemetryFilter()

    @BeforeEach
    fun attachCapture() {
        captured.start()
        rootLogger().addAppender(captured)
    }

    @AfterEach
    fun detachCapture() {
        rootLogger().detachAppender(captured)
        captured.stop()
        captured.list.clear()
    }

    /** The root logger, so the capture is every line the process writes, not only the filter's own. */
    private fun rootLogger(): LogbackLogger =
        LoggerFactory.getLogger(Slf4jLogger.ROOT_LOGGER_NAME) as LogbackLogger

    /** The completion events in the capture, in the order they were written. */
    private fun completionEvents(): List<ILoggingEvent> =
        captured.list.filter { event ->
            event.formattedMessage.startsWith("${RequestTelemetryFilter.EVENT_NAME} ") &&
                event.markerList.any { marker -> marker.name == RequestTelemetryFilter.EVENT_NAME }
        }

    /** The one record for [requestId], after demanding that no second one arrives. */
    private fun awaitSingleCompletion(requestId: String): JsonNode {
        val events = awaitCompletions(requestId)
        assertEquals(1, events.size, "exactly one completion record for '$requestId', got ${show(events)}")
        return fieldsOf(events.single())
    }

    /** The records naming [requestId], once at least one has arrived and the count has held. */
    private fun awaitCompletions(requestId: String): List<ILoggingEvent> {
        val deadlineNanos = System.nanoTime() + RECORD_WAIT.toNanos()
        while (true) {
            val found = completionsFor(requestId)
            if (found.isNotEmpty()) {
                Thread.sleep(SETTLE_MILLIS)
                return completionsFor(requestId)
            }
            if (System.nanoTime() - deadlineNanos >= 0L) {
                throw AssertionError("no completion record for '$requestId' within ${RECORD_WAIT.toSeconds()}s; captured: ${show(captured.list)}")
            }
            Thread.sleep(RECORD_POLL_MILLIS)
        }
    }

    private fun completionsFor(requestId: String): List<ILoggingEvent> =
        completionEvents().filter { event -> fieldsOf(event).get(RequestTelemetryFilter.FIELD_REQUEST_ID).asText() == requestId }

    /** The field object of one record: the text the event name prefix is followed by. */
    private fun fieldsOf(event: ILoggingEvent): JsonNode =
        RECORD_FIELDS.readTree(event.formattedMessage.substringAfter(' '))

    /** The whole capture as greppable text, for the message of an assertion about absence. */
    private fun show(events: List<ILoggingEvent>): String =
        events.joinToString(prefix = "[", postfix = "]") { event -> "${event.loggerName}: ${event.formattedMessage}" }

    /**
     * Asserts the five approved fields, in the shape the ticket names them, and
     * nothing beside them: a sixth field is as much a change of contract as a
     * missing one.
     */
    private fun assertFields(record: JsonNode, requestId: String, method: String, route: String, status: Int) {
        assertEquals(
            setOf(
                RequestTelemetryFilter.FIELD_REQUEST_ID,
                RequestTelemetryFilter.FIELD_METHOD,
                RequestTelemetryFilter.FIELD_ROUTE,
                RequestTelemetryFilter.FIELD_STATUS,
                RequestTelemetryFilter.FIELD_ELAPSED_MS,
            ),
            record.fieldNames().asSequence().toSet(),
            "the completion record carries the approved fields and nothing else, got $record",
        )
        assertEquals(requestId, record.get(RequestTelemetryFilter.FIELD_REQUEST_ID).asText(), "the record carries the request's own ID")
        assertEquals(method, record.get(RequestTelemetryFilter.FIELD_METHOD).asText(), "the record carries the method")
        assertEquals(route, record.get(RequestTelemetryFilter.FIELD_ROUTE).asText(), "the record carries the route template")
        assertEquals(status, record.get(RequestTelemetryFilter.FIELD_STATUS).asInt(), "the record carries the status")
        assertTrue(
            record.get(RequestTelemetryFilter.FIELD_ELAPSED_MS).asLong() >= 0L,
            "the record carries a non-negative elapsed time, got $record",
        )
    }

    /** Every line this application authored during the exchange, for a check that something never appears. */
    private fun assertSentinelsAbsent(what: String) {
        val appAuthored = captured.list.filter { event -> event.loggerName.startsWith(APP_LOGGER_PREFIX) }
        for (sentinel in SENTINELS) {
            val carriers = appAuthored.filter { event ->
                event.formattedMessage.contains(sentinel) || event.throwableProxy?.message?.contains(sentinel) == true
            }
            assertTrue(
                carriers.isEmpty(),
                "$what repeats '$sentinel', in ${show(carriers)}",
            )
        }
    }

    // ── AC1: one synchronous request ────────────────────────────────────────

    @Test
    fun `a synchronous get answers with the id its completion record carries`() {
        val response = get("/health")

        assertEquals(200, response.statusCode(), "liveness answers 200")
        val requestId = checkNotNull(requestIdOf(response)) {
            "a served request carries ${RequestTelemetryFilter.HEADER_NAME}, got ${response.headers().map()}"
        }
        assertTrue(runCatching { UUID.fromString(requestId) }.isSuccess, "the ID this service mints is a UUID, got '$requestId'")

        val record = awaitSingleCompletion(requestId)
        assertFields(record, requestId, "GET", "/health", 200)
        assertEquals(1, completionEvents().size, "one request writes one record, and nothing else wrote one: ${show(completionEvents())}")

        // The event name is carried as a marker too, so the records are selectable
        // as events rather than by a pattern over the message text.
        val event = completionEvents().single()
        assertTrue(
            event.markerList.any { marker -> marker.name == RequestTelemetryFilter.EVENT_NAME },
            "the record is marked as ${RequestTelemetryFilter.EVENT_NAME}, got ${event.markerList.map { marker -> marker.name }}",
        )
    }

    /** Two requests are two exchanges: two IDs, two records, each record its own request's. */
    @Test
    fun `each request gets its own id and its own completion record`() {
        val ids = listOf(1, 2).map { _ ->
            checkNotNull(requestIdOf(get("/health"))) { "both requests are answered with ${RequestTelemetryFilter.HEADER_NAME}" }
        }

        assertNotEquals(ids[0], ids[1], "an ID names one request, not the route both requests hit")
        ids.forEach { id -> assertFields(awaitSingleCompletion(id), id, "GET", "/health", 200) }
        assertEquals(2, completionEvents().size, "two requests write two records: ${show(completionEvents())}")
    }

    /**
     * The route field is the pattern MVC matched, not the URI that arrived: a card
     * request logs `/api/v1/cards/{id}` and never the card's ID. A request MVC
     * never routed gets the fixed label instead of a guess.
     */
    @Test
    fun `the route field is a pattern template and an unrouted request gets the fixed label`() {
        val absentCardId = UUID.randomUUID().toString()
        val card = get("/api/v1/cards/$absentCardId")
        assertEquals(404, card.statusCode(), "a card that is not there answers 404")
        val cardRequestId = checkNotNull(requestIdOf(card)) { "the 404 carries ${RequestTelemetryFilter.HEADER_NAME}" }
        assertFields(awaitSingleCompletion(cardRequestId), cardRequestId, "GET", "/api/v1/cards/{id}", 404)

        // The lookup route asked with GET: no handler mapping matches it, so MVC
        // has no pattern to name and the record says so with the fixed label.
        val misrouted = get("/api/v1/lookups")
        assertEquals(405, misrouted.statusCode(), "the lookup route is a POST, so a GET there is a method refusal")
        val misroutedRequestId = checkNotNull(requestIdOf(misrouted)) { "the 405 carries ${RequestTelemetryFilter.HEADER_NAME}" }
        assertFields(
            awaitSingleCompletion(misroutedRequestId),
            misroutedRequestId,
            "GET",
            RequestTelemetryFilter.UNCLASSIFIED_ROUTE,
            405,
        )

        val capture = captured.list.joinToString("\n") { event -> event.formattedMessage }
        assertFalse(capture.contains(absentCardId), "the card's own id never reaches the log, in $capture")
    }

    // ── AC2: one asynchronous lookup stream ─────────────────────────────────

    @Autowired private lateinit var provider: HeldGenerationProvider

    @LocalServerPort private var port: Int = 0

    @BeforeEach
    fun armTheProviderGate() {
        provider.reset()
    }

    /**
     * The stream case end to end: the response header and the completion record
     * name the same exchange, and the record exists only once the async exchange
     * has actually ended. While the double still holds its final content the
     * exchange is open by construction, so a record written at the end of the
     * initial dispatch fails here instead of slipping through.
     */
    @Test
    fun `a completed lookup stream is answered with the id its record carries, after async completion`() {
        val exchange = startLookup(COLD_PHRASE)

        assertTrue(
            provider.awaitEntry(Duration.ofSeconds(10)),
            "the lookup never reached the provider, so '$COLD_PHRASE' was not the cold lookup this test needs",
        )
        assertEquals(0, completionsFor(exchange.requestId).size, "no record is written while the stream is still open")

        provider.release()
        val frames = exchange.drainBody()
        assertTrue(frames.contains("event: accepted"), "the stream opened with its accepted frame, got ${clip(frames)}")
        assertTrue(frames.contains("event: complete"), "the stream reached its terminal complete frame, got ${clip(frames)}")

        val record = awaitSingleCompletion(exchange.requestId)
        assertFields(record, exchange.requestId, "POST", "/api/v1/lookups", 200)
        assertEquals(1, provider.callCount, "the record is for the exchange that ran the lookup")
    }

    // ── AC3: the three sentinels stay out ───────────────────────────────────

    /**
     * The same exchange carries all three pieces of request data — a query
     * parameter, an `Authorization` header, and the submitted phrase — and none of
     * them reaches the log: not in the completion record's fields, and not in any
     * line this application authored while answering it.
     */
    @Test
    fun `query authorization and phrase sentinels stay out of the completion record`() {
        provider.release()
        val exchange = startLookup(PHRASE_SENTINEL, query = "?note=$QUERY_SENTINEL", authorization = "Bearer $AUTHORIZATION_SENTINEL")

        val frames = exchange.drainBody()
        assertTrue(frames.contains("event: complete"), "the sentinel lookup reached its terminal frame, got ${clip(frames)}")

        val record = awaitSingleCompletion(exchange.requestId)
        assertFields(record, exchange.requestId, "POST", "/api/v1/lookups", 200)
        for (sentinel in SENTINELS) {
            assertFalse(record.toString().contains(sentinel), "the record for the sentinel exchange repeats '$sentinel': $record")
        }
        assertSentinelsAbsent("the log of the sentinel exchange")
    }

    /**
     * The approved incoming-ID rule is that this service generates every ID, so a
     * caller's [RequestTelemetryFilter.HEADER_NAME] changes nothing about the
     * exchange: the response carries a minted UUID rather than the claim, the
     * record names that UUID, and the claim is caller-supplied text that stays out
     * of the log beside the three sentinels.
     */
    @Test
    fun `an incoming claim id is replaced with a minted uuid and never logged`() {
        val claimed = "trace-1_2.3"
        provider.release()
        val exchange = startLookup(PHRASE_SENTINEL, authorization = "Bearer $AUTHORIZATION_SENTINEL", claimedId = claimed)

        exchange.drainBody()
        assertNotEquals(claimed, exchange.requestId, "the answer carries this service's own ID, not the caller's claim")
        assertTrue(
            runCatching { UUID.fromString(exchange.requestId) }.isSuccess,
            "the ID this service mints is a UUID, got '${exchange.requestId}'",
        )

        val record = awaitSingleCompletion(exchange.requestId)
        assertEquals(exchange.requestId, record.get(RequestTelemetryFilter.FIELD_REQUEST_ID).asText(), "the minted ID is the correlation ID")
        assertFields(record, exchange.requestId, "POST", "/api/v1/lookups", 200)
        assertSentinelsAbsent("the log of the claimed-ID exchange")
        val claimCarriers = captured.list
            .filter { event -> event.loggerName.startsWith(APP_LOGGER_PREFIX) }
            .filter { event -> event.formattedMessage.contains(claimed) }
        assertTrue(claimCarriers.isEmpty(), "the log of the claimed-ID exchange repeats the claim '$claimed', in ${show(claimCarriers)}")
    }

    // ── the filter itself, on servlet mocks ─────────────────────────────────

    @Test
    fun `the id is set on the response before the chain and kept in a request attribute across it`() {
        val request = MockHttpServletRequest("GET", "/health")
        val response = MockHttpServletResponse()
        var seenDownstream: String? = null
        var responseHeaderDownstream: String? = null

        filter.doFilter(request, response, FilterChain { chained, chainedResponse ->
            seenDownstream = chained.getAttribute(RequestTelemetryFilter.REQUEST_ID_ATTRIBUTE) as? String
            responseHeaderDownstream = (chainedResponse as HttpServletResponse).getHeader(RequestTelemetryFilter.HEADER_NAME)
        })

        val requestId = checkNotNull(response.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "the filter answered without ${RequestTelemetryFilter.HEADER_NAME}" }
        assertEquals(requestId, seenDownstream, "the ID travels down the chain as a request attribute")
        assertEquals(requestId, responseHeaderDownstream, "the header is in place before any handler runs")
        assertFields(awaitSingleCompletion(requestId), requestId, "GET", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 200)
    }

    /**
     * The service generates every ID, so no arriving [RequestTelemetryFilter.HEADER_NAME]
     * value is adopted — not the well-formed claim a proxy would most like
     * honored, not an empty or oddly-shaped one, not either of two conflicting
     * ones. Each of these exchanges is answered with a fresh UUID, and its record
     * names that same UUID.
     */
    @Test
    fun `every incoming claim id is replaced with a fresh uuid that the record then names`() {
        for (claim in listOf("trace-1_2.3", "telemetry-claim-9d3f", "", "spaced claim", "quote\"claim", "braced{claim}", "a".repeat(65), "слон")) {
            captured.list.clear()
            val claimed = MockHttpServletRequest("GET", "/health").apply { addHeader(RequestTelemetryFilter.HEADER_NAME, claim) }
            val answered = MockHttpServletResponse()
            filter.doFilter(claimed, answered, FilterChain { _, _ -> })
            val minted = checkNotNull(answered.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "an incoming claim '$claim' still gets an ID header" }
            assertNotEquals(claim, minted, "'$claim' is not a claim this service repeats")
            assertTrue(runCatching { UUID.fromString(minted) }.isSuccess, "the replacement for '$claim' is a UUID, got '$minted'")
            assertEquals(
                minted,
                awaitSingleCompletion(minted).get(RequestTelemetryFilter.FIELD_REQUEST_ID).asText(),
                "the minted ID is what the record names, for the claim '$claim'",
            )
        }

        // Two headers are two claims; neither of them is the ID either.
        val doubled = MockHttpServletRequest("GET", "/health").apply {
            addHeader(RequestTelemetryFilter.HEADER_NAME, "claim-one")
            addHeader(RequestTelemetryFilter.HEADER_NAME, "claim-two")
        }
        val doubledResponse = MockHttpServletResponse()
        filter.doFilter(doubled, doubledResponse, FilterChain { _, _ -> })
        val minted = checkNotNull(doubledResponse.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "conflicting claims still get an ID" }
        assertTrue(runCatching { UUID.fromString(minted) }.isSuccess, "conflicting claims are replaced by a UUID, got '$minted'")
        assertEquals(
            listOf("claim-one", "claim-two").filter { claim -> minted != claim },
            listOf("claim-one", "claim-two"),
            "neither conflicting claim is the minted ID, got '$minted'",
        )
    }

    /** MVC stores a String or a PathPattern; both reach the record as the template text, and neither as the URI. */
    @Test
    fun `the route names the pattern MVC matched, in either form MVC stores it, or the fixed label`() {
        val asText = MockHttpServletRequest("GET", "/api/v1/cards/11111111-1111-1111-1111-111111111111").apply {
            setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/cards/{id}")
        }
        val textResponse = MockHttpServletResponse()
        filter.doFilter(asText, textResponse, FilterChain { _, _ -> })
        assertEquals(
            "/api/v1/cards/{id}",
            awaitSingleCompletion(textResponse.getHeader(RequestTelemetryFilter.HEADER_NAME)!!).get(RequestTelemetryFilter.FIELD_ROUTE).asText(),
            "a pattern MVC stored as text is written as that template",
        )

        val asPattern = MockHttpServletRequest("GET", "/api/v1/cards/22222222-2222-2222-2222-222222222222").apply {
            setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, PathPatternParser().parse("/api/v1/cards/{id}"))
        }
        val patternResponse = MockHttpServletResponse()
        filter.doFilter(asPattern, patternResponse, FilterChain { _, _ -> })
        assertEquals(
            "/api/v1/cards/{id}",
            awaitSingleCompletion(patternResponse.getHeader(RequestTelemetryFilter.HEADER_NAME)!!).get(RequestTelemetryFilter.FIELD_ROUTE).asText(),
            "a pattern MVC stored as a PathPattern is written as its own template text",
        )

        val unrouted = MockHttpServletRequest("GET", "/nowhere")
        val unroutedResponse = MockHttpServletResponse()
        filter.doFilter(unrouted, unroutedResponse, FilterChain { _, _ -> })
        assertEquals(
            RequestTelemetryFilter.UNCLASSIFIED_ROUTE,
            awaitSingleCompletion(unroutedResponse.getHeader(RequestTelemetryFilter.HEADER_NAME)!!).get(RequestTelemetryFilter.FIELD_ROUTE).asText(),
            "a request with no pattern behind it is unclassified, not guessed at",
        )
    }

    /**
     * The filter reads headers and attributes. A request whose body raises the
     * moment anything opens it is answered normally, and the body is never
     * opened: read attempts stay at zero, which is the claim, stated as a count
     * rather than as silence.
     */
    @Test
    fun `a body is never read, even when reading it would have failed`() {
        val request = UnreadableBodyRequest("POST", "/api/v1/lookups")
        val response = MockHttpServletResponse()

        filter.doFilter(request, response, FilterChain { _, _ -> })

        assertEquals(0, request.readAttempts.get(), "the telemetry filter opened the request body ${request.readAttempts.get()} times")
        assertEquals(200, response.status, "an unread body is not a failure")
        val requestId = checkNotNull(response.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "the exchange still got its ID" }
        assertFields(awaitSingleCompletion(requestId), requestId, "POST", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 200)
    }

    /**
     * A dispatch that fails is still one exchange with one record. What the
     * container will answer with is its own 500, and that is what the record says
     * — unless the response had already chosen a status, which is the other half
     * of the same rule and is tested beside it.
     */
    @Test
    fun `a dispatch that fails writes one record and the failure travels unchanged`() {
        val failure = RuntimeException("the dispatch broke")
        val request = MockHttpServletRequest("GET", "/api/v1/cards/33333333-3333-3333-3333-333333333333")
        val response = MockHttpServletResponse()

        val thrown = assertThrows<RuntimeException> {
            filter.doFilter(request, response, FilterChain { _, _ -> throw failure })
        }

        assertEquals(failure, thrown, "the filter records the exchange and then lets the failure through as it was")
        val requestId = checkNotNull(response.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "a failed exchange still carries its ID" }
        assertFields(awaitSingleCompletion(requestId), requestId, "GET", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 500)

        val decided = MockHttpServletRequest("GET", "/api/v1/cards/44444444-4444-4444-4444-444444444444")
        val decidedResponse = MockHttpServletResponse().apply { status = HttpServletResponse.SC_SERVICE_UNAVAILABLE }
        assertThrows<RuntimeException> {
            filter.doFilter(decided, decidedResponse, FilterChain { _, _ -> throw failure })
        }
        val decidedRequestId = checkNotNull(decidedResponse.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "a failed exchange still carries its ID" }
        assertFields(awaitSingleCompletion(decidedRequestId), decidedRequestId, "GET", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 503)
    }

    /**
     * The container's three end-of-exchange signals, aimed at one exchange: each
     * of completion, timeout, and error produces the record, and the two that
     * arrive afterwards produce nothing. A real lookup stream's async wiring is
     * the request suite's part; this one names the signals themselves.
     */
    @Test
    fun `completion timeout and error all record the exchange and only the first of them writes`() {
        for (first in listOf(Signal.COMPLETION, Signal.TIMEOUT, Signal.ERROR)) {
            captured.list.clear()
            val request = MockHttpServletRequest("POST", "/api/v1/lookups").apply { setAsyncSupported(true) }
            val response = MockHttpServletResponse()

            filter.doFilter(request, response, FilterChain { chained, _ -> chained.startAsync() })

            val requestId = checkNotNull(response.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "an async exchange carries its ID too" }
            assertEquals(0, completionsFor(requestId).size, "no record is written while the async exchange is still open")

            val context = checkNotNull(request.asyncContext as? MockAsyncContext) { "the filter is expected to find the started async context" }
            val listener = context.listeners.single()
            first.send(listener, context, request, response)
            assertEquals(1, completionsFor(requestId).size, "${first.name} ends the exchange and writes the record")

            Signal.values().forEach { signal -> signal.send(listener, context, request, response) }
            assertEquals(1, completionsFor(requestId).size, "the signals that follow ${first.name} write nothing more")
            assertFields(awaitSingleCompletion(requestId), requestId, "POST", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 200)
        }
    }

    /**
     * A filter mapped for every dispatcher type is run again by a re-dispatch. The
     * record belongs to the exchange, not to the dispatch that reaches it first,
     * so the second pass — which must still see the ID in the attribute — writes
     * nothing new.
     */
    @Test
    fun `a request run through the filter twice keeps one id and writes one record`() {
        val request = MockHttpServletRequest("GET", "/health")
        val response = MockHttpServletResponse()
        val ids = mutableListOf<String?>()
        val chain = FilterChain { chained, _ -> ids += chained.getAttribute(RequestTelemetryFilter.REQUEST_ID_ATTRIBUTE) as? String }

        filter.doFilter(request, response, chain)
        val requestId = checkNotNull(response.getHeader(RequestTelemetryFilter.HEADER_NAME)) { "the first pass sets the ID" }
        assertEquals(1, completionsFor(requestId).size, "the first pass writes the record")

        request.setDispatcherType(DispatcherType.FORWARD)
        filter.doFilter(request, response, chain)

        assertEquals(listOf(requestId, requestId), ids, "the re-dispatch still finds the same ID in the request attribute")
        assertEquals(1, completionsFor(requestId).size, "and the re-dispatch writes no second record: ${show(completionEvents())}")
        assertFields(awaitSingleCompletion(requestId), requestId, "GET", RequestTelemetryFilter.UNCLASSIFIED_ROUTE, 200)
    }

    // ── clients and doubles ─────────────────────────────────────────────────

    /** One streamed lookup: its ID from the response header, and its body still unread. */
    private inner class StreamExchange(val requestId: String, private val body: InputStream) {

        /** The whole stream as text, read to its end within a bounded budget. */
        fun drainBody(): String {
            val collected = ByteArrayOutputStream()
            val reader = Thread { body.use { collected.write(it.readAllBytes()) } }
            reader.isDaemon = true
            reader.start()
            reader.join(STREAM_BUDGET.toMillis())
            check(!reader.isAlive) { "the lookup stream stayed open past its ${STREAM_BUDGET.toSeconds()}s budget" }
            return collected.toString(StandardCharsets.UTF_8)
        }
    }

    /**
     * Starts a lookup and returns as soon as its headers arrive, which is while
     * the exchange is still open: `send` answers once the response has bytes, and
     * the first of them is the accepted frame, which the service emits before it
     * calls the provider.
     */
    private fun startLookup(phrase: String, query: String? = null, authorization: String? = null, claimedId: String? = null): StreamExchange {
        val builder = HttpRequest
            .newBuilder(URI("http://127.0.0.1:$port/api/v1/lookups${query ?: ""}"))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/json")
            .method("POST", HttpRequest.BodyPublishers.ofByteArray(lookupBody(phrase)))
        authorization?.let { builder.header("Authorization", it) }
        claimedId?.let { builder.header(RequestTelemetryFilter.HEADER_NAME, it) }

        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        assertEquals(200, response.statusCode(), "an admitted lookup is answered with a stream")
        return StreamExchange(
            checkNotNull(requestIdOf(response)) {
                "a served lookup carries ${RequestTelemetryFilter.HEADER_NAME}, got ${response.headers().map()}"
            },
            response.body(),
        )
    }

    private fun lookupBody(phrase: String): ByteArray =
        RECORD_FIELDS
            .writeValueAsString(
                linkedMapOf(
                    "phrase" to phrase,
                    "sourceLanguage" to "ru",
                    "targetLanguages" to listOf("de", "en"),
                ),
            )
            .toByteArray(StandardCharsets.UTF_8)

    /** The ID the response was answered with, or null when the answer carried none. */
    private fun requestIdOf(response: HttpResponse<*>): String? =
        response.headers().firstValue(RequestTelemetryFilter.HEADER_NAME).orElse(null)

    private fun get(path: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(REQUEST_TIMEOUT).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private val http: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build() }

    /** The servlet input stream of a request whose body raises when anything opens it. */
    private class UnreadableBodyRequest(method: String, path: String) : MockHttpServletRequest(method, path) {

        val readAttempts: AtomicInteger = AtomicInteger()

        override fun getInputStream(): ServletInputStream {
            readAttempts.incrementAndGet()
            throw IOException("a body opened by the telemetry filter fails here")
        }

        override fun getReader(): BufferedReader {
            readAttempts.incrementAndGet()
            throw IOException("a body opened by the telemetry filter fails here")
        }
    }

    /** One of the container's three end-of-exchange signals, aimed at one listener. */
    private enum class Signal {
        COMPLETION {
            override fun send(listener: AsyncListener, context: MockAsyncContext, request: MockHttpServletRequest, response: MockHttpServletResponse) =
                listener.onComplete(AsyncEvent(context, request, response))
        },
        TIMEOUT {
            override fun send(listener: AsyncListener, context: MockAsyncContext, request: MockHttpServletRequest, response: MockHttpServletResponse) =
                listener.onTimeout(AsyncEvent(context, request, response))
        },
        ERROR {
            override fun send(listener: AsyncListener, context: MockAsyncContext, request: MockHttpServletRequest, response: MockHttpServletResponse) =
                listener.onError(AsyncEvent(context, request, response))
        },
        ;

        abstract fun send(listener: AsyncListener, context: MockAsyncContext, request: MockHttpServletRequest, response: MockHttpServletResponse)
    }

    /**
     * The provider this suite drives: it reports the instant a lookup reaches it,
     * holds its final content until the test opens the gate, and re-sources the
     * one document it knows to the key it is asked about, which is what makes any
     * submitted phrase — including a sentinel — valid generated output for the
     * lookup layer to persist.
     *
     * A call whose gate never opens answers §4's `provider_timeout` failure
     * rather than holding forever, so a test that forgets to release ends its own
     * exchange inside §6's provider budget instead of hanging.
     */
    private class HeldGenerationProvider : LookupProvider {

        val calls: AtomicInteger = AtomicInteger()

        /** Counts down the moment a lookup reaches the adapter, before it is held. */
        private var entered = CountDownLatch(1)

        /** Opened by [release]; while shut, the call's final content is still ahead of it. */
        private var gate = CountDownLatch(1)

        private val provenance = GeneratedProvenance("held", "held-double", "test-1")

        val callCount: Int get() = calls.get()

        /** The one document, read from the classpath the first time a generation asks for it. */
        private val fixture: CardContent by lazy {
            val text = checkNotNull(javaClass.classLoader.getResourceAsStream(HELD_FIXTURE)) {
                "$HELD_FIXTURE is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
            }.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            DomainJson.mapper.readValue(text, CardContent::class.java)
        }

        fun reset() {
            calls.set(0)
            entered = CountDownLatch(1)
            gate = CountDownLatch(1)
        }

        /** True once a lookup has reached the adapter, which is what tells a test its exchange is really mid-lookup. */
        fun awaitEntry(budget: Duration): Boolean = entered.await(budget.toMillis(), TimeUnit.MILLISECONDS)

        fun release() {
            gate.countDown()
        }

        override fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult {
            calls.incrementAndGet()
            entered.countDown()
            val content = generatedContentFor(request.key)
            onPreview.onPreview(previewOf(content))
            val opened =
                try {
                    gate.await(HOLD_CEILING.toMillis(), TimeUnit.MILLISECONDS)
                } catch (@Suppress("SwallowedException") cancelled: InterruptedException) {
                    // The exchange this call belongs to was cancelled: the flag is
                    // restored for the caller to see, and the call answers the
                    // failure the port requires of an adapter that never got an
                    // answer out.
                    Thread.currentThread().interrupt()
                    false
                }
            if (!opened) {
                return ProviderResult.Failed(ProviderFailure.Timeout)
            }
            return ProviderResult.Generated(content, provenance)
        }

        private fun generatedContentFor(key: LookupKey): CardContent {
            val content = fixture.copy(source = CardSource(key.normalizedPhrase, key.sourceLanguage))
            val violations = CardContentValidator.validateGeneratedContent(content, key)
            check(violations.isEmpty()) { "the double's content must be valid generated output for '$key', got $violations" }
            return content
        }

        private fun previewOf(content: CardContent): LookupPreview {
            val target = content.targets.first()
            return LookupPreview(content.meaning, target.language, target.variants.first())
        }
    }
}

/** Writes the field objects a test reads back out of a record's message. */
private val RECORD_FIELDS: ObjectMapper = ObjectMapper()

/** Keeps an assertion message about a stream body short enough to read. */
private fun clip(text: String): String = if (text.length <= 400) text else "${text.take(400)}…"
