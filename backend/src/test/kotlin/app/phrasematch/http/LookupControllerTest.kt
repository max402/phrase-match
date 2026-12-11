package app.phrasematch.http

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.FixtureLookupProvider
import app.phrasematch.provider.LookupProvider
import app.phrasematch.provider.PreviewSink
import app.phrasematch.provider.ProviderFailure
import app.phrasematch.provider.ProviderRequest
import app.phrasematch.provider.ProviderResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import app.phrasematch.storage.JdbcCardStore
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * T-008's HTTP suite: `POST /api/v1/lookups` over a **real loopback socket**,
 * against the real Tomcat, the real MVC async stack, [LookupController] and its
 * [LookupErrorHandler], [ApiRequestGuard] as registered by
 * [StreamingHttpConfiguration], and the production [app.phrasematch.storage.JdbcCardStore]
 * on a Testcontainers PostgreSQL.
 *
 * The client here is a byte-level one on purpose — `HttpURLConnection`, `HttpClient`,
 * and MockMvc all buffer, and every one of them buffers exactly what this task is
 * about. This one writes request bytes, reads response bytes as they arrive, and
 * assembles §4's frames from them itself, so "preview bytes are readable before
 * completion" is an observation about the socket rather than an inference from an
 * event log. Frame assembly is deliberately strict where §4 is strict and tolerant
 * where §4 is tolerant: a frame is dispatched only on its blank line, its `data:`
 * line must hold exactly one JSON object (read through [DomainJson]'s
 * trailing-token rule), unknown fields and comments are ignored, and every line and
 * every whole frame must decode as complete UTF-8 text — a frame the container cut
 * in the middle of a multi-byte character fails here instead of arriving as
 * replacement characters.
 *
 * The provider is a double the test drives, and in its gated mode it hands over a
 * preview and then blocks inside `generate` until the test releases it — the task's
 * "pauses completion until the test observes a full preview". The double raises its
 * "still working" flag *before* handing the preview over, so observing the frame on
 * the wire proves the lookup was still running, with no polling and no race.
 *
 * Waits are bounded everywhere: a missing frame, a stalled stream, or an
 * unreleased gate fails with a message rather than hanging, and the stream's own
 * §6 ten-second ceiling means a broken server ends the response before the client's
 * read budget does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(LookupControllerTest.ControlledDoubles::class)
class LookupControllerTest {

    /**
     * Replaces the fixture provider and the JDBC store behind the production
     * [app.phrasematch.lookup.LookupService] with the two doubles this suite
     * drives. Both are `@Primary`, so the service's own constructor injection
     * picks them; everything below the port is the production code.
     */
    @TestConfiguration
    open class ControlledDoubles {

        @Bean
        @Primary
        open fun controlledProvider(): LookupProvider = ControlledProvider()

        @Bean
        @Primary
        open fun controlledCardStore(jdbcCardStore: JdbcCardStore): CardStore = GateableCardStore(jdbcCardStore)
    }

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432
        private const val SEED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** §4's cap, mirrored from the guard for the boundary tests. */
        private const val BODY_CAP = 32 * 1024

        /** §6's client allowance: longer than the server's own stream ceiling, so only a real stall times out. */
        private const val READ_BUDGET_MILLIS = 12_000

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(DockerImageName.parse("postgres:18"))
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

    @LocalServerPort private var port: Int = 0

    @Autowired private lateinit var provider: ControlledProvider

    @Autowired private lateinit var store: GateableCardStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    @Autowired private lateinit var streamWorkers: ThreadPoolTaskExecutor

    @Autowired private lateinit var handlerAdapter: RequestMappingHandlerAdapter

    private val seedContent: CardContent by lazy { contentOf(SEED_FIXTURE) }
    private val seedPhrase: String get() = seedContent.source.phrase
    private val coldPhrase: String get() = provider.fixture.source.phrase

    private val loopback: Loopback get() = Loopback(port)

    @BeforeEach
    fun resetToSeededState() {
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
        provider.reset()
        store.reset()
        check(store.findCard(keyOf(coldPhrase)) == null) {
            "'$coldPhrase' is the cold-lookup subject of §8 and must not be one of the seeded cards"
        }
    }

    // ── the stream itself ───────────────────────────────────────────────────

    @Test
    fun `a stored lookup streams accepted then complete, with no preview between them`() {
        loopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
            assertEquals(200, stream.status, "an admitted lookup is answered with a stream")
            assertStreamHeaders(stream)

            val accepted = stream.awaitFrame("accepted")
            assertFrameShape(accepted, "accepted")
            assertEquals(
                setOf("requestId"),
                accepted.json.fieldNames().asSequence().toSet(),
                "§4's accepted event carries its request id and nothing else",
            )
            val requestId = accepted.json.get("requestId").asText()
            assertTrue(
                runCatching { UUID.fromString(requestId) }.isSuccess,
                "§4's accepted event carries a contract UUID as its request id, got '$requestId'",
            )
            val complete = stream.awaitFrame("complete")
            assertFrameShape(complete, "complete")
            assertEquals(setOf("card", "servedFrom"), complete.json.fieldNames().asSequence().toSet(), "§4's complete event")
            assertEquals("stored", complete.json.get("servedFrom").asText(), "a stored answer is served from storage")
            val card = complete.json.get("card")
            assertEquals(
                setOf("id", "revision", "updatedAt", "provenance", "content"),
                card.fieldNames().asSequence().toSet(),
                "the complete event carries the §3 Card envelope",
            )
            assertEquals(1, card.get("revision").asInt(), "a seed is at revision 1")
            assertEquals("seed", card.get("provenance").get("origin").asText(), "a seed stays a seed")
            assertEquals(fixtureDocument(SEED_FIXTURE), card.get("content"), "stored content round-trips unchanged")
            assertEquals(seedPhrase, card.get("content").get("source").get("phrase").asText(), "the display form the seed carries")
            assertEquals(
                CanonicalUtc.format(checkNotNull(store.findCard(keyOf(seedContent))) { "the seed is still stored" }.updatedAt),
                card.get("updatedAt").asText(),
                "the card envelope's instant is the canonical UTC form §3 fixes",
            )

            stream.awaitEnd("complete")
        }

        assertEquals(0, provider.callCount, "a stored answer never reaches the provider")
        assertEquals(1, rowCount("lookup_history"), "a completed stored lookup is recorded")
        val stored = checkNotNull(store.findCard(keyOf(seedContent))) { "the seed card is still there" }
        assertEquals(1L, stored.revision, "reading a card for a lookup does not touch it")
    }

    @Test
    fun `each lookup gets its own request id and its own history row`() {
        val ids = listOf(1, 2).map {
            loopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
                val id = stream.awaitFrame("accepted").json.get("requestId").asText()
                stream.awaitFramesToTheEnd()
                id
            }
        }
        assertNotEquals(ids[0], ids[1], "a request id identifies one request, not the card both lookups found")
        assertEquals(2, rowCount("lookup_history"), "history records each lookup, including the second one on the same key")
        assertEquals(2, rowCount("card_documents"), "and a stored answer writes no card")
    }

    @Test
    fun `a cold lookup streams accepted, preview, and exactly one complete, each as a whole frame`() {
        loopback.exchange(Request(body = lookupBody(coldPhrase))).use { stream ->
            assertEquals(200, stream.status)
            assertStreamHeaders(stream)

            val frames = stream.awaitFramesToTheEnd()
            assertEquals(
                listOf("accepted", "preview", "complete"),
                frames.map { it.name },
                "§4's event order for a cold lookup, terminal event last",
            )
            frames.forEach { frame -> assertFrameShape(frame, frame.name ?: "unnamed") }
            assertEquals(1, frames.count { it.name == "complete" || it.name == "lookup_error" }, "exactly one terminal event")

            val complete = frames.last()
            assertEquals("generated", complete.json.get("servedFrom").asText(), "a fresh answer is served from generation")
            val provenance = complete.json.get("card").get("provenance")
            assertEquals("generated", provenance.get("origin").asText())
            assertEquals("controlled", provenance.get("provider").asText(), "the run that made the card is identifiable")
            assertEquals(1, complete.json.get("card").get("revision").asInt())

            // The multi-byte text the contract is written in survives the framing whole.
            assertTrue(
                complete.raw.contains(provider.fixture.meaning),
                "the Cyrillic meaning arrives as whole UTF-8, got ${showable(complete.raw)}",
            )
            assertTrue(
                complete.raw.contains(provider.fixture.targets.first().variants.first().phrase),
                "the target text arrives as whole UTF-8 too, got ${showable(complete.raw)}",
            )
        }

        val coldKey = keyOf(coldPhrase)
        val generated = checkNotNull(store.findCard(coldKey)) { "the completed generation was persisted" }
        assertEquals(1L, generated.revision)
        assertEquals("controlled", (generated.provenance as GeneratedProvenance).provider)
        assertEquals(
            provider.fixture.copy(source = CardSource(coldKey.normalizedPhrase, coldKey.sourceLanguage)),
            generated.content,
            "the answer the stream carried is the answer that was stored",
        )
        assertEquals(1, rowCount("lookup_history"), "and recorded once")
    }

    /**
     * The task's pinned case: the preview is readable on the socket while the
     * provider is still working. The double blocks after handing the preview over
     * and before its final content, so the frame the client has read and the
     * provider still inside `generate` are both true at once.
     */
    @Test
    fun `a preview arrives in full on the loopback socket while the provider is still working`() {
        provider.mode = ControlledProvider.Mode.GATED

        loopback.exchange(Request(body = lookupBody(coldPhrase))).use { stream ->
            assertEquals(200, stream.status)
            assertStreamHeaders(stream)

            stream.awaitFrame("accepted")
            val preview = stream.awaitFrame("preview")
            assertFrameShape(preview, "preview")
            assertEquals(
                setOf("meaning", "language", "variant"),
                preview.json.fieldNames().asSequence().toSet(),
                "§4's preview event",
            )
            assertEquals("de", preview.json.get("language").asText(), "the preview names the target it answers")
            assertEquals(
                fixtureDocument(FixtureLookupProvider.FIXTURE_RESOURCE).get("targets").get(0).get("variants").get(0),
                preview.json.get("variant"),
                "the preview carries the ranked variant it was built from, with its example",
            )

            assertTrue(
                provider.isAwaitingCompletion,
                "the preview frame reached the client while the provider was still inside generate",
            )
            stream.noMoreFramesWithin(750, "the lookup is unfinished, so the stream must carry nothing else yet")

            provider.releaseCompletion()
            val complete = stream.awaitFrame("complete")
            assertFrameShape(complete, "complete")
            assertEquals("generated", complete.json.get("servedFrom").asText())
            stream.awaitEnd("complete")
        }

        assertEquals(1, provider.callCount, "the gated provider was asked once")
        val generated = checkNotNull(store.findCard(keyOf(coldPhrase))) { "the released generation was persisted" }
        assertEquals(1L, generated.revision, "the card that arrived after the preview is complete, not partial")
        assertEquals(1, rowCount("lookup_history"), "and recorded once")
    }

    @Test
    fun `a typed provider failure ends the stream with one lookup_error and persists nothing`() {
        val cases = listOf(
            ControlledProvider.Mode.UNSUPPORTED to ("unsupported_phrase" to false),
            ControlledProvider.Mode.TIMEOUT to ("provider_timeout" to true),
            ControlledProvider.Mode.UNAVAILABLE to ("provider_unavailable" to true),
        )
        for ((mode, expectation) in cases) {
            val (code, retryable) = expectation
            val phrase = "фраза без ответа $mode"
            provider.reset()
            provider.mode = mode

            loopback.exchange(Request(body = lookupBody(phrase))).use { stream ->
                assertEquals(200, stream.status, "$mode: the stream opens before the provider's verdict, so the failure is an event")
                assertStreamHeaders(stream)

                val frames = stream.awaitFramesToTheEnd()
                assertEquals(listOf("accepted", "lookup_error"), frames.map { it.name }, "$mode's stream")
                assertFrameShape(frames.first(), "accepted")
                assertFrameShape(frames.last(), "lookup_error")

                val error = frames.last().json
                assertEquals(
                    setOf("code", "message", "retryable"),
                    error.fieldNames().asSequence().toSet(),
                    "a lookup_error is §4's envelope shape",
                )
                assertEquals(code, error.get("code").asText(), "$mode maps to §4's stream code")
                assertEquals(retryable, error.get("retryable").asBoolean(), "§4's retry behavior for $code")
                assertTrue(error.get("message").asText().isNotBlank(), "the failure is explained")

                assertEquals(1, provider.callCount, "$mode: the provider was asked once")
                assertNull(store.findCard(keyOf(phrase)), "$mode persists no card")
            }
        }

        assertEquals(2, rowCount("card_documents"), "no failure wrote a card")
        assertEquals(0, rowCount("lookup_history"), "§4: a failed lookup has no history entry")
    }

    // ── failures that come before the stream (§4) ───────────────────────────

    @Test
    fun `a request the contract cannot answer is refused before any lookup starts`() {
        val cases = listOf(
            Refusal("a truncated JSON body", Request(body = "{\"phrase\": \"а\"".toByteArray(StandardCharsets.UTF_8)), "invalid_request", 400),
            Refusal(
                "a property the contract does not define",
                Request(body = bodyWithExtraProperty()),
                "invalid_request",
                400,
            ),
            Refusal("two JSON documents in one body", Request(body = twoDocumentsBody()), "invalid_request", 400),
            Refusal("a blank phrase", Request(body = lookupBody("   ")), "invalid_request", 400),
            Refusal("a phrase past §3's 160 code points", Request(body = lookupBody("а".repeat(161))), "invalid_request", 400),
            Refusal(
                "targets in the wrong order",
                Request(body = """{"phrase":"делать из мухи слона","sourceLanguage":"ru","targetLanguages":["en","de"]}"""
                    .toByteArray(StandardCharsets.UTF_8)),
                "invalid_request",
                400,
            ),
            Refusal(
                "one target instead of two",
                Request(body = """{"phrase":"делать из мухи слона","sourceLanguage":"ru","targetLanguages":["de"]}"""
                    .toByteArray(StandardCharsets.UTF_8)),
                "invalid_request",
                400,
            ),
            Refusal("a body that is not valid UTF-8", Request(body = malformedUtf8Body()), "invalid_request", 400),
            Refusal("a text/plain body", Request(body = lookupBody(coldPhrase), contentType = "text/plain"), "unsupported_media_type", 415),
            Refusal("no Content-Type at all", Request(body = lookupBody(coldPhrase), contentType = null), "unsupported_media_type", 415),
            Refusal("a wildcard that might be JSON", Request(body = lookupBody(coldPhrase), contentType = "application/*+json"), "unsupported_media_type", 415),
            Refusal("an Origin that is not this service's", Request(body = lookupBody(coldPhrase), origin = "http://127.0.0.1:5500"), "forbidden_origin", 403),
            Refusal("an Origin naming another host", Request(body = lookupBody(coldPhrase), origin = "http://phrasematch.example"), "forbidden_origin", 403),
            Refusal("a Host that is not loopback", Request(body = lookupBody(coldPhrase), hostHeader = "phrasematch.example:$port"), "forbidden_origin", 403),
            Refusal("a Host aimed at another port", Request(body = lookupBody(coldPhrase), hostHeader = "127.0.0.1:9"), "forbidden_origin", 403),
            Refusal("a body above the cap with a declared length", Request(body = paddedBody(BODY_CAP + 1)), "payload_too_large", 413),
            Refusal("a chunked body above the cap", Request(body = paddedBody(BODY_CAP + 1), chunked = true), "payload_too_large", 413),
        )
        for (case in cases) {
            loopback.exchange(case.request).use { refusal ->
                assertEquals(case.status, refusal.status, "${case.what} answers §4's status")
                assertEquals(
                    "application/json",
                    refusal.header("Content-Type")?.substringBefore(';')?.lowercase(),
                    "${case.what} is refused with the §4 envelope, not with a stream",
                )
                val envelope = refusal.jsonDocument()
                assertEquals(
                    setOf("code", "message", "retryable"),
                    envelope.fieldNames().asSequence().toSet(),
                    "${case.what} answers exactly §4's envelope",
                )
                assertEquals(case.code, envelope.get("code").asText(), case.what)
                assertFalse(envelope.get("retryable").asBoolean(), "${case.code} is not retryable, whatever the reason here")
                assertTrue(envelope.get("message").asText().isNotBlank(), "the refusal says why: ${envelope.get("message")}")
            }
        }

        assertEquals(0, provider.callCount, "a refused request never reached the provider")
        assertEquals(2, rowCount("card_documents"), "a refused request wrote no card")
        assertEquals(0, rowCount("lookup_history"), "a refused request started no lookup")
    }

    /** §4's requests that *are* allowed through, on the same three checks that refused the others. */
    @Test
    fun `the service's own origin is served, whether it comes from a native client, the proxy, or the browser itself`() {
        // No Origin at all: the macOS app (§2), and the local browser proxy, which
        // checks the browser's Origin itself and leaves it off the upstream request.
        loopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
            assertEquals(200, stream.status, "a native client or the proxy is served with no Origin to check")
            stream.awaitFramesToTheEnd()
        }
        // An Origin naming this service's own scheme, host, and port: a browser talking to the service directly.
        loopback.exchange(Request(body = lookupBody(seedPhrase), origin = "http://127.0.0.1:$port")).use { stream ->
            assertEquals(200, stream.status, "the service's own origin is allowed")
            stream.awaitFramesToTheEnd()
        }
        // A concrete `+json` subtype is a JSON body under §4, not a foreign type.
        loopback.exchange(Request(body = lookupBody(seedPhrase), contentType = "application/problem+json")).use { stream ->
            assertEquals(200, stream.status, "a concrete +json type is accepted as the JSON body it is")
            stream.awaitFramesToTheEnd()
        }
    }

    /** §4's 32 KiB cap decided on bytes, with the byte on either side of the line tested. */
    @Test
    fun `the body cap admits exactly 32 KiB and refuses one byte more, chunked or declared`() {
        for (chunked in listOf(false, true)) {
            val kind = if (chunked) "chunked" else "Content-Length"
            loopback.exchange(Request(body = paddedBody(BODY_CAP), chunked = chunked)).use { atTheCap ->
                assertEquals(400, atTheCap.status, "a $kind body of exactly the cap is not a size refusal")
                assertEquals(
                    "invalid_request",
                    refusalEnvelope(atTheCap).get("code").asText(),
                    "a body at the cap reached decoding, which is where its phrase length fails",
                )
            }
            loopback.exchange(Request(body = paddedBody(BODY_CAP + 1), chunked = chunked)).use { refusal ->
                assertEquals(413, refusal.status, "a $kind body one byte over the cap is refused before decoding")
                assertEquals("payload_too_large", refusalEnvelope(refusal).get("code").asText())
            }
        }
        assertEquals(0, provider.callCount, "the cap is applied before a lookup could start")
    }

    // ── capacity and the client going away (§6, §4) ──────────────────────────

    @Test
    fun `a twelfth concurrent submission is refused before any stream opens`() {
        // The provider fails fast here on purpose: once the storage reads are
        // released the blocked lookups should finish rather than park, so the
        // "capacity came back" step below waits on the pool, not on a gate.
        provider.mode = ControlledProvider.Mode.UNSUPPORTED
        store.holdReads()
        val inFlight = (1..StreamingHttpConfiguration.STREAM_CAPACITY).map { index ->
            loopback.send(Request(body = lookupBody("фраза, занявшая поток $index")))
        }
        try {
            awaitWithin(READ_BUDGET_MILLIS.toLong(), "the pool to fill with the submissions it was given") {
                streamWorkers.activeCount == StreamingHttpConfiguration.STREAM_WORKERS &&
                    streamWorkers.queueSize == StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY
            }
            assertEquals(
                StreamingHttpConfiguration.STREAM_WORKERS,
                store.heldLookups,
                "every worker is inside the storage read a lookup does first",
            )
            assertEquals(0, provider.callCount, "a lookup blocked at the store has not reached the provider")

            loopback.exchange(Request(body = lookupBody("сверх ёмкости"))).use { refusal ->
                assertEquals(503, refusal.status, "over capacity is a refusal with a status, not a place in a queue")
                val envelope = refusalEnvelope(refusal)
                assertEquals("busy", envelope.get("code").asText(), "§4's overload code")
                assertTrue(envelope.get("retryable").asBoolean(), "§4 makes overload retryable")
                assertEquals(
                    "application/json",
                    refusal.header("Content-Type")?.substringBefore(';')?.lowercase(),
                    "a refusal is a plain JSON answer, with no stream half-open behind it",
                )
                assertFalse(envelope.toString().startsWith("event:"), "and its body is not a stream")
            }
        } finally {
            inFlight.forEach { socket -> runCatching { socket.close() } }
            store.releaseReads()
        }

        awaitWithin(READ_BUDGET_MILLIS.toLong(), "the released streams to finish and hand their workers back") {
            streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
        }
        loopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
            assertEquals(200, stream.status, "capacity came back: the pool serves again")
            assertEquals(
                listOf("accepted", "complete"),
                stream.awaitFramesToTheEnd().map { it.name },
                "and the stream it opens is a normal one",
            )
        }
    }

    @Test
    fun `a client that goes away mid-stream leaves whole data behind and frees its worker`() {
        provider.mode = ControlledProvider.Mode.GATED
        val coldKey = keyOf(coldPhrase)
        val stream = loopback.exchange(Request(body = lookupBody(coldPhrase)))
        try {
            stream.awaitFrame("accepted")
            val preview = stream.awaitFrame("preview")
            assertEquals("preview", preview.name, "the client read a real preview before it left")
            assertTrue(provider.isAwaitingCompletion, "and left while the lookup was still running")
            stream.closeAbruptly()
        } finally {
            provider.releaseCompletion()
            runCatching { stream.close() } // already closed on the happy path; a socket must not outlive the test
        }
        // Wait for the lookup to be over end to end — provider returned, worker
        // handed back — so the data assertions below read a settled store rather
        // than a transaction that is still in flight. §6's stream ceiling bounds
        // the wait even if the server never notices the gone client.
        awaitWithin(READ_BUDGET_MILLIS.toLong(), "the disconnected lookup to finish and release its worker") {
            !provider.isAwaitingCompletion && streamWorkers.activeCount == 0
        }

        // §4: a stream that ends before its terminal event is an interrupted
        // lookup, and the only data outcomes are nothing, or a whole card with its
        // history row — never a partially saved card.
        val card = store.findCard(coldKey)
        if (card == null) {
            assertEquals(0, rowCount("lookup_history"), "no card means no history row either")
        } else {
            assertEquals(1L, card.revision, "the card that survived is a complete one")
            assertEquals("controlled", (card.provenance as GeneratedProvenance).provider)
            assertEquals(
                provider.fixture.copy(source = CardSource(coldKey.normalizedPhrase, coldKey.sourceLanguage)),
                card.content,
                "with its whole content, not part of it",
            )
            assertEquals(1, rowCount("lookup_history"), "and its history row went with it")
        }

        provider.mode = ControlledProvider.Mode.GENERATE
        loopback.exchange(Request(body = lookupBody("последующий поиск"))).use { next ->
            assertEquals(200, next.status, "the disconnected lookup released its worker")
            assertEquals(
                listOf("accepted", "preview", "complete"),
                next.awaitFramesToTheEnd().map { it.name },
                "and its generation slot, so a later cold lookup still streams",
            )
        }
    }

    // ── the guard's reach, and the §6 bounds ─────────────────────────────────

    @Test
    fun `the guard guards the api tree and leaves health to itself`() {
        val alien = "phrasematch.example:$port"
        loopback.exchange(Request(body = lookupBody(seedPhrase), hostHeader = alien)).use { refusal ->
            assertEquals(403, refusal.status, "an api route requires the service's own loopback Host")
            assertEquals("forbidden_origin", refusalEnvelope(refusal).get("code").asText())
        }
        loopback.get("/health", hostHeader = alien, origin = "http://phrasematch.example").use { health ->
            assertEquals(200, health.status, "§2 keeps /health the unguarded local probe it is defined as")
        }
        loopback.get("/api/v1/lookups", hostHeader = alien).use { refusal ->
            assertEquals(403, refusal.status, "the guard runs before routing, so even a method mismatch reports the access verdict")
        }
    }

    @Test
    fun `the stream is bounded by four workers, a queue of eight, and a ten-second ceiling`() {
        assertEquals(
            StreamingHttpConfiguration.STREAM_WORKERS,
            streamWorkers.corePoolSize,
            "§6: four bounded MVC streaming workers",
        )
        assertEquals(
            StreamingHttpConfiguration.STREAM_WORKERS,
            streamWorkers.maxPoolSize,
            "the pool does not quietly grow past the four workers it was bounded at",
        )
        assertEquals(
            StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY,
            streamWorkers.queueCapacity,
            "§6: a queue of eight behind them",
        )
        val asyncTimeout = asyncRequestTimeoutMillis()
        assertEquals(
            StreamingHttpConfiguration.STREAM_TIMEOUT.toMillis(),
            asyncTimeout,
            "§6: MVC's async ceiling is the server's ten-second stream bound, so a stalled stream is ended rather than held",
        )
        assertTrue(asyncTimeout > 0, "the ceiling is a real timeout, not the container's default")
    }

    // ── doubles ──────────────────────────────────────────────────────────────

    /**
     * A provider whose behavior *and timing* the test drives. In gated mode it
     * hands its preview over and then blocks inside [LookupProvider.generate]
     * until the test releases it, which is what makes the preview-before-completion
     * claim observable from the client's side. [isAwaitingCompletion] is raised
     * **before** the preview is handed over, so a client that has read a preview
     * frame has provably read it while this provider was still running — no
     * polling, and no ordering luck.
     *
     * Its bounded wait follows the rule the architect note on T-008 pins for
     * adapters: the budget is `deadlineNanos - start` and the work spent is
     * `now - start`, so the two are compared as differences and stay right across
     * a `System.nanoTime` wrap. (The note leaves the fixture adapter's absolute
     * comparison to T-018; this double does not repeat it.)
     */
    private class ControlledProvider : LookupProvider {

        enum class Mode { GENERATE, GATED, UNSUPPORTED, TIMEOUT, UNAVAILABLE }

        @Volatile
        var mode: Mode = Mode.GENERATE

        /** The one document this provider knows, re-sourced to whatever key it is asked about. */
        val fixture: CardContent by lazy {
            val text = checkNotNull(ControlledProvider::class.java.classLoader.getResourceAsStream(FIXTURE_PATH)) {
                "$FIXTURE_PATH is not on the test classpath"
            }.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            DomainJson.mapper.readValue(text, CardContent::class.java)
        }

        private val awaiting = AtomicBoolean(false)
        private val calls = AtomicInteger()
        private val provenance = GeneratedProvenance("controlled", "controlled-double", "test-1")

        @Volatile
        private var gate = CountDownLatch(1)

        val isAwaitingCompletion: Boolean get() = awaiting.get()
        val callCount: Int get() = calls.get()

        fun reset() {
            mode = Mode.GENERATE
            awaiting.set(false)
            calls.set(0)
            gate = CountDownLatch(1)
        }

        /** Lets a gated generation finish. */
        fun releaseCompletion() {
            gate.countDown()
        }

        override fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult {
            calls.incrementAndGet()
            val content = generatedContentFor(request.key)
            return when (mode) {
                Mode.GENERATE -> {
                    onPreview.onPreview(previewOf(content))
                    ProviderResult.Generated(content, provenance)
                }

                Mode.GATED -> {
                    awaiting.set(true)
                    try {
                        onPreview.onPreview(previewOf(content))
                        if (!awaitCompletion(request)) return ProviderResult.Failed(ProviderFailure.Timeout)
                    } finally {
                        awaiting.set(false)
                    }
                    ProviderResult.Generated(content, provenance)
                }

                Mode.UNSUPPORTED -> ProviderResult.Failed(ProviderFailure.UnsupportedPhrase)
                Mode.TIMEOUT -> ProviderResult.Failed(ProviderFailure.Timeout)
                Mode.UNAVAILABLE -> ProviderResult.Failed(ProviderFailure.Unavailable)
            }
        }

        /** Blocks until [releaseCompletion], this request's deadline, or an interrupt ends the wait. */
        private fun awaitCompletion(request: ProviderRequest): Boolean {
            val started = System.nanoTime()
            val budget = request.deadlineNanos - started
            if (budget <= 0L) return false
            while (true) {
                val left = budget - (System.nanoTime() - started)
                if (left <= 0L) return false
                try {
                    if (gate.await(minOf(left, DEADLINE_SLICE_NANOS), TimeUnit.NANOSECONDS)) return true
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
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

    /**
     * The production JDBC store with one switch: [holdReads] makes [findCard] wait.
     * That is the first thing a lookup does after admission, so the pool can be
     * filled with lookups that are genuinely mid-flight — each holding a worker,
     * and holding no database connection, because the wait happens before the
     * delegate is called and the controller has already handed the request to async
     * processing, so no Tomcat thread is held either.
     */
    private class GateableCardStore(private val delegate: CardStore) : CardStore {

        @Volatile
        private var hold: CountDownLatch? = null

        private val held = AtomicInteger()

        val heldLookups: Int get() = held.get()

        fun reset() {
            hold?.countDown()
            hold = null
        }

        fun holdReads() {
            check(hold == null) { "storage reads are already held" }
            hold = CountDownLatch(1)
        }

        fun releaseReads() {
            val gate = checkNotNull(hold) { "storage reads were not held" }
            hold = null
            gate.countDown()
        }

        override fun findCard(key: LookupKey): Card? {
            val gate = hold ?: return delegate.findCard(key)
            held.incrementAndGet()
            try {
                check(gate.await(HOLD_BUDGET_SECONDS, TimeUnit.SECONDS)) {
                    "storage reads were held for $HOLD_BUDGET_SECONDS s without the test releasing them"
                }
            } finally {
                held.decrementAndGet()
            }
            return delegate.findCard(key)
        }

        override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
            delegate.recordStoredLookup(key, submittedPhrase, lookedUpAt)

        override fun insertGeneratedCard(submission: GeneratedCard): Card = delegate.insertGeneratedCard(submission)
    }

    // ── assertions and fixtures ──────────────────────────────────────────────

    private data class Refusal(val what: String, val request: Request, val code: String, val status: Int)

    /** §4's headers for a stream that has been admitted: its media type, UTF-8, and no-cache. */
    private fun assertStreamHeaders(stream: Response) {
        val contentType = checkNotNull(stream.header("Content-Type")) { "§4's stream names its media type, headers were ${stream.headersSeen()}" }
        val media = MediaType.parseMediaType(contentType)
        assertEquals("text", media.type.lowercase(), "the lookup route answers text/event-stream, got '$contentType'")
        assertEquals("event-stream", media.subtype.lowercase(), "the lookup route answers text/event-stream, got '$contentType'")
        assertEquals("utf-8", media.charset?.name()?.lowercase(), "§4's frames are UTF-8 and the response says so, got '$contentType'")

        val cacheControl = checkNotNull(stream.header("Cache-Control")) { "§4: streams carry no-cache headers" }
        val directives = cacheControl.split(',').map { it.trim().lowercase() }
        assertTrue("no-cache" in directives, "no-cache on the stream, got '$cacheControl'")
        assertTrue("no-store" in directives, "the body is a single-use stream, got '$cacheControl'")
        assertTrue("no-transform" in directives, "a proxy may not rewrite the frames, got '$cacheControl'")
    }

    /**
     * §4's frame, asserted on the bytes the server wrote: an `event:` line naming
     * the event, one `data:` line holding the event's one JSON object, and the
     * blank line that dispatches it — nothing else, and no line break inside the
     * payload that would split the frame in two.
     */
    private fun assertFrameShape(frame: Frame, name: String) {
        assertEquals(name, frame.name, "a frame names its event, got ${showable(frame.raw)}")
        val head = "event: $name\n"
        assertTrue(frame.raw.startsWith(head), "a frame starts with its event line, got ${showable(frame.raw)}")
        assertTrue(frame.raw.endsWith("\n\n"), "a frame ends with the dispatching blank line, got ${showable(frame.raw)}")
        val dataLine = frame.raw.substring(head.length).removeSuffix("\n\n")
        assertTrue(dataLine.startsWith("data: "), "the payload rides one data: line, got ${showable(frame.raw)}")
        assertFalse(dataLine.contains('\n'), "one data line holds the whole event, got ${showable(frame.raw)}")
        assertEquals(frame.json, DomainJson.readDocument(dataLine.removePrefix("data: ")), "the data line is the frame's one JSON object")
    }

    private fun refusalEnvelope(refusal: Response): JsonNode {
        val envelope = refusal.jsonDocument()
        assertEquals(
            setOf("code", "message", "retryable"),
            envelope.fieldNames().asSequence().toSet(),
            "a refusal before the stream is exactly §4's envelope, got ${showable(envelope.toString())}",
        )
        assertTrue(envelope.get("message").asText().isNotBlank(), "the refusal says why")
        return envelope
    }

    /** The body as §4 spells it for [phrase], rendered through the contract's own wire rules. */
    private fun lookupBody(phrase: String): ByteArray =
        wireBody(LookupRequest(phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN)))
            .toByteArray(StandardCharsets.UTF_8)

    /** A body of exactly [size] bytes: padded inside the phrase, so the size is the only variable. */
    private fun paddedBody(size: Int): ByteArray {
        val smallest = lookupBody("a")
        val padded = lookupBody("a".repeat(1 + (size - smallest.size)))
        assertEquals(size, padded.size, "the padded body must be exactly the size under test")
        return padded
    }

    private fun bodyWithExtraProperty(): ByteArray =
        wireBody(LookupRequest(coldPhrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN)))
            .removeSuffix("}")
            .plus(",\"revision\": 1}")
            .toByteArray(StandardCharsets.UTF_8)

    private fun twoDocumentsBody(): ByteArray = lookupBody(coldPhrase) + lookupBody(coldPhrase)

    /** A byte sequence no UTF-8 decoder accepts, sitting inside an otherwise well-formed request. */
    private fun malformedUtf8Body(): ByteArray {
        val text = wireBody(LookupRequest(coldPhrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN)))
        val marker = "\"phrase\":\""
        val at = text.indexOf(marker) + marker.length
        check(at >= marker.length) { "the lookup body must carry its phrase field, got $text" }
        // C3 begins a two-byte sequence and '(' is not a continuation byte.
        return text.substring(0, at).toByteArray(StandardCharsets.UTF_8) +
            byteArrayOf(0xC3.toByte(), 0x28) +
            text.substring(at).toByteArray(StandardCharsets.UTF_8)
    }

    private fun keyOf(content: CardContent): LookupKey = LookupKey.of(content.source.language, content.source.phrase)

    private fun keyOf(phrase: String): LookupKey = LookupKey.of(SourceLanguage.RU, phrase)

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(classpathResourceText(fixturePath), CardContent::class.java)

    private fun fixtureDocument(fixturePath: String): JsonNode = DomainJson.readDocument(classpathResourceText(fixturePath))

    private fun classpathResourceText(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing classpath resource $path — backend/build.gradle.kts packages contract/ from the repository root")
        return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }

    private fun rowCount(table: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java)) { "the $table count came back null" }

    /**
     * MVC's async request timeout, which is what bounds an open stream. Read from
     * the adapter field because no public getter exists for it, and the value —
     * not the configuration call that set it — is the thing §6 pins.
     */
    private fun asyncRequestTimeoutMillis(): Long {
        val field = RequestMappingHandlerAdapter::class.java.getDeclaredField("asyncRequestTimeout")
        field.isAccessible = true
        return checkNotNull(field.get(handlerAdapter) as? Long) { "MVC's async request timeout was never configured" }
    }

    /** A condition that must become true, bounded so a broken interaction fails instead of hanging. */
    private fun awaitWithin(budgetMillis: Long, what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        error("timed out after $budgetMillis ms waiting for $what")
    }

    /** A byte string worth reading in a failure message. */
    private fun showable(text: String): String {
        val clipped = if (text.length > 300) text.substring(0, 300) + "…" else text
        return "'" + clipped.replace("\r", "<CR>").replace("\n", "<LF>") + "'"
    }
}

// ── the loopback client ──────────────────────────────────────────────────────

/** One request to write. `chunked` is what makes §4's cap meet a body with no declared length. */
private data class Request(
    val path: String = LOOKUP_PATH,
    val method: String = "POST",
    val body: ByteArray = ByteArray(0),
    val contentType: String? = "application/json",
    val origin: String? = null,
    val hostHeader: String? = null,
    val chunked: Boolean = false,
)

/** What reading a stream produced: a frame, the end of the response, or a read that spent its budget. */
private sealed interface NextFrame {
    data class Arrived(val frame: Frame) : NextFrame
    data object Ended : NextFrame
    data class TimedOut(val millis: Int) : NextFrame
}

/** One SSE frame exactly as the server wrote it: its name, its one JSON object, and the bytes of both. */
private data class Frame(val name: String?, val json: JsonNode, val raw: String)

/**
 * A loopback HTTP/1.1 client with no buffering layer in it.
 *
 * [send] writes a request and hands back the open connection without reading
 * anything, which is how a test fills the streaming pool: a queued submission has
 * written its whole request and has not received a byte back, and reading the
 * response of the fifth request would block until a worker freed.
 */
private class Loopback(private val port: Int) {

    fun send(request: Request): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(LOOPBACK_HOST, port), CONNECT_TIMEOUT_MILLIS)
        socket.getOutputStream().run {
            write(requestBytes(request))
            flush()
        }
        return socket
    }

    /** [send] plus the status line and headers: all a refusal costs, and all a stream costs to start. */
    fun exchange(request: Request): Response = Response(send(request))

    fun get(path: String, hostHeader: String? = null, origin: String? = null): Response =
        exchange(Request(path = path, method = "GET", body = ByteArray(0), contentType = null, hostHeader = hostHeader, origin = origin))

    private fun requestBytes(request: Request): ByteArray {
        val head = buildString {
            append(request.method).append(' ').append(request.path).append(" HTTP/1.1\r\n")
            append("Host: ").append(request.hostHeader ?: "$LOOPBACK_HOST:$port").append("\r\n")
            // A client that will not pipeline: the body's end is the response's end, too.
            append("Connection: close\r\n")
            if (request.method == "POST") append("Accept: text/event-stream\r\n")
            request.contentType?.let { append("Content-Type: ").append(it).append("\r\n") }
            request.origin?.let { append("Origin: ").append(it).append("\r\n") }
            append(
                if (request.chunked) "Transfer-Encoding: chunked\r\n"
                else "Content-Length: ${request.body.size}\r\n",
            )
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        val body =
            if (!request.chunked || request.body.isEmpty()) request.body
            else chunkFramed(request.body)
        return head + body
    }

    private fun chunkFramed(body: ByteArray): ByteArray =
        body.size.toString(16).toByteArray(StandardCharsets.US_ASCII) +
            CRLF + body + "\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
}

/** The response side: head parsed, body read as it arrives, §4's frames assembled from bytes. */
private class Response(private val socket: Socket) : Closeable {

    val status: Int
    private val headers: Map<String, List<String>>
    private val body: BodyReader

    init {
        socket.soTimeout = READ_BUDGET_MILLIS
        val lines = RawLines(socket.getInputStream())
        val statusLine = checkNotNull(lines.readLine()) { "the server sent no status line" }
        val parts = statusLine.split(' ')
        check(parts.size >= 2) { "malformed status line: '$statusLine'" }
        status = parts[1].toIntOrNull() ?: error("malformed status line: '$statusLine'")

        val collected = HashMap<String, MutableList<String>>()
        while (true) {
            val line = checkNotNull(lines.readLine()) { "the response ended inside its headers" }
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            check(colon > 0) { "malformed header line: '$line'" }
            collected.getOrPut(line.substring(0, colon).trim().lowercase()) { mutableListOf() } += line.substring(colon + 1).trim()
        }
        headers = collected

        val transferEncoding = (collected["transfer-encoding"] ?: emptyList()).joinToString(",").lowercase()
        val chunked = transferEncoding.contains("chunked")
        val declared = (collected["content-length"] ?: emptyList()).firstOrNull()?.toLongOrNull()
        body = BodyReader(lines, chunked = chunked, declaredLength = if (chunked) null else declared)
    }

    fun header(name: String): String? = headers[name.lowercase()]?.joinToString(", ")

    fun headersSeen(): String = headers.entries.joinToString("; ") { (name, values) -> "$name=${values.joinToString(",")}" }

    /** The rest of the body, decoded strictly as UTF-8: the §4 envelope, or a stream's leftovers. */
    fun bodyText(): String {
        val bytes = ByteArrayOutputStream()
        try {
            while (true) {
                val next = body.read()
                if (next < 0) break
                bytes.write(next)
            }
        } catch (idle: SocketTimeoutException) {
            error("the response body was still arriving after ${socket.soTimeout} ms")
        }
        return decodeUtf8(bytes.toByteArray(), "the response body")
    }

    fun jsonDocument(): JsonNode = DomainJson.readDocument(bodyText())

    /**
     * The next frame, or why there is not one: [NextFrame.Ended] is §4's
     * interrupted lookup — the response ended before a terminal event — and
     * [NextFrame.TimedOut] is this client's read budget spent.
     *
     * A frame is dispatched only on a blank line, so chunk boundaries, comments,
     * and fields this client does not know cannot end one early, and a chunk
     * boundary inside a multi-byte character cannot corrupt it: bytes are
     * reassembled per line, and both the line and the whole frame must decode as
     * complete UTF-8.
     */
    fun nextFrame(): NextFrame {
        val frameBytes = ByteArrayOutputStream()
        var event: String? = null
        val data = mutableListOf<String>()
        var dispatchable = false
        try {
            while (true) {
                val lineBytes = body.readLineBytes(frameBytes)
                if (lineBytes == null) return NextFrame.Ended
                val line = decodeUtf8(lineBytes, "an SSE line")
                if (line.isEmpty()) {
                    if (!dispatchable) continue
                    val dataText = data.joinToString("\n")
                    check(dataText.isNotEmpty()) { "the '${event ?: "unnamed"}' frame carried no data line" }
                    return NextFrame.Arrived(
                        Frame(
                            name = event,
                            json = DomainJson.readDocument(dataText),
                            raw = decodeUtf8(frameBytes.toByteArray(), "the '${event ?: "unnamed"}' frame"),
                        ),
                    )
                }
                val colon = line.indexOf(':')
                if (colon < 0) continue
                val value = line.substring(colon + 1).removePrefix(" ")
                when (line.substring(0, colon)) {
                    "event" -> {
                        event = value
                        dispatchable = true
                    }

                    "data" -> {
                        data += value
                        dispatchable = true
                    }

                    // §4's client tolerates what it does not know: id, retry, comments.
                    else -> Unit
                }
            }
        } catch (idle: SocketTimeoutException) {
            return NextFrame.TimedOut(socket.soTimeout)
        }
    }

    fun awaitFrame(what: String): Frame =
        when (val next = nextFrame()) {
            is NextFrame.Arrived -> next.frame
            is NextFrame.TimedOut -> error("no $what frame arrived within ${next.millis} ms")
            NextFrame.Ended -> error("the response ended before the $what frame")
        }

    /** Every frame to the end of the response, which is how a terminal event is proven to be the last one. */
    fun awaitFramesToTheEnd(): List<Frame> {
        val frames = mutableListOf<Frame>()
        while (true) {
            when (val next = nextFrame()) {
                is NextFrame.Arrived -> {
                    frames += next.frame
                    check(frames.size <= MAX_FRAMES) { "the stream sent more than $MAX_FRAMES frames: ${frames.map { it.name }}" }
                }

                is NextFrame.TimedOut ->
                    error("the stream stalled after ${frames.mapNotNull { it.name }}: no frame within ${next.millis} ms")

                NextFrame.Ended -> return frames
            }
        }
    }

    fun awaitEnd(what: String) {
        when (val next = nextFrame()) {
            is NextFrame.Arrived ->
                error("the stream sent '${next.frame.name}' after $what: §4 allows exactly one terminal event on a stream")

            is NextFrame.TimedOut -> error("the stream was still open ${next.millis} ms after $what")
            NextFrame.Ended -> Unit
        }
    }

    /** Nothing arrived within [millis]: the stream is waiting on the lookup, which is what an unfinished one must do. */
    fun noMoreFramesWithin(millis: Int, what: String) {
        socket.soTimeout = millis
        try {
            when (val next = nextFrame()) {
                is NextFrame.Arrived -> error("the stream sent '${next.frame.name}' when $what")
                is NextFrame.TimedOut -> Unit
                NextFrame.Ended -> error("the response ended when $what")
            }
        } finally {
            socket.soTimeout = READ_BUDGET_MILLIS
        }
    }

    /** A client that vanished: `SO_LINGER 0` makes the close a reset, so the server's next write fails. */
    fun closeAbruptly() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    override fun close() {
        socket.close()
    }
}

/** Raw line and byte reads on one stream, shared by the response head and the body reader. */
private class RawLines(input: InputStream) {

    private val stream = BufferedInputStream(input, RAW_BUFFER_BYTES)
    private var pushedBack = NO_BYTE

    /**
     * One line, terminator stripped, decoded as ISO-8859-1 — the encoding that
     * reads the ASCII of a status line, a header, or a chunk size without failing
     * on a byte it was not written for. Null at a clean end of what is being read.
     */
    fun readLine(): String? {
        val content = ByteArrayOutputStream()
        while (true) {
            val next = readByte()
            if (next < 0) {
                check(content.size() == 0) { "the response ended inside a line after ${content.size()} bytes" }
                return null
            }
            if (next == LF) return content.toByteArray().toString(StandardCharsets.ISO_8859_1)
            if (next == CR) {
                val after = readByte()
                if (after >= 0 && after != LF) pushBack(after)
                return content.toByteArray().toString(StandardCharsets.ISO_8859_1)
            }
            check(content.size() < MAX_LINE_BYTES) { "a response line passed $MAX_LINE_BYTES bytes" }
            content.write(next)
        }
    }

    /** The next byte of the underlying stream, or -1 at its end. */
    fun readByte(): Int {
        if (pushedBack != NO_BYTE) {
            val byte = pushedBack
            pushedBack = NO_BYTE
            return byte
        }
        return try {
            stream.read()
        } catch (timeout: SocketTimeoutException) {
            throw timeout // the reader's own budget, not an end of anything
        } catch (reset: IOException) {
            // The server closed while work was outstanding, which is what a refusal
            // with an unread request body does: the response is over.
            ENDED
        }
    }

    fun pushBack(byte: Int) {
        pushedBack = byte
    }
}

/**
 * The response body as bytes: chunk framing, a declared length honored as the
 * bound it is, and line reads that hand back the bytes they consumed so a frame's
 * own bytes can be reconstructed exactly.
 */
private class BodyReader(
    private val lines: RawLines,
    private val chunked: Boolean,
    private val declaredLength: Long?,
) {
    private var chunkRemaining = 0L
    private var served = 0L
    private var atEnd = false

    /** A byte read ahead while telling CRLF from a lone CR, kept here so its accounting is not counted twice. */
    private var pending = NO_BYTE

    /** The next body byte, or -1 once the body is known to be over. */
    fun read(): Int {
        if (pending != NO_BYTE) {
            val carried = pending
            pending = NO_BYTE
            return carried // already charged against the chunk or the declared length when it was read ahead
        }
        if (atEnd) return ENDED
        if (chunked) {
            while (chunkRemaining == 0L) {
                val sizeLine = checkNotNull(lines.readLine()) { "the chunked response ended inside a chunk size" }
                val size = sizeLine.trim().substringBefore(';').trim().toLongOrNull(16)
                    ?: error("not a chunk size: '$sizeLine'")
                if (size == 0L) {
                    drainTrailers()
                    atEnd = true
                    return ENDED
                }
                chunkRemaining = size
            }
            chunkRemaining--
        } else if (declaredLength != null && served >= declaredLength) {
            // Read to the last declared byte and no further: what follows is the
            // server closing the connection, which can arrive as a reset.
            atEnd = true
            return ENDED
        }
        val next = lines.readByte()
        if (next < 0) {
            atEnd = true
            return ENDED
        }
        if (!chunked) served++
        if (chunked && chunkRemaining == 0L) consumeChunkTail()
        return next
    }

    /**
     * One body line, with its bytes and terminator appended to [sink] so the
     * caller can see the frame exactly as written. Returns the line's own bytes,
     * without its terminator, or null at the end of the body.
     */
    fun readLineBytes(sink: ByteArrayOutputStream?): ByteArray? {
        val content = ByteArrayOutputStream()
        while (true) {
            val next = read()
            if (next < 0) {
                check(content.size() == 0) { "the body ended inside a line after ${content.size()} bytes" }
                return null
            }
            if (next == LF) return terminate(content, sink, byteArrayOf(LF.toByte()))
            if (next == CR) {
                val after = read()
                if (after == LF) return terminate(content, sink, byteArrayOf(CR.toByte(), LF.toByte()))
                if (after >= 0) pending = after
                return terminate(content, sink, byteArrayOf(CR.toByte()))
            }
            check(content.size() < MAX_LINE_BYTES) { "a body line passed $MAX_LINE_BYTES bytes" }
            content.write(next)
        }
    }

    private fun terminate(content: ByteArrayOutputStream, sink: ByteArrayOutputStream?, terminator: ByteArray): ByteArray {
        val line = content.toByteArray()
        if (sink != null) {
            sink.write(line)
            sink.write(terminator)
        }
        return line
    }

    /** The CRLF that closes a chunk, consumed as part of the chunk that precedes the next size line. */
    private fun consumeChunkTail() {
        val first = lines.readByte()
        if (first < 0) {
            atEnd = true
            return
        }
        if (first == CR) lines.readByte()
    }

    private fun drainTrailers() {
        while (true) {
            val line = lines.readLine() ?: return
            if (line.isEmpty()) return
        }
    }
}

/** §4's frames are UTF-8 JSON: a byte sequence that does not decode is a broken frame, not a replacement character. */
private fun decodeUtf8(bytes: ByteArray, what: String): String =
    try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (broken: CharacterCodingException) {
        error("$what is not complete UTF-8 text (${bytes.size} bytes): ${broken.message}")
    }

private const val LOOPBACK_HOST = "127.0.0.1"
private const val LOOKUP_PATH = "/api/v1/lookups"
private const val FIXTURE_PATH = FixtureLookupProvider.FIXTURE_RESOURCE
private const val CONNECT_TIMEOUT_MILLIS = 5_000
private const val READ_BUDGET_MILLIS = 12_000
private const val MAX_LINE_BYTES = 1 shl 20
private const val MAX_FRAMES = 8
private const val RAW_BUFFER_BYTES = 16 * 1024
private const val HOLD_BUDGET_SECONDS = 30L
private const val DEADLINE_SLICE_NANOS = 20_000_000L
private const val CR = 13
private const val LF = 10
private const val ENDED = -1
private const val NO_BYTE = -2
private val CRLF = "\r\n".toByteArray(StandardCharsets.US_ASCII)
