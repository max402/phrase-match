package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.live.DraftConfig
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * GH-168's suite for the ordinary live generation adapter and its selection:
 * [LiveKnowledgeGenerationProvider] against a real loopback endpoint, and
 * [KnowledgeProviderConfiguration]'s provider selection over the production
 * `application.yml`, plus one full developer-start integration case.
 *
 * The endpoint tests follow [LiveLookupProviderTest]'s shape: each test starts
 * its own `com.sun.net.httpserver` on `127.0.0.1:0`, records every request that
 * arrives, and answers with exactly the bytes its scenario names. The success
 * scenario answers with the classpath fixture card — the same document
 * [FixtureKnowledgeGenerationProvider] replays — so an accepted generation here
 * is the adapter's parse of contract-shaped content, and every request-field
 * assertion reads the body the encoder actually put on the wire.
 *
 * What it proves, against the ticket's acceptance criteria:
 *
 * - AC1 — the stub verifies the exact approved D1 request field set (`model`,
 *   the two `messages`, `stream=false`, `max_tokens=16000`,
 *   `chat_template_kwargs.enable_thinking=true`), the pinned system-prompt
 *   suffix, and the exclusion of history and credentials from the JSON body,
 *   with the call count captured;
 * - AC2 — the timeout case returns the approved typed failure
 *   (`Timeout` → `provider_timeout`) with the pinned single-attempt call count;
 * - the provider refusal — a non-2xx endpoint — answers one outbound attempt
 *   and the approved typed failure (`Unavailable` → `provider_unavailable`),
 *   and the model's clean unsupported verdict
 *   (`UnsupportedPhrase` → `unsupported_phrase`) and an answer that cannot
 *   become card content (`InvalidOutput` → `invalid_provider_output`) are
 *   typed failures after one attempt too;
 * - the bounded response — a body one byte past the 1 MiB cap is refused
 *   without being buffered whole, and a redirect is an outcome, never a
 *   second POST;
 * - AC3 — a developer start with the ordinary-live configuration unset selects
 *   the fixture adapter, the full configuration selects the live adapter as
 *   the primary generation provider, and a partial configuration fails the
 *   start. [LiveKnowledgeProviderStartupIntegrationTest] proves AC3 on a full
 *   production-context start.
 */
class LiveKnowledgeGenerationProviderTest {

    @TempDir
    lateinit var temp: Path

    // ── fixture text ─────────────────────────────────────────────────────────

    private val json = DomainJson.mapper

    /** The one fixed synthetic system prompt this suite configures. */
    private val testPrompt = "Ты генерируешь карточки для устойчивых выражений."

    /**
     * The pinned unsupported-expression suffix the encoder appends to every
     * system prompt, copied from [app.phrasematch.provider.live.DraftRequestEncoder]
     * so the test pins the bytes the production constant produces.
     */
    private val unsupportedSuffix =
        "Если выражение не поддерживается, верни только JSON-объект " +
            "{\"unsupported\":true,\"reason\":\"<краткая причина по-русски>\"}. " +
            "Не добавляй других полей или текста."

    /** The classpath fixture card: the content a successful answer carries. */
    private val fixtureDocument =
        checkNotNull(javaClass.classLoader.getResourceAsStream(FixtureKnowledgeGenerationProvider.FIXTURE_RESOURCE)) {
            "${FixtureKnowledgeGenerationProvider.FIXTURE_RESOURCE} is not on the test classpath"
        }.use { it.readBytes().toString(StandardCharsets.UTF_8) }

    private val fixtureContent: CardContent
        get() = json.readValue(fixtureDocument, CardContent::class.java)

    /** The canonical key of the fixture phrase, derived here as the job path derives it. */
    private val fixtureKey: LookupKey
        get() = LookupKey.of(SourceLanguage.RU, DomainJson.readDocument(fixtureDocument).path("source").path("phrase").asText())

    private fun generationRequest(key: LookupKey = fixtureKey) =
        KnowledgeGenerationRequest(key, listOf(TargetLanguage.DE, TargetLanguage.EN))

    // ── the loopback endpoint ────────────────────────────────────────────────

    /** One request as the endpoint saw it: method, target, headers, body bytes. */
    private class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    )

    /**
     * A loopback completions endpoint: it records each request it receives and
     * answers it through [respond], whose second parameter is the latch [close]
     * counts down — so a responder that stalls a body ends as soon as the
     * fixture closes instead of sitting out its own ceiling.
     */
    private class LoopbackEndpoint(private val respond: (HttpExchange, CountDownLatch) -> Unit) : AutoCloseable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val released = CountDownLatch(1)

        private val threads = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "live-generation-loopback").apply { isDaemon = true }
        }

        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { exchange -> handle(exchange) }
            start()
        }

        val completionsUri: URI = URI("http://127.0.0.1:${server.address.port}/v1/chat/completions")

        private fun handle(exchange: HttpExchange) {
            try {
                val body = exchange.requestBody.use { it.readAllBytes() }
                requests += RecordedRequest(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.toString(),
                    headers = exchange.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values },
                    body = body,
                )
                respond(exchange, released)
            } catch (@Suppress("SwallowedException") hungUp: IOException) {
                // The adapter ended its own exchange; there is nothing left to answer.
            } finally {
                runCatching { exchange.close() }
            }
        }

        override fun close() {
            released.countDown()
            server.stop(0)
            threads.shutdownNow()
        }
    }

    /** Answers [exchange] with [status] and exactly [bytes], then closes the body. */
    private fun respond(exchange: HttpExchange, status: Int, bytes: ByteArray) {
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        if (bytes.isNotEmpty()) {
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) =
        respond(exchange, status, body.toByteArray(StandardCharsets.UTF_8))

    /** One byte past the 1 MiB response cap. */
    private fun oversizedBody(): ByteArray = ByteArray(1_048_577)

    /**
     * Answers with chunked 2xx headers, writes a partial body, and delivers
     * nothing more until the fixture closes — the stalled attempt AC2's
     * timeout rides on.
     */
    private fun stallBody(exchange: HttpExchange, released: CountDownLatch) {
        exchange.sendResponseHeaders(200, 0L)
        val out = exchange.responseBody
        out.write("""{"id":"chatcmpl-1","choices":[{"finish_reason":""".toByteArray(StandardCharsets.UTF_8))
        out.flush()
        released.await(30, TimeUnit.SECONDS)
        runCatching { out.close() }
    }

    // ── the adapter under test ───────────────────────────────────────────────

    private fun configFor(endpoint: LoopbackEndpoint): DraftConfig =
        DraftConfig(
            completionsUri = endpoint.completionsUri,
            model = "flash-next",
            prompt = testPrompt,
            promptVersion = "test-v1",
            apiKey = "test-api-key-123",
        )

    private fun adapter(
        endpoint: LoopbackEndpoint,
        timeout: Duration = Duration.ofMinutes(10),
    ): LiveKnowledgeGenerationProvider = LiveKnowledgeGenerationProvider(configFor(endpoint), timeout = timeout)

    /**
     * A bounded non-streaming envelope in the runtime's shape: [content]
     * verbatim in `choices[0].message.content`, `finish_reason` [finish], and
     * the runtime metadata the adapter must read past — `usage` and a
     * `reasoning_content` — alongside them.
     */
    private fun envelopeBytes(content: String, finish: String = "stop"): ByteArray {
        val message = StringBuilder("\"role\":\"assistant\"")
        message.append(",\"reasoning_content\":").append(json.writeValueAsString("ignored reasoning"))
        message.append(",\"content\":").append(json.writeValueAsString(content))
        val choice = StringBuilder("\"index\":0,\"message\":{").append(message).append('}')
        choice.append(",\"finish_reason\":").append(json.writeValueAsString(finish))
        return (
            """{"id":"chatcmpl-1","model":"flash-next","metrics":{"latency_ms":42000},""" +
                """"choices":[{$choice}],"usage":{"completion_tokens":120}}"""
            ).toByteArray(StandardCharsets.UTF_8)
    }

    // ── AC1: the exact approved request fields, and nothing else in the body ──

    @Test
    @Timeout(60)
    fun `the success path sends exactly one authenticated post with the approved field set and publishes the generated card`() {
        LoopbackEndpoint { exchange, _ ->
            respond(exchange, 200, envelopeBytes(fixtureDocument))
        }.use { endpoint ->
            val previews = mutableListOf<LookupPreview>()
            val result = adapter(endpoint).generate(generationRequest()) { previews += it }

            // One outbound attempt, authenticated, JSON on both sides.
            assertEquals(1, endpoint.requests.size, "one generate call sends exactly one POST")
            val recorded = endpoint.requests.single()
            assertEquals("POST", recorded.method)
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals(listOf("Bearer test-api-key-123"), recorded.headers["authorization"])
            assertEquals(listOf("application/json"), recorded.headers["content-type"])

            // AC1 — the body is exactly the approved D1 field set.
            val body = DomainJson.readDocument(String(recorded.body, StandardCharsets.UTF_8))
            assertEquals(
                listOf("chat_template_kwargs", "max_tokens", "messages", "model", "stream"),
                body.fieldNames().asSequence().toList().sorted(),
                "the body carries exactly the approved request fields",
            )
            assertEquals("flash-next", body.path("model").asText())
            assertTrue(body.path("stream").isBoolean)
            assertEquals(false, body.path("stream").booleanValue())
            assertEquals(16_000, body.path("max_tokens").intValue())
            assertEquals(
                listOf("enable_thinking"),
                body.path("chat_template_kwargs").fieldNames().asSequence().toList().sorted(),
            )
            assertTrue(body.path("chat_template_kwargs").path("enable_thinking").booleanValue())

            // The two messages: the configured prompt with the pinned suffix,
            // then the job's lookup request and nothing else.
            val messages = body.path("messages")
            assertTrue(messages.isArray)
            assertEquals(2, messages.size())
            assertEquals("system", messages.get(0).path("role").asText())
            assertEquals(
                testPrompt + "\n\n" + unsupportedSuffix,
                messages.get(0).path("content").asText(),
                "the system message is the configured prompt plus the pinned unsupported suffix",
            )
            assertEquals("user", messages.get(1).path("role").asText())
            val userContent = DomainJson.readDocument(messages.get(1).path("content").asText())
            assertEquals(
                listOf("phrase", "sourceLanguage", "targetLanguages"),
                userContent.fieldNames().asSequence().toList().sorted(),
                "the user message carries exactly the approved lookup request fields",
            )
            assertEquals(fixtureKey.normalizedPhrase, userContent.path("phrase").asText())
            assertEquals("ru", userContent.path("sourceLanguage").asText())
            assertEquals(
                listOf("de", "en"),
                userContent.path("targetLanguages").map { it.asText() },
            )

            // AC1 — history and credentials stay out of the JSON body: the
            // exact field sets above admit neither, and the key and the
            // endpoint appear in no body byte.
            val bodyText = String(recorded.body, StandardCharsets.UTF_8)
            assertFalse(bodyText.contains("test-api-key-123"), "the bearer key never rides in the body")
            assertFalse(bodyText.contains("chat/completions"), "the endpoint never rides in the body")
            assertFalse(body.has("history"), "the body carries no history field")
            assertFalse(userContent.has("history"), "the user message carries no history field")

            // The answer: the fixture card content, the run's provenance, and
            // one preview from the answer's first German variant.
            val generated = assertInstanceOf(KnowledgeGenerationResult.Generated::class.java, result)
            assertEquals(fixtureContent, generated.content)
            assertEquals(
                GeneratedProvenance(provider = "mac-studio", model = "flash-next", promptVersion = "test-v1"),
                generated.provenance,
            )
            assertEquals(1, previews.size, "the adapter sends at most one preview")
            val fixture = fixtureContent
            val german = fixture.targets.first { it.language == TargetLanguage.DE }
            assertEquals(
                LookupPreview(
                    meaning = fixture.meaning,
                    language = TargetLanguage.DE,
                    variant = german.variants.first(),
                ),
                previews.single(),
            )
        }
    }

    // ── AC2: the timeout case, with the pinned call count ────────────────────

    @Test
    @Timeout(60)
    fun `the timeout case returns the typed timeout failure with one outbound attempt`() {
        LoopbackEndpoint { exchange, released -> stallBody(exchange, released) }.use { endpoint ->
            val previews = mutableListOf<LookupPreview>()
            val result = adapter(endpoint, timeout = Duration.ofSeconds(3)).generate(generationRequest()) { previews += it }

            val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result)
            assertInstanceOf(KnowledgeGenerationFailure.Timeout::class.java, failed.failure)
            assertEquals(LookupStreamErrorCode.PROVIDER_TIMEOUT, failed.failure.streamCode)
            assertTrue(previews.isEmpty(), "a timed-out attempt publishes no preview")
            assertEquals(1, endpoint.requests.size, "the timeout does not resend: one outbound attempt, pinned")
        }
    }

    // ── the provider refusal and the model's verdicts ────────────────────────

    @Test
    @Timeout(60)
    fun `a refusing endpoint answers one outbound attempt and the typed unavailable failure`() {
        for (status in listOf(429, 503)) {
            LoopbackEndpoint { exchange, _ -> respond(exchange, status, "{\"error\":\"refused\"}") }.use { endpoint ->
                val result = adapter(endpoint).generate(generationRequest()) {}

                val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result, "HTTP $status")
                assertInstanceOf(KnowledgeGenerationFailure.Unavailable::class.java, failed.failure, "HTTP $status")
                assertEquals(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, failed.failure.streamCode, "HTTP $status")
                assertEquals(1, endpoint.requests.size, "HTTP $status: one outbound attempt, pinned")
            }
        }
    }

    @Test
    @Timeout(60)
    fun `a redirect is an outcome and never a second post`() {
        LoopbackEndpoint { exchange, _ ->
            exchange.responseHeaders.add("Location", "/moved")
            respond(exchange, 302, "")
        }.use { endpoint ->
            val result = adapter(endpoint).generate(generationRequest()) {}

            val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result)
            assertInstanceOf(KnowledgeGenerationFailure.Unavailable::class.java, failed.failure)
            assertEquals(1, endpoint.requests.size, "a redirect is not resent: one outbound attempt, pinned")
        }
    }

    @Test
    @Timeout(60)
    fun `the model's unsupported verdict is the typed unsupported failure`() {
        LoopbackEndpoint { exchange, _ ->
            respond(exchange, 200, envelopeBytes("""{"unsupported":true,"reason":"не устойчивое выражение"}"""))
        }.use { endpoint ->
            val previews = mutableListOf<LookupPreview>()
            val result = adapter(endpoint).generate(generationRequest()) { previews += it }

            val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result)
            assertInstanceOf(KnowledgeGenerationFailure.UnsupportedPhrase::class.java, failed.failure)
            assertEquals(LookupStreamErrorCode.UNSUPPORTED_PHRASE, failed.failure.streamCode)
            assertTrue(previews.isEmpty(), "an unsupported verdict publishes no preview")
            assertEquals(1, endpoint.requests.size)
        }
    }

    @Test
    @Timeout(60)
    fun `an answer that cannot become card content is the typed invalid output failure`() {
        val answers = mapOf(
            "content that is not JSON" to envelopeBytes("это не json"),
            "JSON that is not the card contract" to envelopeBytes("""{"meaning":"только значение"}"""),
            "a run truncated at the token cap" to envelopeBytes(fixtureDocument, finish = "length"),
        )
        for ((name, answer) in answers) {
            LoopbackEndpoint { exchange, _ -> respond(exchange, 200, answer) }.use { endpoint ->
                val previews = mutableListOf<LookupPreview>()
                val result = adapter(endpoint).generate(generationRequest()) { previews += it }

                val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result, name)
                assertInstanceOf(KnowledgeGenerationFailure.InvalidOutput::class.java, failed.failure, name)
                assertEquals(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, failed.failure.streamCode, name)
                assertTrue(previews.isEmpty(), "$name: an unreadable answer publishes no preview")
                assertEquals(1, endpoint.requests.size, "$name: one outbound attempt, pinned")
            }
        }
    }

    @Test
    @Timeout(60)
    fun `a response one byte past the 1 MiB cap is refused without being buffered whole`() {
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, oversizedBody()) }.use { endpoint ->
            val result = adapter(endpoint).generate(generationRequest()) {}

            val failed = assertInstanceOf(KnowledgeGenerationResult.Failed::class.java, result)
            assertInstanceOf(KnowledgeGenerationFailure.Unavailable::class.java, failed.failure)
            assertEquals(1, endpoint.requests.size)
        }
    }

    // ── AC3: the configuration selects the provider, and unset means fixture ──

    private val runner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withUserConfiguration(KnowledgeProviderConfiguration::class.java, FixtureKnowledgeGenerationProvider::class.java)

    @Test
    fun `a developer start with ordinary-live configuration unset selects the fixture adapter`() {
        runner.run { context ->
            // The real application.yml placeholder chain resolves every
            // ordinary-live setting to blank when unset.
            for (name in KnowledgeProviderConfiguration.LIVE_PROPERTY_NAMES) {
                assertTrue(
                    context.environment.getProperty(name).isNullOrBlank(),
                    "$name is blank under the shipped default, got ${context.environment.getProperty(name)}",
                )
            }
            assertEquals(
                1,
                context.getBeanNamesForType(KnowledgeGenerationProvider::class.java).size,
                "with the configuration unset the fixture is the only generation provider",
            )
            assertInstanceOf(
                FixtureKnowledgeGenerationProvider::class.java,
                context.getBean(KnowledgeGenerationProvider::class.java),
            )
        }
    }

    @Test
    fun `the ordinary-live configuration selects the live adapter as the primary generation provider`() {
        val promptFile = temp.resolve("prompt.txt")
        Files.writeString(promptFile, "Ты генерируешь карточки.")
        runner
            .withPropertyValues(
                "PHRASEMATCH_LIVE_BASE_URL=http://127.0.0.1:9/v1/",
                "PHRASEMATCH_LIVE_MODEL=flash-next",
                "PHRASEMATCH_LIVE_PROMPT_FILE=$promptFile",
                "PHRASEMATCH_LIVE_PROMPT_VERSION=test-v1",
                "PHRASEMATCH_LIVE_API_KEY=test-api-key-123",
            )
            .run { context ->
                assertEquals(
                    2,
                    context.getBeanNamesForType(KnowledgeGenerationProvider::class.java).size,
                    "the fixture stays registered beside the live adapter",
                )
                assertInstanceOf(
                    LiveKnowledgeGenerationProvider::class.java,
                    context.getBean(KnowledgeGenerationProvider::class.java),
                    "the configured live adapter is the primary, so every injection point receives it",
                )
            }
    }

    @Test
    fun `a partially set ordinary-live configuration fails the start`() {
        runner
            .withPropertyValues("PHRASEMATCH_LIVE_BASE_URL=http://127.0.0.1:9/v1/")
            .run { context ->
                assertTrue(
                    context.startupFailure != null,
                    "one setting of the five is not a silent default: the start must fail",
                )
            }
    }
}

/**
 * AC3 on a full developer start: the production application context boots with
 * the ordinary-live configuration unset — the shipped `application.yml`
 * defaults, no test overrides of the provider settings — and the single
 * [KnowledgeGenerationProvider] the context wires, and therefore the one
 * [app.phrasematch.lookup.GenerationPipeline] receives, is the fixture
 * adapter. The database is the pinned Testcontainers image every other
 * integration suite runs on; nothing here writes to it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class LiveKnowledgeProviderStartupIntegrationTest {

    @Autowired
    private lateinit var context: ApplicationContext

    companion object {

        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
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

    @Test
    fun `a developer start with ordinary-live configuration unset serves the pipeline through the fixture adapter`() {
        for (name in KnowledgeProviderConfiguration.LIVE_PROPERTY_NAMES) {
            assertTrue(
                context.environment.getProperty(name).isNullOrBlank(),
                "$name is unset on a default developer start, got ${context.environment.getProperty(name)}",
            )
        }
        assertEquals(
            1,
            context.getBeanNamesForType(KnowledgeGenerationProvider::class.java).size,
            "the default start registers exactly one generation provider",
        )
        assertInstanceOf(
            FixtureKnowledgeGenerationProvider::class.java,
            context.getBean(KnowledgeGenerationProvider::class.java),
            "the default start selects the fixture adapter",
        )
    }
}