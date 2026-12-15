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
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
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
import org.springframework.web.servlet.AsyncHandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * T-008's HTTP suite: `POST /api/v1/lookups` over a real loopback socket,
 * against the real Tomcat, the real MVC async stack, [LookupController] and its
 * [LookupErrorHandler], [ApiRequestGuard] as registered by
 * [StreamingHttpConfiguration], and the production
 * [app.phrasematch.storage.JdbcCardStore] on a Testcontainers PostgreSQL.
 *
 * §4's stream claims are byte-level, so frame-level reading uses a raw socket
 * client that writes request bytes, reads response bytes as they arrive, and
 * assembles §4's frames itself: "preview bytes are readable before completion"
 * is then an observation about the socket, not an inference from an event log.
 * The assembly is strict where §4 is strict (a frame dispatches only on its
 * blank line, its `data:` line holds exactly one JSON object read through
 * [DomainJson]'s trailing-token rule, every line and frame decodes as complete
 * UTF-8) and tolerant where §4 is (unknown fields, comments, arbitrary chunk
 * boundaries). Exchanges that are plain request-then-answer — refusals,
 * refusals-before-decoding — use the JDK's [HttpClient] instead: nothing about
 * them needs raw bytes. Requests whose spelling must reach the wire exactly as
 * written (a percent-encoded path), and requests that fill the pool or vanish
 * mid-stream, ride the raw client too.
 *
 * The provider is a double the test drives; gated mode hands over a preview and
 * blocks until the test releases it — the task's "pauses completion until the
 * test observes a full preview" — with the "still working" flag raised *before*
 * the preview is handed over, so a client that has read a preview has provably
 * read it mid-lookup. Halting mode gates a generation twice instead, before its
 * preview and again before its final content, and records the budget unspent when
 * a cancellation reaches it, which is how one test ends a lookup while its write
 * is still ahead of it and shows that a disconnect, not a deadline, ended it.
 * Waits are bounded everywhere: a missing frame, a stalled
 * stream, or an unreleased gate fails with a message rather than hanging, and
 * the stream's own §6 ceiling means a broken server ends a response before the
 * client's read budget does. The suite's own [LookupReadinessProbe] registers behind the production readiness interceptor — first in the async-start hooks MVC calls in reverse chain order — and can pause MVC's initial dispatch there, which is how one test watches exactly what an admitted lookup job does before MVC says the exchange is ready to carry its frames.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(LookupControllerTest.ControlledDoubles::class)
class LookupControllerTest {

    /**
     * Replaces the fixture provider and the JDBC store behind the production
     * [app.phrasematch.lookup.LookupService] with the two doubles this suite
     * drives. Both are `@Primary`, so the service's constructor injection picks
     * them; everything below the ports is production code.
     */
    @TestConfiguration
    open class ControlledDoubles {

        @Bean
        @Primary
        open fun controlledProvider(): LookupProvider = ControlledProvider()

        @Bean
        @Primary
        open fun controlledCardStore(jdbcCardStore: JdbcCardStore): CardStore = GateableCardStore(jdbcCardStore)

        @Bean
        internal open fun lookupReadinessProbe(): LookupReadinessProbe = LookupReadinessProbe()

        /**
         * Registers [LookupReadinessProbe] behind
         * [StreamingHttpConfiguration]'s readiness interceptor in the chain
         * (the production one is first, whose async-start hooks MVC invokes
         * in reverse chain order): when the probe is armed it pauses MVC's
         * initial dispatch in its own async-start hook, and only the
         * paused-away production hook — the last hook of the chain — releases
         * a lookup job's latch.
         */
        @Bean
        internal open fun lookupReadinessProbeRegistration(probe: LookupReadinessProbe): WebMvcConfigurer =
            object : WebMvcConfigurer {
                override fun addInterceptors(registry: InterceptorRegistry) {
                    registry.addInterceptor(probe)
                }
            }
    }

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432
        private const val SEED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** §4's cap, mirrored from the guard for the boundary tests. */
        private const val BODY_CAP = 32 * 1024

        /** §6's client allowance: longer than the server's stream ceiling, so only a real stall times out. */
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

    @Autowired private lateinit var readinessProbe: LookupReadinessProbe

    @Autowired private lateinit var handlerAdapter: RequestMappingHandlerAdapter

    private val seedContent: CardContent by lazy { contentOf(SEED_FIXTURE) }
    private val seedPhrase: String get() = seedContent.source.phrase
    private val coldPhrase: String get() = provider.fixture.source.phrase

    private val loopback: Loopback get() = Loopback(port)
    private val standard: Standard get() = Standard(port)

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
     * provider is still working — the double blocks after handing the preview
     * over and before its final content, so the frame the client has read and
     * the provider still inside `generate` are both true at once.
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
            // A body of `null` parses as a JSON document and as no lookup request at
            // all: the decoder reports no failure, so this route has to refuse it.
            Refusal("a body that is only null", Request(body = "null".toByteArray(StandardCharsets.UTF_8)), "invalid_request", 400),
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

    /**
     * The guard decides which requests it sees by the container's filter
     * mapping — the decoded, normalized path — so spellings of an API route
     * whose *raw* URI the old in-filter prefix test skipped are swept exactly
     * like the canonical route: refused by Host and by the cap before
     * decoding, and served by the same lookup route when valid.
     */
    @Test
    fun `a noncanonical spelling of an api path meets the same guard and the same route`() {
        val alien = "phrasematch.example:$port"
        // Both spellings normalize and decode to the lookup route: the container's
        // filter mapping sees them there, and so does MVC's matcher.
        val spellings = listOf(
            "/api/%76%31/lookups", // the same route, one layer of percent-encoding deeper
            "/api/v1;jsessionid=x/lookups", // ... or carrying a matrix parameter the mapping strips
        )
        for (path in spellings) {
            loopback.exchange(Request(path = path, body = lookupBody(seedPhrase), hostHeader = alien)).use { refusal ->
                assertEquals(403, refusal.status, "$path: the guard runs for every spelling the container maps")
                assertEquals("forbidden_origin", refusalEnvelope(refusal).get("code").asText(), "$path: §4's access verdict")
            }
            loopback.exchange(Request(path = path, body = paddedBody(BODY_CAP + 1))).use { refusal ->
                assertEquals(413, refusal.status, "$path: §4's cap applies before decoding on this spelling too")
                assertEquals("payload_too_large", refusalEnvelope(refusal).get("code").asText(), "$path: §4's size verdict")
            }
            loopback.exchange(Request(path = path, body = lookupBody(seedPhrase))).use { stream ->
                assertEquals(200, stream.status, "$path is routed as the lookup route it spells")
                assertStreamHeaders(stream)
                assertEquals(
                    listOf("accepted", "complete"),
                    stream.awaitFramesToTheEnd().map { it.name },
                    "$path streams exactly like the canonical spelling",
                )
            }
        }

        // A dot-segment spelling shows the disagreement the removed second check
        // used to cause, from the other side: the container normalizes the path
        // before consulting the filter mapping, so the guard's verdict — refused
        // for the alien authority, capped on the body — is the server's answer
        // for this spelling too; MVC matches the raw path, so a well-formed
        // request with it simply has no route (404), which is the routing
        // question, not the guard's.
        val dotted = "/api/x/../v1/lookups"
        loopback.exchange(Request(path = dotted, body = lookupBody(seedPhrase), hostHeader = alien)).use { refusal ->
            assertEquals(403, refusal.status, "$dotted: normalization happens before the mapping, so the guard sees this spelling")
            assertEquals("forbidden_origin", refusalEnvelope(refusal).get("code").asText(), "$dotted: §4's access verdict")
        }
        loopback.exchange(Request(path = dotted, body = paddedBody(BODY_CAP + 1))).use { refusal ->
            assertEquals(413, refusal.status, "$dotted: and the cap reaches it before decoding")
            assertEquals("payload_too_large", refusalEnvelope(refusal).get("code").asText(), "$dotted: §4's size verdict")
        }
        loopback.exchange(Request(path = dotted, body = lookupBody(seedPhrase))).use { unrouted ->
            assertEquals(
                404,
                unrouted.status,
                "$dotted: the guard ran and passed; MVC matches the raw path, so the routing answer to this spelling is no route",
            )
        }

        assertEquals(2, rowCount("lookup_history"), "the two served spellings were two served lookups")
        assertEquals(0, provider.callCount, "both were stored hits; the provider stayed out")
    }

    // ── what reaches the guard, and what reaches MVC's parsers first ────────

    /**
     * §4's cap must be the first reader of a form body: Boot's form-content
     * filter (a PUT/PATCH/DELETE form decoder that runs as an ordered filter)
     * would otherwise buffer and decode the whole body before the guard saw
     * it. The chunked case has no declared length at all, so the guard's
     * capped read is the only thing that can say 413.
     */
    @Test
    fun `an oversized form PUT is capped before Spring decodes it`() {
        val formBody = ("phrase=" + "b".repeat(40 * 1024)).toByteArray(StandardCharsets.US_ASCII)

        loopback.exchange(
            Request(
                path = "/api/v1/lookups",
                method = "PUT",
                body = formBody,
                contentType = "application/x-www-form-urlencoded",
                chunked = true,
            ),
        ).use { refusal ->
            assertEquals(413, refusal.status, "a chunked form PUT is capped by the guard's read, not swallowed by the form decoder")
            assertEquals("payload_too_large", refusalEnvelope(refusal).get("code").asText())
        }

        val declared = standard.exchange(
            method = "PUT",
            path = "/api/v1/lookups",
            body = formBody,
            contentType = "application/x-www-form-urlencoded",
        )
        assertEquals(413, declared.status, "a declared length above the cap is refused without reading the body")
        val envelope = DomainJson.readDocument(declared.bodyText)
        assertEquals("payload_too_large", envelope.get("code").asText())
        assertEquals(0, provider.callCount, "no lookup machinery ran for either request")
    }

    /**
     * The shared guard on a route it was registered for but does not own: the
     * card correction PUT, on a real loopback socket, against a seeded card.
     *
     * Each refusal is chosen so that only the filter could have produced it. The
     * oversized chunked body carries no `If-Match`, and [CardController] answers
     * a missing precondition with 428 before it reads a single body byte, so a
     * 413 here is the guard's capped read refusing the request before the route
     * was consulted at all — a controller-level cap refusal could only be reached
     * after that 428, and without the guard this request answers 428. The second
     * request is inside the cap and carries the precondition the route wants, so
     * only the guard's §2 origin rule can answer before the card is read.
     */
    @Test
    fun `the shared guard refuses an oversized body and a foreign origin on the card put route`() {
        val seeded = checkNotNull(store.findCard(keyOf(seedContent))) { "the seeded card is what these requests try to correct" }
        val path = "/api/v1/cards/${seeded.id}"

        loopback.exchange(
            Request(
                path = path,
                method = "PUT",
                body = paddedBody(BODY_CAP + 1),
                contentType = "application/json",
                chunked = true,
            ),
        ).use { refusal ->
            assertEquals(413, refusal.status, "the guard caps this route's body before the route itself runs")
            assertEquals(
                "payload_too_large",
                refusalEnvelope(refusal).get("code").asText(),
                "the size verdict the guard gives, not the controller's 428 for the missing If-Match",
            )
        }

        loopback.exchange(
            Request(
                path = path,
                method = "PUT",
                body = paddedBody(BODY_CAP),
                contentType = "application/json",
                ifMatch = "\"1\"",
                origin = "http://127.0.0.1:5500",
            ),
        ).use { refusal ->
            assertEquals(403, refusal.status, "the guard checks this route's Origin before the card is read")
            assertEquals("forbidden_origin", refusalEnvelope(refusal).get("code").asText(), "§4's one access verdict")
        }

        val unchanged = checkNotNull(store.findCard(keyOf(seedContent))) { "both requests left the seeded card stored" }
        assertEquals(1L, unchanged.revision, "a request refused before its route ran applied nothing")
    }

    /**
     * Boot's default form-content filter is switched off at this boundary
     * (`spring.mvc.formcontent.filter.enabled` in `application.yml`) for the same
     * reason [StreamingHttpConfiguration.multipartResolver] exists: a body this
     * API refuses on its media type must arrive at its route undecoded. The probe
     * is a form body that cannot even be percent-decoded — `meaning=%` — so with
     * the filter in place it dies inside the decoder on the way to the route, and
     * the answer is the container's, not §4's. With it off, the correction route's
     * own `unsupported_media_type` verdict is what reaches the client, and the
     * seeded card is untouched.
     */
    @Test
    fun `a malformed form body on card put returns the unsupported media type envelope`() {
        val seeded = checkNotNull(store.findCard(keyOf(seedContent))) { "the seeded card is what this request tries to correct" }
        val formBody = "meaning=%".toByteArray(StandardCharsets.US_ASCII)

        loopback.exchange(
            Request(
                path = "/api/v1/cards/${seeded.id}",
                method = "PUT",
                body = formBody,
                contentType = "application/x-www-form-urlencoded",
                ifMatch = "\"1\"",
            ),
        ).use { refusal ->
            assertEquals(415, refusal.status, "a form body on the correction route is refused on its media type, not decoded first")
            val envelope = refusalEnvelope(refusal)
            assertEquals("unsupported_media_type", envelope.get("code").asText(), "§4's body-type verdict, from the route that owns it")
            assertFalse(envelope.get("retryable").asBoolean(), "§4's body-type verdict is not retryable")
        }

        val unchanged = checkNotNull(store.findCard(keyOf(seedContent))) { "the refused request left the seeded card stored" }
        assertEquals(1L, unchanged.revision, "a request refused on its media type applied nothing")
    }

    /**
     * The route's `unsupported_media_type` verdict must come before MVC hands
     * the body to the container's multipart parser: [StreamingHttpConfiguration]'s
     * resolver reports no request as multipart, so a multipart lookup — even one
     * comfortably under the cap — arrives at the controller untouched and is
     * refused on its type, not parsed first at container limits that are not §4's.
     */
    @Test
    fun `a multipart lookup is refused on its media type before MVC parses a part`() {
        val multipartBody = (
            "--probe-boundary\r\nContent-Disposition: form-data; name=\"phrase\"\r\n\r\n" +
                "делать из мухи слона\r\n--probe-boundary--\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        assertTrue(multipartBody.size < BODY_CAP, "the body is comfortably under §4's cap; only its type is at issue")

        val refusal = standard.exchange(
            method = "POST",
            path = LOOKUP_PATH,
            body = multipartBody,
            contentType = "multipart/form-data; boundary=probe-boundary",
        )

        assertEquals(415, refusal.status, "the API's media-type refusal is the server's first decision about this body")
        val envelope = DomainJson.readDocument(refusal.bodyText)
        assertEquals(
            setOf("code", "message", "retryable"),
            envelope.fieldNames().asSequence().toSet(),
            "a refusal before the stream is exactly §4's envelope",
        )
        assertEquals("unsupported_media_type", envelope.get("code").asText())
        assertFalse(envelope.get("retryable").asBoolean(), "§4's body-type verdict is not retryable")
        assertTrue(envelope.get("message").asText().isNotBlank())
        assertEquals(0, provider.callCount, "a refused request started no lookup")
    }

    // ── capacity, the ceiling, and the client going away (§6, §4) ───────────

    /**
     * The ceiling, pinned with test tasks instead of real streams: hold four
     * workers on the injected production executor and fill the eight-slot
     * queue with no-ops, so nothing here can expire mid-test — a real stream's
     * slot dies with its exchange, a gated task's does not. The overflow POST
     * below still rides the real loopback socket against the real controller;
     * only the pool's occupants are synthetic. The gate's 60-second hold is a
     * cleanup backstop, comfortably longer than the 30-second startup wait it
     * outlives even if the loopback exchange stalls.
     */
    @Test
    fun `a saturated lookup pool refuses a submission before any stream opens`() {
        val poolWaitMillis = 30_000L
        awaitWithin(poolWaitMillis, "the pool to be idle before the test fills it") {
            streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
        }
        val workersStarted = CountDownLatch(StreamingHttpConfiguration.STREAM_WORKERS)
        val releaseWorkers = CountDownLatch(1)
        try {
            repeat(StreamingHttpConfiguration.STREAM_WORKERS) {
                streamWorkers.execute {
                    workersStarted.countDown()
                    check(releaseWorkers.await(60, TimeUnit.SECONDS)) { "the test held the pool workers too long" }
                }
            }
            assertTrue(
                workersStarted.await(poolWaitMillis, TimeUnit.MILLISECONDS),
                "the executor never started all ${StreamingHttpConfiguration.STREAM_WORKERS} workers",
            )
            repeat(StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY) {
                streamWorkers.execute {}
            }
            awaitWithin(poolWaitMillis, "all four workers to be held and all eight submissions to wait in the queue") {
                streamWorkers.activeCount == StreamingHttpConfiguration.STREAM_WORKERS &&
                    streamWorkers.queueSize == StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY
            }
            assertEquals(0, provider.callCount, "a queued no-op started nothing")

            val servedAtStart = store.servedReads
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
            assertEquals(servedAtStart, store.servedReads, "the refusal touched no storage")
            assertEquals(0, provider.callCount, "the refusal started no lookup")
        } finally {
            releaseWorkers.countDown()
            awaitWithin(poolWaitMillis, "the released workers to finish and hand the executor back") {
                streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
            }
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

    /**
     * The queue's half of §6's ceiling, pinned where cancellation alone
     * cannot fake it: all four workers are held by test-controlled tasks,
     * so nothing can dequeue — the eight queued jobs can only leave the
     * queue by being *removed* when their own exchanges expire. Cancelling a
     * `Future` without removing it would keep all eight entries (a cancelled
     * task still occupies its queue slot until a worker discards it) and the
     * ninth request would meet a full queue and a `busy` refusal. After the
     * expiry the queue is provably empty with the workers still held, the
     * ninth waits in the queue as the pool's only waiting job, and when the
     * workers come free it streams its stored hit.
     */
    @Test
    fun `expired queued streams free capacity while all workers are occupied`() {
        awaitWithin(READ_BUDGET_MILLIS.toLong(), "the pool to be idle before the test fills it") {
            streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
        }
        val servedAtStart = store.servedReads
        val workersHeld = List(StreamingHttpConfiguration.STREAM_WORKERS) { CountDownLatch(1) }
        workersHeld.forEach { gate ->
            streamWorkers.execute {
                check(gate.await(HOLD_BUDGET_SECONDS, TimeUnit.SECONDS)) { "the test held the pool workers too long" }
            }
        }
        val sockets = List(StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY) { index ->
            loopback.send(Request(body = lookupBody("фраза в очереди $index")))
        }
        try {
            awaitWithin(READ_BUDGET_MILLIS.toLong(), "all four workers to be held and all eight submissions to wait in the queue") {
                streamWorkers.activeCount == StreamingHttpConfiguration.STREAM_WORKERS &&
                    streamWorkers.queueSize == StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY
            }
            assertEquals(0, provider.callCount, "a queued lookup started nothing")
            assertEquals(servedAtStart, store.servedReads, "a queued lookup touched no storage")

            awaitWithin(READ_BUDGET_MILLIS.toLong(), "every queued job to be dropped as its own exchange expired") {
                streamWorkers.queueSize == 0
            }
            assertEquals(
                StreamingHttpConfiguration.STREAM_WORKERS,
                streamWorkers.activeCount,
                "no worker ever freed itself: the queue emptied by removal, not by a drain",
            )
            assertEquals(servedAtStart, store.servedReads, "no expired queued job started a lookup of its own")
            assertEquals(0, provider.callCount, "no expired queued job reached the provider")

            val ninth = loopback.send(Request(body = lookupBody(seedPhrase)))
            try {
                awaitWithin(READ_BUDGET_MILLIS.toLong(), "the ninth submission to wait in the queue") {
                    streamWorkers.queueSize == 1
                }
                workersHeld.forEach { gate -> gate.countDown() }
                Response(ninth).use { stream ->
                    assertEquals(200, stream.status, "expired jobs freed the queue while every worker was still busy")
                    assertStreamHeaders(stream)
                    val frames = stream.awaitFramesToTheEnd()
                    assertEquals(listOf("accepted", "complete"), frames.map { it.name }, "the ninth request streams normally")
                    assertEquals("stored", frames.last().json.get("servedFrom").asText(), "the seed hit it found")
                }
                awaitWithin(READ_BUDGET_MILLIS.toLong(), "the released workers and the drained queue") {
                    streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
                }
            } finally {
                runCatching { ninth.close() }
            }
        } finally {
            workersHeld.forEach { gate -> gate.countDown() }
            sockets.forEach { socket -> runCatching { socket.close() } }
        }

        assertEquals(1, rowCount("lookup_history"), "exactly the one served lookup was recorded")
        assertEquals(0, provider.callCount, "stored hits never reach the provider")
    }

    /**
     * The readiness boundary between submitting a lookup job and MVC being
     * ready to carry its frames: [LookupReadinessProbe] runs its async-start
     * hook — MVC calls those in reverse chain order, and the probe registers
     * behind production's release interceptor — and pauses the initial
     * dispatch there, so for a stretch the job is admitted and running on a
     * worker while the exchange is not yet ready to be written to. In that
     * window it must do *nothing* — sends would pile into Spring's early
     * buffer and a fast lookup would have `preview` and `complete` flushed
     * as one batch — and when the pause lifts, MVC's own hook releases the
     * latch and the stored hit streams normally.
     */
    @Test
    fun `lookup work waits for mvc async readiness`() {
        val servedAtStart = store.servedReads
        readinessProbe.arm()
        val socket = try {
            loopback.send(Request(body = lookupBody(seedPhrase)))
        } catch (failure: RuntimeException) {
            readinessProbe.disarm()
            throw failure
        }
        try {
            assertTrue(
                readinessProbe.awaitReached(),
                "the initial dispatch reached the test hook while MVC's own readiness release stayed paused behind it",
            )
            // A fair grace for a wrong start: had the job begun its lookup,
            // the seed read would long since have reached the store and the
            // frames would have left the exchange.
            Thread.sleep(READINESS_GRACE_MILLIS)
            assertEquals(0, provider.callCount, "the lookup reached the provider before MVC said the exchange was ready")
            assertEquals(servedAtStart, store.servedReads, "the lookup touched storage before MVC said the exchange was ready")

            readinessProbe.release()
            Response(socket).use { stream ->
                assertEquals(200, stream.status, "the exchange whose readiness was paused completes normally")
                assertStreamHeaders(stream)
                assertEquals(
                    listOf("accepted", "complete"),
                    stream.awaitFramesToTheEnd().map { it.name },
                    "the stored hit streams the moment the exchange is ready",
                )
            }
            assertTrue(store.servedReads > servedAtStart, "the released job ran its storage read")
            assertEquals(1, rowCount("lookup_history"), "and exactly one lookup completed")
        } finally {
            readinessProbe.disarm()
            runCatching { socket.close() }
        }
    }

    /**
     * §6's ten-second ceiling is the whole §4 promise for a stream nobody
     * answers: every one of the twelve admitted exchanges ends at it. The
     * difference this test pins is what the ceiling *does to the work*: the
     * four running lookups are interrupted out of their blocked storage read,
     * and the queued jobs do not outlive their exchanges — each is cancelled
     * the moment its own exchange expires, and a job dequeued after its own
     * deadline never starts its lookup — so after the expiry nothing has
     * reached the delegate store or the provider, the pool is empty again
     * without the gate ever being opened, and the next lookup streams normally
     * on a pool and generation slots returned intact.
     *
     * Running and queued are *observed*, not inferred from the order the
     * requests were written: the four exchanges this test treats as running are
     * the four whose `accepted` frame it has read, and they are opened and read
     * to that frame before anything is left to queue. Tomcat accepts connections
     * in an order no client dictates, so the earliest socket this test wrote is
     * not necessarily an admitted lookup, and a test that read the first four
     * sockets as the running four failed when the queue happened to be served
     * first (PR 27, review round 1).
     */
    @Test
    fun `the stream ceiling expires queued work before its lookup starts and returns capacity`() {
        awaitWithin(READ_BUDGET_MILLIS.toLong(), "the pool to be idle before the test fills it") {
            streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
        }
        // Reads are counted relative to this point: the @BeforeEach fresh-state
        // probe already served one through the store before the test began.
        val servedAtStart = store.servedReads
        store.holdReads()

        // The four submissions the pool puts on workers, read to their accepted
        // frame before anything queues. That frame is the observation that this
        // exchange's lookup is running, and the held storage read is what keeps
        // it running until its own exchange expires.
        val running = (1..StreamingHttpConfiguration.STREAM_WORKERS).map { index ->
            val stream = loopback.exchange(Request(body = lookupBody("фраза в работе $index")))
            assertEquals(200, stream.status, "a submission the pool admits is answered with a stream")
            assertStreamHeaders(stream)
            assertFrameShape(stream.awaitFrame("accepted"), "accepted")
            stream
        }
        // With every worker inside a held read, the submissions after them have
        // nowhere to run: these eight are the queue's eight.
        val queued = (1..StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY).map { index ->
            loopback.send(Request(body = lookupBody("фраза ожидания $index")))
        }
        try {
            awaitWithin(READ_BUDGET_MILLIS.toLong(), "four workers held inside a storage read and eight submissions waiting behind them") {
                store.heldLookups == StreamingHttpConfiguration.STREAM_WORKERS &&
                    streamWorkers.activeCount == StreamingHttpConfiguration.STREAM_WORKERS &&
                    streamWorkers.queueSize == StreamingHttpConfiguration.STREAM_QUEUE_CAPACITY
            }
            assertEquals(0, provider.callCount, "a queued lookup started nothing")
            assertEquals(servedAtStart, store.servedReads, "a queued lookup touched no storage")

            // The four exchanges watched from the start: their lookups were
            // running, so each meets the ceiling as §4's interrupted lookup — the
            // stream ends with no terminal event and nothing after its accepted
            // frame.
            val runningOutcomes = running.map { stream -> outcomeOf(stream) }
            runningOutcomes.forEach { outcome ->
                assertEquals(200, outcome.status, "an admitted exchange is completed, not aborted")
                assertEquals(
                    emptyList<String?>(),
                    outcome.frames,
                    "a running lookup streamed its accepted frame, then met the ceiling with no further frame and no terminal event",
                )
            }
            // Only the first of them can show the ceiling falling on a stream that
            // was still open: by the time the reads behind it run, those exchanges
            // have expired and closed, so their end arrives as buffered bytes.
            val firstExpiryMillis = runningOutcomes.first().elapsedMillis
            assertTrue(
                firstExpiryMillis in 6_000..READ_BUDGET_MILLIS,
                "the ceiling was observed on the socket, not shortcut: the open stream closed after $firstExpiryMillis ms, " +
                    "expected it to close near ${StreamingHttpConfiguration.STREAM_TIMEOUT.toMillis()} ms",
            )

            // What expiry guarantees for the eight queued exchanges is asserted
            // here and below, where it bites: no queued lookup reaches any
            // effect — no storage read completes, no provider call is made, no
            // terminal event arrives. The one frame a queued exchange can legally
            // carry is `accepted`, and only when the queue hands its job to a
            // worker freed by another exchange's expiry in the sub-millisecond
            // gap before this exchange's own expiry is dispatched; the
            // controller's deadline check closes every wider case, and preview or
            // completion are impossible here anyway — the provider sits behind a
            // storage read this test never releases.
            val queuedOutcomes = queued.map { socket -> outcomeOf(Response(socket)) }
            queuedOutcomes.forEach { outcome ->
                assertEquals(200, outcome.status, "a queued exchange was admitted too, and it is completed, not aborted")
                assertTrue(
                    outcome.frames == emptyList<String?>() || outcome.frames == listOf<String?>("accepted"),
                    "an expired queued exchange carries at most an accepted frame and never a terminal event, got ${outcome.frames}",
                )
            }

            assertEquals(0, provider.callCount, "no expired lookup, running or queued, reached the provider")
            val servedAtExpiry = store.servedReads
            assertEquals(
                servedAtStart,
                servedAtExpiry,
                "no expired lookup completed the storage read its worker was blocked in",
            )

            awaitWithin(READ_BUDGET_MILLIS.toLong(), "the cancelled jobs and interrupted workers to drain the pool") {
                streamWorkers.activeCount == 0 && streamWorkers.queueSize == 0
            }
            assertEquals(
                servedAtExpiry,
                store.servedReads,
                "draining did not resurrect the queued lookups: cancelled jobs never reached the store",
            )
        } finally {
            store.releaseReads()
            running.forEach { stream -> runCatching { stream.close() } }
            queued.forEach { socket -> runCatching { socket.close() } }
        }

        loopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
            assertEquals(200, stream.status, "capacity came back: the pool serves again after the expiry")
            assertEquals(
                listOf("accepted", "complete"),
                stream.awaitFramesToTheEnd().map { it.name },
                "a stored lookup runs normally on the recovered workers",
            )
        }
        loopback.exchange(Request(body = lookupBody("последующий после истечения"))).use { stream ->
            assertEquals(200, stream.status, "a cold lookup still gets a stream")
            assertEquals(
                listOf("accepted", "preview", "complete"),
                stream.awaitFramesToTheEnd().map { it.name },
                "and generation capacity returned: nothing expired a generation slot",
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
        // than a transaction that is still in flight. The exchange's own failure
        // callbacks may end the lookup long before §6's ceiling bounds the wait.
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

    /**
     * The same client going away, pinned from the other side: while the lookup
     * still has work outstanding. The provider is stopped *before* it attempts its
     * preview when the socket is reset and is only then let on, so whatever the
     * exchange decides, it decides with the card and the history row still
     * unwritten.
     *
     * Two observations make "the disconnect ended this" a fact rather than an
     * inference. The provider records how much of its own §6 budget was unspent at
     * the moment its work ended, so a signal that arrives with budget left is the
     * exchange being cancelled and not a deadline — the stream's own ten-second
     * ceiling would have spent the provider's six seconds before it fired. And the
     * gate before the final content stays closed throughout, so the provider never
     * handed its answer over: the write this lookup would have made is the one that
     * never happened, which is what the earlier version of this test could not
     * tell apart from a generation that simply finished (PR 27, review round 1).
     *
     * The retry runs on the *same* phrase on purpose: a disconnected lookup that
     * left its key reserved would answer the retry `lookup_in_progress`, and one
     * that left a worker held would answer it `busy`, instead of streaming.
     */
    @Test
    fun `a disconnect while the provider is mid-flight ends the lookup before any write`() {
        provider.mode = ControlledProvider.Mode.HALTED
        val coldKey = keyOf(coldPhrase)
        val stream = loopback.exchange(Request(body = lookupBody(coldPhrase)))
        try {
            assertEquals(200, stream.status, "a cold lookup opens its stream before the provider answers")
            assertFrameShape(stream.awaitFrame("accepted"), "accepted")
            awaitWithin(READ_BUDGET_MILLIS.toLong(), "the provider to be stopped before it attempts its preview") {
                provider.isAwaitingPreview
            }
            assertTrue(provider.completionStillGated, "the generation is mid-flight: its final content has not been handed over")

            stream.closeAbruptly()
            provider.releasePreview()

            awaitWithin(READ_BUDGET_MILLIS.toLong(), "the reset socket to end the provider's work") {
                provider.providerWaitInterrupted || provider.previewDeliveryFailed
            }
            val signal = when {
                provider.previewDeliveryFailed && provider.providerWaitInterrupted ->
                    "a preview write the transport refused and an interrupted provider wait"

                provider.previewDeliveryFailed -> "a preview write the transport refused"
                else -> "an interrupted provider wait"
            }
            assertTrue(
                provider.signalBudgetRemainingMillis > 0L,
                "$signal arrived while the provider still had ${provider.signalBudgetRemainingMillis} ms of its own " +
                    "§6 budget unspent, so it is the client leaving and not a deadline",
            )
            assertTrue(provider.completionStillGated, "and it arrived while the write was still ahead of the lookup")

            awaitWithin(READ_BUDGET_MILLIS.toLong(), "the disconnected lookup's worker to be handed back") {
                streamWorkers.activeCount == 0
            }
            assertNull(store.findCard(coldKey), "§4: a lookup interrupted mid-generation persisted no card")
            assertEquals(0, rowCount("lookup_history"), "and no history row")
        } finally {
            provider.releasePreview()
            provider.releaseCompletion()
            runCatching { stream.close() } // already reset on the happy path; a socket must not outlive the test
        }

        provider.mode = ControlledProvider.Mode.GENERATE
        loopback.exchange(Request(body = lookupBody(coldPhrase))).use { retry ->
            assertEquals(200, retry.status, "the same key is lookupable again: the disconnected lookup left nothing reserved")
            assertEquals(
                listOf("accepted", "preview", "complete"),
                retry.awaitFramesToTheEnd().map { it.name },
                "and the retry streams the generation the interrupted lookup never persisted",
            )
        }
        val written = checkNotNull(store.findCard(coldKey)) { "the retry persisted the card" }
        assertEquals(1L, written.revision, "as one complete card, not as a partial one")
        assertEquals(1, rowCount("lookup_history"), "with exactly one history row")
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

    // ── reviewed-only mode (#34) ────────────────────────────────────────────

    /**
     * The same production stack started with
     * `phrasematch.lookup.mode=reviewed-only` (#34), so the SSE frames a
     * reviewed-only lookup writes are asserted over the loopback socket. The
     * property gives this nested suite its own cached context beside the
     * outer suite's default-`poc` one; the outer class's `@BeforeEach` still
     * runs for these tests, so each starts from the freshly seeded database.
     * The port, provider, and store doubles below belong to *this* context,
     * which is why the suite re-injects them instead of borrowing the outer
     * fields — the outer instance's own injections serve the outer context.
     */
    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["phrasematch.lookup.mode=reviewed-only"])
    @Import(LookupControllerTest.ControlledDoubles::class)
    inner class ReviewedOnlyMode {

        // The datasource for this context comes from the outer companion's
        // @DynamicPropertySource: Spring's dynamic-property discovery walks
        // enclosing classes, so the nested context binds the same Testcontainers
        // PostgreSQL as the outer one.

        @LocalServerPort private var reviewedOnlyPort: Int = 0

        @Autowired private lateinit var reviewedOnlyProvider: ControlledProvider

        private val reviewedOnlyLoopback: Loopback get() = Loopback(reviewedOnlyPort)

        @Test
        fun `a reviewed-only lookup of a seeded phrase streams accepted then complete from storage, writing nothing`() {
            reviewedOnlyLoopback.exchange(Request(body = lookupBody(seedPhrase))).use { stream ->
                assertEquals(200, stream.status, "an admitted reviewed-only lookup is answered with a stream")
                assertStreamHeaders(stream)

                val accepted = stream.awaitFrame("accepted")
                assertFrameShape(accepted, "accepted")
                val complete = stream.awaitFrame("complete")
                assertFrameShape(complete, "complete")
                assertEquals(setOf("card", "servedFrom"), complete.json.fieldNames().asSequence().toSet(), "§4's complete event")
                assertEquals("stored", complete.json.get("servedFrom").asText(), "the authored card is served from storage")
                val card = complete.json.get("card")
                assertEquals(1, card.get("revision").asInt(), "the seed is served at its authored revision")
                assertEquals("seed", card.get("provenance").get("origin").asText(), "only an authored card is served")
                stream.awaitEnd("complete")
            }

            assertEquals(0, reviewedOnlyProvider.callCount, "reviewed-only never reaches the provider")
            assertEquals(0, rowCount("lookup_history"), "a reviewed-only read records no history")
            assertEquals(2, rowCount("card_documents"), "and writes no card")
        }

        @Test
        fun `a reviewed-only lookup without an authored card streams the coverage error and persists nothing`() {
            reviewedOnlyLoopback.exchange(Request(body = lookupBody(coldPhrase))).use { stream ->
                assertEquals(200, stream.status, "the stream opens before the coverage verdict, so it is an event")
                assertStreamHeaders(stream)

                val frames = stream.awaitFramesToTheEnd()
                assertEquals(listOf("accepted", "lookup_error"), frames.map { it.name }, "§4's event order for a coverage miss")
                assertFrameShape(frames.first(), "accepted")
                assertFrameShape(frames.last(), "lookup_error")

                val error = frames.last().json
                assertEquals(setOf("code", "message", "retryable"), error.fieldNames().asSequence().toSet(), "§4's lookup_error envelope")
                assertEquals("unsupported_phrase", error.get("code").asText(), "the coverage error's §4 code")
                assertEquals("No reviewed card is available for this phrase.", error.get("message").asText(), "the pinned coverage message")
                assertFalse(error.get("retryable").asBoolean(), "the coverage error is not retryable")
            }

            assertEquals(0, reviewedOnlyProvider.callCount, "a coverage miss never reaches the provider")
            assertNull(store.findCard(keyOf(coldPhrase)), "the coverage error persists no card")
            assertEquals(0, rowCount("lookup_history"), "and no history row")
            assertEquals(2, rowCount("card_documents"), "the seeded cards are untouched")
        }
    }

    // ── doubles ──────────────────────────────────────────────────────────────

    /**
     * A provider whose behavior *and timing* the test drives. In gated mode it
     * hands its preview over and then blocks inside [LookupProvider.generate]
     * until the test releases or interrupts it, which is what makes
     * preview-before-completion observable from the client's side and what lets
     * the ceiling test see a blocked worker actually released.
     * [isAwaitingCompletion] is raised **before** the preview is handed over, so
     * a client that has read a preview frame has provably read it mid-lookup.
     *
     * Halting mode gates a generation twice — before its preview is attempted and
     * again just before its final content would be handed back — so a test can end
     * the exchange while the work is genuinely mid-flight, with the write still
     * ahead of the provider. Every way that work ends short of its own deadline is
     * recorded together with the budget still unspent at that instant, so
     * "the stream ended this lookup" can be told apart from "the §6 budget ran
     * out", which is the difference the disconnect test is about.
     *
     * Its bounded wait follows the rule the architect note on T-008 pins for
     * adapters: budget and spent work are compared as differences, so they stay
     * right across a `System.nanoTime` wrap.
     */
    private class ControlledProvider : LookupProvider {

        enum class Mode { GENERATE, GATED, HALTED, UNSUPPORTED, TIMEOUT, UNAVAILABLE }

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
        private val awaitingPreview = AtomicBoolean(false)
        private val calls = AtomicInteger()
        private val provenance = GeneratedProvenance("controlled", "controlled-double", "test-1")

        /** The point just before final content: held by [Mode.GATED] and [Mode.HALTED] until [releaseCompletion]. */
        @Volatile
        private var gate = CountDownLatch(1)

        /** The point before the preview is attempted: held by [Mode.HALTED] until [releasePreview]. */
        @Volatile
        private var previewGate = CountDownLatch(1)

        private val interruptedAtWait = AtomicBoolean(false)
        private val previewDeliveryRefused = AtomicBoolean(false)

        /**
         * Millis of the halted call's own budget left when the first signal that
         * its stream had ended arrived, or -1 (no signal) while none has. Recorded
         * before the flag that reports it, so a test that has seen the signal has
         * this reading too.
         */
        private val signalBudgetLeftMillis = AtomicLong(NO_SIGNAL_MILLIS)

        val isAwaitingCompletion: Boolean get() = awaiting.get()
        val callCount: Int get() = calls.get()

        /** True while a halted provider is stopped before attempting its preview. */
        val isAwaitingPreview: Boolean get() = awaitingPreview.get()

        /** True while a halted provider is still gated before its final content, which is while the write is still ahead of it. */
        val completionStillGated: Boolean get() = gate.count > 0L

        /** True when one of a halted call's waits was ended by interruption: the exchange's cancellation, arriving at the provider's own wait. */
        val providerWaitInterrupted: Boolean get() = interruptedAtWait.get()

        /** True when the preview callback refused the preview: how a client that went away reaches the provider. */
        val previewDeliveryFailed: Boolean get() = previewDeliveryRefused.get()

        /** Millis of the provider's own budget that were unspent when the first signal arrived, or -1 while no signal has arrived. */
        val signalBudgetRemainingMillis: Long get() = signalBudgetLeftMillis.get()

        fun reset() {
            mode = Mode.GENERATE
            awaiting.set(false)
            awaitingPreview.set(false)
            interruptedAtWait.set(false)
            previewDeliveryRefused.set(false)
            signalBudgetLeftMillis.set(NO_SIGNAL_MILLIS)
            calls.set(0)
            gate = CountDownLatch(1)
            previewGate = CountDownLatch(1)
        }

        /** Lets a generation gated before its final content finish. */
        fun releaseCompletion() {
            gate.countDown()
        }

        /** Lets a halted generation reach its preview. */
        fun releasePreview() {
            previewGate.countDown()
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

                Mode.HALTED -> haltedGeneration(request, onPreview, content)

                Mode.UNSUPPORTED -> ProviderResult.Failed(ProviderFailure.UnsupportedPhrase)
                Mode.TIMEOUT -> ProviderResult.Failed(ProviderFailure.Timeout)
                Mode.UNAVAILABLE -> ProviderResult.Failed(ProviderFailure.Unavailable)
            }
        }

        /**
         * A generation stopped at both of the double's gates.
         *
         * Whichever way the two waits and the preview attempt end, the content is
         * handed back as though they had all opened: whether a generation whose
         * exchange was cancelled is sent, persisted, or refused is the lookup
         * layer's decision, and the double's part is to have the content ready
         * while the exchange still has work outstanding. Only a call whose budget
         * ran out *before* it ever attempted its preview answers with the typed
         * failure the port requires of an adapter that never got an answer out.
         */
        private fun haltedGeneration(request: ProviderRequest, onPreview: PreviewSink, content: CardContent): ProviderResult {
            val started = System.nanoTime()
            val budget = request.deadlineNanos - started
            awaitingPreview.set(true)
            try {
                when (awaitGate(previewGate, started, budget)) {
                    Gate.RELEASED -> Unit
                    Gate.INTERRUPTED -> signalInterrupted(started, budget)
                    Gate.EXPIRED -> return ProviderResult.Failed(ProviderFailure.Timeout)
                }
                try {
                    onPreview.onPreview(previewOf(content))
                } catch (@Suppress("TooGenericExceptionCaught") refused: RuntimeException) {
                    // The lookup layer ends the provider's work at the point its
                    // own send failed, so a refused preview arrives here as the
                    // exception that unwinds this call.
                    signalPreviewDeliveryFailed(started, budget)
                }
                if (awaitGate(gate, started, budget) == Gate.INTERRUPTED) {
                    signalInterrupted(started, budget)
                }
            } finally {
                awaitingPreview.set(false)
            }
            return ProviderResult.Generated(content, provenance)
        }

        /** Records the interruption first and the flag after it, so a test that sees the signal sees its timing too. */
        private fun signalInterrupted(started: Long, budget: Long) {
            recordSignalBudget(started, budget)
            interruptedAtWait.set(true)
        }

        private fun signalPreviewDeliveryFailed(started: Long, budget: Long) {
            recordSignalBudget(started, budget)
            previewDeliveryRefused.set(true)
        }

        /** Keeps the first signal's reading of the unspent budget: the earliest one is the one that ends the lookup. */
        private fun recordSignalBudget(started: Long, budget: Long) {
            val unspentNanos = budget - (System.nanoTime() - started)
            signalBudgetLeftMillis.compareAndSet(NO_SIGNAL_MILLIS, unspentNanos / 1_000_000L)
        }

        /** How one bounded gate wait ended. */
        private enum class Gate { RELEASED, INTERRUPTED, EXPIRED }

        /**
         * Waits on [latch] within one call's own budget — [started] plus [budget]
         * on the monotonic clock, compared as differences — and restores the
         * interrupt flag when an interruption ends the wait, as the provider port
         * requires of an adapter.
         */
        private fun awaitGate(latch: CountDownLatch, started: Long, budget: Long): Gate {
            while (true) {
                val left = budget - (System.nanoTime() - started)
                if (left <= 0L) return Gate.EXPIRED
                try {
                    if (latch.await(minOf(left, DEADLINE_SLICE_NANOS), TimeUnit.NANOSECONDS)) return Gate.RELEASED
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Gate.INTERRUPTED
                }
            }
        }

        /** Blocks until [releaseCompletion], this request's deadline, or an interrupt ends the wait. */
        private fun awaitCompletion(request: ProviderRequest): Boolean {
            val started = System.nanoTime()
            return awaitGate(gate, started, request.deadlineNanos - started) == Gate.RELEASED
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
     * The production JDBC store with two switches for the capacity tests:
     * [holdReads] makes [findCard] wait — that is the first thing an admitted
     * lookup does, so the pool fills with genuinely mid-flight lookups, each
     * holding a worker and no database connection — and `servedReads` counts
     * the reads that actually reached the delegate, which is how the ceiling
     * test proves an expired job never completed a lookup of its own.
     */
    private class GateableCardStore(private val delegate: CardStore) : CardStore {

        @Volatile
        private var hold: CountDownLatch? = null

        private val held = AtomicInteger()
        private val served = AtomicInteger()

        val heldLookups: Int get() = held.get()
        val servedReads: Int get() = served.get()

        fun reset() {
            hold?.countDown()
            hold = null
            held.set(0)
            served.set(0)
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
            val gate = hold ?: run {
                served.incrementAndGet()
                return delegate.findCard(key)
            }
            held.incrementAndGet()
            try {
                check(gate.await(HOLD_BUDGET_SECONDS, TimeUnit.SECONDS)) {
                    "storage reads were held for $HOLD_BUDGET_SECONDS s without the test releasing them"
                }
            } finally {
                held.decrementAndGet()
            }
            served.incrementAndGet()
            return delegate.findCard(key)
        }

        override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
            delegate.recordStoredLookup(key, submittedPhrase, lookedUpAt)

        override fun insertGeneratedCard(submission: GeneratedCard): Card = delegate.insertGeneratedCard(submission)
    }

    // ── assertions and fixtures ──────────────────────────────────────────────

    private data class Refusal(val what: String, val request: Request, val code: String, val status: Int)

    /** What one expired exchange looked like from its client: its status, its frames, and how long it stayed open. */
    private data class Outcome(val status: Int, val frames: List<String?>, val elapsedMillis: Long)

    /**
     * Reads one exchange to the end of its body and reports what it carried from
     * here on, closing the connection when the body ends. The elapsed time is
     * measured around the reads, because what matters is when the body ended, and
     * for a stream that was already open its remaining frames and its end both
     * arrive while this read waits.
     */
    private fun outcomeOf(response: Response): Outcome {
        val startedAt = System.nanoTime()
        val frames = response.use { checked -> checked.awaitFramesToTheEnd().map { frame -> frame.name } }
        return Outcome(response.status, frames, (System.nanoTime() - startedAt) / 1_000_000L)
    }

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
     * §4's frame, asserted on the bytes the server wrote: an `event:` line, one
     * `data:` line holding the event's one JSON object, and the dispatching
     * blank line — nothing else, and no line break inside the payload.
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
     * MVC's async request timeout — what bounds an open stream that carries no
     * per-emitter timeout. Read from the adapter field because there is no
     * public getter, and the value, not the call that set it, is what §6 pins.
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

// ── the clients ──────────────────────────────────────────────────────────────

/**
 * One request to write on the raw client. `chunked` is what makes §4's cap meet
 * a body with no declared length; `path` reaches the wire byte-for-byte, which
 * is the point of the noncanonical-spelling test; `hostHeader` states an
 * authority the guard must notice or not; `ifMatch` is the §4 precondition the
 * card correction route requires and the shared guard does not look at.
 */
private data class Request(
    val path: String = LOOKUP_PATH,
    val method: String = "POST",
    val body: ByteArray = ByteArray(0),
    val contentType: String? = "application/json",
    val origin: String? = null,
    val hostHeader: String? = null,
    val chunked: Boolean = false,
    val ifMatch: String? = null,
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
 * [send] writes a request and hands back the open connection without reading,
 * which is how the capacity tests fill the streaming pool: a queued submission
 * has written its whole request and received no byte back.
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
            request.ifMatch?.let { append("If-Match: ").append(it).append("\r\n") }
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

/** The JDK HttpClient used for plain exchanges: nothing about them needs raw bytes. */
private class Standard(private val port: Int) {

    private val client = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MILLIS.toLong()))
        .build()

    /** One buffered method-path-body exchange; the envelope and status are all its caller reads. */
    fun exchange(
        method: String,
        path: String,
        body: ByteArray,
        contentType: String? = null,
        origin: String? = null,
    ): SimpleResponse {
        val builder = HttpRequest.newBuilder(URI("http://$LOOPBACK_HOST:$port$path"))
            .timeout(Duration.ofMillis(READ_BUDGET_MILLIS.toLong()))
            .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
        contentType?.let { builder.header("Content-Type", it) }
        origin?.let { builder.header("Origin", it) }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        return SimpleResponse(
            response.statusCode(),
            response.headers().firstValue("Content-Type").orElse(""),
            String(response.body(), StandardCharsets.UTF_8),
        )
    }
}

/** A buffered exchange: status, the one header its readers consult, and the whole body as text. */
private data class SimpleResponse(val status: Int, val contentType: String, val bodyText: String)

/** The response side of the raw client: head parsed, body read as it arrives, §4's frames assembled from bytes. */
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
     * interrupted lookup, [NextFrame.TimedOut] this client's read budget spent.
     * A frame dispatches only on a blank line, so chunk boundaries, comments,
     * and unknown fields cannot end one early, and bytes are reassembled per
     * line so a boundary inside a multi-byte character cannot corrupt it.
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
     * reads the ASCII of a status line, a header, or a chunk size without
     * failing on a byte it was not written for. Null at a clean end.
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
 * bound it is, and line reads that hand back the bytes they consumed so a
 * frame's own bytes can be reconstructed exactly.
 */
private class BodyReader(
    private val lines: RawLines,
    private val chunked: Boolean,
    private val declaredLength: Long?,
) {
    private var chunkRemaining = 0L
    private var served = 0L
    private var atEnd = false

    /** A byte read ahead while telling CRLF from a lone CR, kept so its accounting is not counted twice. */
    private var pending = NO_BYTE

    /** The next body byte, or -1 once the body is known to be over. */
    fun read(): Int {
        if (pending != NO_BYTE) {
            val carried = pending
            pending = NO_BYTE
            return carried // already charged against the chunk or the declared length when read ahead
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

/**
 * A probe of the readiness boundary of [StreamingHttpConfiguration]'s lookup
 * stream interceptor: registered behind it in the chain — whose async-start
 * hooks MVC invokes in reverse order, so behind means *first* to run — it
 * pauses MVC's initial dispatch in its own `afterConcurrentHandlingStarted`,
 * after the handler returned and async started but before the production
 * hook counts the submitted job's latch down. Unarmed, the hook is a null
 * check and a return on every request, so the other tests in this suite feel
 * nothing from its presence.
 */
internal class LookupReadinessProbe : AsyncHandlerInterceptor {

    private val arrived = AtomicReference<CountDownLatch?>()
    private val pause = AtomicReference<CountDownLatch?>()

    override fun afterConcurrentHandlingStarted(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any,
    ) {
        val gate = pause.get() ?: return
        checkNotNull(arrived.get()).countDown()
        check(gate.await(PROBE_PAUSE_BUDGET_SECONDS, TimeUnit.SECONDS)) { "the readiness probe was armed and never released" }
    }

    /** Arms the pause for the next async exchange; fails if one is already armed. */
    fun arm() {
        arrived.set(CountDownLatch(1))
        check(pause.getAndSet(CountDownLatch(1)) == null) { "the readiness probe was armed twice" }
    }

    /** True when an armed exchange's initial dispatch reached the pause, within the read budget. */
    fun awaitReached(): Boolean =
        checkNotNull(arrived.get()) { "the readiness probe is not armed" }
            .await(READ_BUDGET_MILLIS.toLong(), TimeUnit.MILLISECONDS)

    /** Lets the paused dispatch finish, so MVC's own readiness hook runs. */
    fun release() {
        pause.get()?.countDown()
    }

    /** Unarms, and lets any still-paused dispatch through whatever the test did. */
    fun disarm() {
        arrived.set(null)
        pause.getAndSet(null)?.countDown()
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
private const val PROBE_PAUSE_BUDGET_SECONDS = 5L
private const val READINESS_GRACE_MILLIS = 500L
private const val DEADLINE_SLICE_NANOS = 20_000_000L

/** The controlled provider's "no signal has arrived yet" reading of a call's unspent budget; every real reading is a duration. */
private const val NO_SIGNAL_MILLIS = -1L
private const val CR = 13
private const val LF = 10
private const val ENDED = -1
private const val NO_BYTE = -2
private val CRLF = "\r\n".toByteArray(StandardCharsets.US_ASCII)
