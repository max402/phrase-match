package app.phrasematch.provider

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.live.DraftAdmission
import app.phrasematch.provider.live.DraftCardDecoder
import app.phrasematch.provider.live.DraftConfig
import app.phrasematch.provider.live.DraftDecodeResult
import app.phrasematch.provider.live.DraftFailureCode
import app.phrasematch.provider.live.DraftLanguage
import app.phrasematch.provider.live.DraftProvenance
import app.phrasematch.provider.live.DraftRequestEncoder
import app.phrasematch.provider.live.DraftResult
import app.phrasematch.provider.live.FlashNextDraftAdapter
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * T-018's suite for the orchestrated attempt: [FlashNextDraftAdapter] against a
 * real loopback endpoint, so every acceptance criterion is proved on a socket
 * rather than on a stub transport. Each test starts its own
 * `com.sun.net.httpserver` on `127.0.0.1:0`, records every request that
 * arrives, and answers with exactly the bytes its scenario names; the JDK client
 * inside the adapter reaches it over HTTP/1.1 the way the owner's runtime would.
 * No database, no Spring context, no Testcontainers, no Docker.
 *
 * The answers are synthetic envelope bodies in the shape #92 pins — the three
 * consumed paths, with `metrics` and `reasoning_content` beside them — and the
 * draft inside is the synthetic Russian object in [russianDraftInner], so an
 * accepted card here is the decoder's verdict on fixture text and not on corpus
 * content. The prompt is one fixed synthetic line.
 *
 * Admission runs on the real [#93 lock][DraftAdmission], under a per-test
 * subdirectory of the temporary directory: that is how "contention sends no
 * POST" and "a timeout gives the lease back" are proved, by re-probing the same
 * path once the attempt is over, and by asking for the lock *during* an attempt
 * from the endpoint's own thread.
 *
 * The clock is injectable, which is what makes the deadline cases exact instead
 * of time-dependent. [FakeClock] hands the adapter monotonic readings this
 * suite steps by hand, so a budget can be crossed while validation is running,
 * and a start reading can be placed just under the `Long` ceiling where an
 * absolute deadline would wrap to the far past. Validation runs as the
 * adapter's own cancellable task, so the suite also blocks the decoder in a
 * latch nothing counts down — a stall that only cancellation can end — and
 * interrupts the attempt's thread around it.
 */
class LiveLookupProviderTest {

    @TempDir
    lateinit var temp: Path

    // ── fixture text ─────────────────────────────────────────────────────────

    private val json = DomainJson.mapper

    /**
     * The synthetic nine-field draft #92 accepts for a Russian lookup. The
     * concatenation splits only inside string values, so no segment boundary
     * falls on a quote and the document stays one piece of JSON.
     */
    private val russianDraftInner =
        """{"язык":"русский","выражение":"делать из мухи слона","дословно":"","смысл":"Преувеличивать значение чего-либо.","происхождение":"неизвестно","культурный_код":"","аналоги":{"немецкий":["aus einer""" +
            """ Mücke einen Esel machen"],"английский":["make a mountain out of a molehill"]},"смысловые_узлы":["Гипербола","Преувеличение"],"теги":["Разговор""" +
            """ное","Ирония"]}"""


    /** The model's clean refusal, in the branch #92 routes to UNSUPPORTED_PHRASE. */
    private val unsupportedInner = """{"unsupported":true,"reason":"не устойчивое выражение"}"""

    /**
     * The same draft with a German `язык`, which the request never selected:
     * #92 refuses it — the schema's German branch wants a non-empty `дословно`
     * and a Russian analog, and the source-match rule wants the label the lookup
     * asked for — so all the adapter has to do is map it to INVALID_OUTPUT.
     */
    private val germanDraftInner = russianDraftInner.replace("\"язык\":\"русский\"", "\"язык\":\"немецкий\"")

    private val request = LookupRequest(
        phrase = "  Делать из мухи слона  ",
        sourceLanguage = SourceLanguage.RU,
        targetLanguages = listOf(TargetLanguage.DE, TargetLanguage.EN),
    )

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
     * fixture closes instead of sitting out its own 30-second ceiling.
     *
     * Request header names are matched case-insensitively because
     * `com.sun.net.httpserver` canonicalizes the spelling it received
     * (`Content-Type` arrives as `Content-type`): this suite pins that the
     * client sent each header with its value, not the server's rendering of its
     * name.
     */
    private class LoopbackEndpoint(private val respond: (HttpExchange, CountDownLatch) -> Unit) : AutoCloseable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val released = CountDownLatch(1)

        private val threads = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "draft-loopback").apply { isDaemon = true }
        }

        private val server: HttpServer = HttpServer.create(InetSocketAddress(LOOPBACK_HOST, 0), 0).apply {
            executor = threads
            createContext("/") { exchange -> handle(exchange) }
            start()
        }

        val completionsUri: URI = URI("http://$LOOPBACK_HOST:${server.address.port}/v1/chat/completions")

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

    /** One byte past the 1 MiB response cap, with [marker] in the body's first bytes. */
    private fun oversizedWithMarker(marker: String): ByteArray {
        val head = marker.toByteArray(StandardCharsets.UTF_8)
        val bytes = ByteArray(1_048_577)
        head.copyInto(bytes, endIndex = head.size)
        return bytes
    }

    /**
     * Answers with chunked 2xx headers, runs [afterHead] — which is where a
     * scenario asks something of the attempt still in flight — and then delivers
     * nothing more until the fixture closes, leaving the client holding part of a
     * body it cannot finish.
     */
    private fun stallBody(
        exchange: HttpExchange,
        released: CountDownLatch,
        head: String = "{}",
        afterHead: () -> Unit = {},
    ) {
        exchange.sendResponseHeaders(200, 0L)
        val out = exchange.responseBody
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.flush()
        afterHead()
        released.await(30, TimeUnit.SECONDS)
        runCatching { out.close() }
    }

    // ── the adapter under test ───────────────────────────────────────────────

    private fun lockPath(name: String): Path = temp.resolve("$name-lock").resolve("draft.lock")

    private fun configFor(endpoint: LoopbackEndpoint, prompt: String = TEST_PROMPT): DraftConfig =
        DraftConfig(
            completionsUri = endpoint.completionsUri,
            model = "flash-next",
            prompt = prompt,
            promptVersion = "test-v1",
            apiKey = "test-api-key-123",
        )

    /** The provenance every accepted draft in this suite reports. */
    private val provenance = DraftProvenance("mac-studio", "flash-next", "test-v1")

    private fun adapter(
        endpoint: LoopbackEndpoint,
        name: String,
        prompt: String = TEST_PROMPT,
        nanoTime: () -> Long = { System.nanoTime() },
        timeout: Duration = Duration.ofMinutes(10),
        decodeResponse: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = DraftCardDecoder::decodeResponse,
    ): FlashNextDraftAdapter =
        FlashNextDraftAdapter(
            configFor(endpoint, prompt),
            nanoTime,
            timeout,
            DraftAdmission(lockPath(name)),
            decodeResponse,
        )

    /** True once the endpoint has recorded [count] requests, or this helper gives up. */
    private fun awaitRequests(endpoint: LoopbackEndpoint, count: Int): Boolean {
        repeat(1_000) {
            if (endpoint.requests.size >= count) return true
            Thread.sleep(10)
        }
        return endpoint.requests.size >= count
    }

    /** Proves the attempt gave the owner's lock back. */
    private fun assertLeaseFree(name: String) {
        val acquisition = DraftAdmission(lockPath(name)).tryAcquire()
        assertTrue(
            acquisition is DraftAdmission.Acquisition.Acquired,
            "the attempt must release its lease, got $acquisition",
        )
        (acquisition as DraftAdmission.Acquisition.Acquired).lease.close()
    }

    /**
     * Runs [body] on its own thread, hands that thread to [during] while the
     * attempt is in flight, and reports the outcome with the interrupt flag the
     * calling thread was left with — which is how AC4 is read rather than
     * guessed at, and keeps the test thread itself clean either way.
     */
    private fun onThread(during: (Thread) -> Unit = {}, body: () -> DraftResult): Pair<DraftResult, Boolean> {
        val outcome = AtomicReference<DraftResult?>()
        val flagAfter = AtomicReference(false)
        val worker = Thread {
            outcome.set(body())
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        try {
            during(worker)
        } finally {
            worker.join(60_000)
        }
        assertFalse(worker.isAlive, "the attempt must end on its own thread")
        return checkNotNull(outcome.get()) to flagAfter.get()
    }

    /**
     * A monotonic fake clock: every read advances by [stepNanos], wrapping with the Long
     * range. A reading can land on the caller's thread while the adapter's own decoder task
     * is [advancing] the same clock, so both move one [AtomicLong] with `addAndGet` and
     * neither update can be lost.
     */
    private class FakeClock(startNanos: Long, private val stepNanos: Long = 1_000L) {
        private val next = AtomicLong(startNanos)

        fun read(): Long = next.addAndGet(stepNanos)

        /** Moves the clock forward without a read, the way a slow stage of the attempt would. */
        fun advance(nanos: Long) {
            next.addAndGet(nanos)
        }
    }

    /**
     * A bounded non-streaming envelope in the shape #92 reads: [content]
     * verbatim in `choices[0].message.content` (null omits the field),
     * `finish_reason` [finish], `usage.completion_tokens` spliced from
     * [tokensJson], and the runtime metadata the decoder must ignore — `metrics`
     * and a `reasoning_content` — alongside them.
     */
    private fun envelopeBytes(
        content: String?,
        finish: String = "stop",
        tokensJson: String = "120",
    ): ByteArray {
        val message = StringBuilder("\"role\":\"assistant\"")
        message.append(",\"reasoning_content\":").append(json.writeValueAsString("ignored reasoning"))
        if (content != null) message.append(",\"content\":").append(json.writeValueAsString(content))
        val choice = StringBuilder("\"index\":0,\"message\":{").append(message).append('}')
        choice.append(",\"finish_reason\":").append(json.writeValueAsString(finish))
        return (
            """{"id":"chatcmpl-1","model":"flash-next","metrics":{"latency_ms":42000},""" +
                """"choices":[{$choice}],"usage":{"completion_tokens":$tokensJson,""" +
                """"completion_tokens_details":{"reasoning_tokens":7}}}"""
            ).toByteArray(StandardCharsets.UTF_8)
    }

    // ── AC2, AC5: the one POST, and what it may publish ──────────────────────

    @Test
    @Timeout(60)
    fun `one owner draft sends exactly one authenticated post and publishes only the validated card`() {
        val name = "single-post"
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val config = configFor(endpoint)
            val result = FlashNextDraftAdapter(config, admission = DraftAdmission(lockPath(name))).generate(request)

            // AC2 — at most one authenticated POST: exactly one here, on the
            // endpoint the configuration names, with the bearer key and JSON on
            // both sides, carrying the encoder's own bytes.
            assertEquals(1, endpoint.requests.size, "one attempt sends one POST")
            val recorded = endpoint.requests.single()
            assertEquals("POST", recorded.method)
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals(listOf("Bearer test-api-key-123"), recorded.headers["authorization"])
            assertEquals(listOf("application/json"), recorded.headers["content-type"])
            assertEquals(listOf("application/json"), recorded.headers["accept"])
            assertArrayEquals(
                checkNotNull(DraftRequestEncoder.encode(config, request)),
                recorded.body,
                "the body is the encoder's own bytes, not a re-serialization",
            )

            // AC5 — the only thing published is the validated inner object and
            // the provenance the configuration describes.
            assertTrue(result is DraftResult.Success, "expected a validated draft, got $result")
            val success = result as DraftResult.Success
            assertEquals(provenance, success.provenance, "runtime, model, and prompt version as configured")
            assertEquals(
                json.writeValueAsString(DomainJson.readDocument(russianDraftInner)),
                success.cardJson,
                "the validated inner object alone, compactly",
            )
            for (envelopeField in listOf("finish_reason", "completion_tokens", "reasoning_content", "metrics")) {
                assertFalse(envelopeField in success.cardJson, "$envelopeField is envelope text, not card content")
            }
            assertLeaseFree(name)
        }
    }

    // ── statuses and redirects ───────────────────────────────────────────────

    @Test
    @Timeout(120)
    fun `a redirect is unavailable and never becomes a second post`() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            LoopbackEndpoint { exchange, _ ->
                exchange.responseHeaders.add("Location", "/elsewhere")
                respond(exchange, status, "moved-on")
            }.use { endpoint ->
                assertEquals(
                    DraftResult.Failed(DraftFailureCode.UNAVAILABLE),
                    adapter(endpoint, "redirect-$status").generate(request),
                    "status $status is a redirect, not a draft",
                )
                assertEquals(1, endpoint.requests.size, "status $status must not be followed by another POST")
                assertEquals("/v1/chat/completions", endpoint.requests.single().path, "only the completions target was asked")
            }
        }
    }

    @Test
    @Timeout(120)
    fun `429 is rate limited every other refusal is unavailable and no body is kept`() {
        val cases = listOf(
            400 to DraftFailureCode.UNAVAILABLE,
            401 to DraftFailureCode.UNAVAILABLE,
            403 to DraftFailureCode.UNAVAILABLE,
            404 to DraftFailureCode.UNAVAILABLE,
            429 to DraftFailureCode.RATE_LIMITED,
            500 to DraftFailureCode.UNAVAILABLE,
            502 to DraftFailureCode.UNAVAILABLE,
            503 to DraftFailureCode.UNAVAILABLE,
        )
        for ((status, code) in cases) {
            val marker = "refused-body-for-$status"
            LoopbackEndpoint { exchange, _ -> respond(exchange, status, marker) }.use { endpoint ->
                val result = adapter(endpoint, "status-$status").generate(request)
                assertEquals(DraftResult.Failed(code), result, "status $status means $code after one POST")
                assertEquals(1, endpoint.requests.size, "status $status is answered after one POST")
                assertFalse(
                    marker in result.toString(),
                    "status $status must not carry its response body into the outcome ($result)",
                )
                assertLeaseFree("status-$status")
            }
        }
    }

    @Test
    @Timeout(60)
    fun `an endpoint that refuses the connection is unavailable rather than a code of its own`() {
        val socket = ServerSocket().apply { bind(InetSocketAddress(LOOPBACK_HOST, 0)) }
        val port = socket.localPort
        socket.close()
        val config = DraftConfig(
            completionsUri = URI("http://$LOOPBACK_HOST:$port/v1/chat/completions"),
            model = "flash-next",
            prompt = TEST_PROMPT,
            promptVersion = "test-v1",
            apiKey = "test-api-key-123",
        )
        val result = FlashNextDraftAdapter(config, admission = DraftAdmission(lockPath("refused"))).generate(request)
        assertEquals(DraftResult.Failed(DraftFailureCode.UNAVAILABLE), result, "nothing answered on that port")
        assertLeaseFree("refused")
    }

    // ── the caps ─────────────────────────────────────────────────────────────

    @Test
    @Timeout(120)
    fun `the response cap is one mebibyte and a larger body is response too large`() {
        // What the bounded subscriber hands the decoder, and what it never hands it.
        var seenSize = -1
        var seenLanguage: DraftLanguage? = null
        var seenCap = -1
        val stubDecode: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = { bytes, language, cap ->
            seenSize = bytes.size
            seenLanguage = language
            seenCap = cap
            DraftDecodeResult.Card("""{"stub":true}""")
        }

        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, ByteArray(1_048_576)) }.use { endpoint ->
            val result = adapter(endpoint, "cap-exact", decodeResponse = stubDecode).generate(request)
            assertTrue(result is DraftResult.Success, "exactly 1,048,576 bytes is within the cap, got $result")
            assertEquals(1, endpoint.requests.size, "the whole body arrives in one exchange")
            assertEquals(1_048_576, seenSize, "a body within the cap reaches the decoder whole")
            assertEquals(DraftLanguage.RUSSIAN, seenLanguage, "a Russian lookup is decoded for Russian")
            assertEquals(16_000, seenCap, "the D1 completion-token cap is what the decoder is told")
        }

        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, ByteArray(1_048_577)) }.use { endpoint ->
            seenSize = -1
            val result = adapter(endpoint, "cap-over", decodeResponse = stubDecode).generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.RESPONSE_TOO_LARGE), result, "one byte past the cap")
            assertEquals(1, endpoint.requests.size, "an oversized response is not retried")
            assertEquals(-1, seenSize, "an oversized body is never handed to the decoder")
            assertLeaseFree("cap-over")
        }
    }

    @Test
    @Timeout(60)
    fun `a request body past 65,536 bytes is refused with no post and no lease held`() {
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            // AC1 — a prompt of 65,537 UTF-8 bytes cannot fit the 65,536-byte body.
            val hugePrompt = "€".repeat(21_845) + "а"
            assertEquals(65_537, hugePrompt.toByteArray(StandardCharsets.UTF_8).size)
            val result = adapter(endpoint, "request-too-large", prompt = hugePrompt).generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.REQUEST_TOO_LARGE), result)
            assertEquals(0, endpoint.requests.size, "an unencodable request never connects")
            assertLeaseFree("request-too-large")
        }
    }

    // ── AC1: nothing sendable happened ───────────────────────────────────────

    @Test
    @Timeout(60)
    fun `invalid input is refused before admission with no lock and no post`() {
        val invalid = listOf(
            request.copy(phrase = ""),
            request.copy(phrase = "   "),
            request.copy(phrase = "х".repeat(161)),
            request.copy(phrase = "делать\u0007слона"),
            request.copy(targetLanguages = listOf(TargetLanguage.DE)),
            request.copy(targetLanguages = listOf(TargetLanguage.EN, TargetLanguage.DE)),
            request.copy(targetLanguages = emptyList()),
        )
        val container = temp.resolve("invalid-input-lock")
        val admission = DraftAdmission(container.resolve("draft.lock"))
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            for (bad in invalid) {
                val result = FlashNextDraftAdapter(configFor(endpoint), admission = admission).generate(bad)
                assertEquals(DraftResult.Failed(DraftFailureCode.INVALID_INPUT), result, "$bad is not a valid lookup")
            }
            assertEquals(0, endpoint.requests.size, "an invalid request never connects")
            assertFalse(Files.exists(container), "an invalid request never reaches admission, so no lock exists")
        }
    }

    @Test
    @Timeout(60)
    fun `contention is busy and an unusable lock path is unavailable, neither with a post`() {
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val name = "busy"
            val held = DraftAdmission(lockPath(name)).tryAcquire()
            assertTrue(held is DraftAdmission.Acquisition.Acquired, "the fixture must hold the lease first, got $held")
            try {
                val config = configFor(endpoint)
                val result = FlashNextDraftAdapter(config, admission = DraftAdmission(lockPath(name))).generate(request)
                assertEquals(DraftResult.Failed(DraftFailureCode.BUSY), result, "one owner draft at a time")
                assertEquals(0, endpoint.requests.size, "a refused attempt never connects")

                // A parentless lock path is refused before any filesystem access,
                // and the adapter reports that as unavailability rather than as
                // contention: the two codes stay distinct.
                assertEquals(
                    DraftResult.Failed(DraftFailureCode.UNAVAILABLE),
                    FlashNextDraftAdapter(config, admission = DraftAdmission(Paths.get("draft.lock"))).generate(request),
                    "an unusable lock path is unavailable, not busy",
                )
                assertEquals(0, endpoint.requests.size, "an unusable lock path never connects either")
            } finally {
                (held as DraftAdmission.Acquisition.Acquired).lease.close()
            }
        }
    }

    // ── the gate before the send ─────────────────────────────────────────────

    @Test
    @Timeout(60)
    fun `a budget already spent at the gate sends no post`() {
        val name = "spent-before-send"
        val budget = Duration.ofMinutes(10)
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            // The start reading is the attempt's first act after admission, and
            // this clock steps a whole budget with every reading, so the next
            // reading — the one the gate before sendAsync takes — finds the
            // budget spent, and the attempt ends before the transport is asked
            // for anything.
            val clock = FakeClock(startNanos = 1_000_000L, stepNanos = budget.toNanos() + 1L)
            val result = adapter(endpoint, name, nanoTime = { clock.read() }, timeout = budget).generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.TIMEOUT), result, "a budget spent before the send")
            assertEquals(0, endpoint.requests.size, "a spent budget never hands an exchange to the transport")
            assertLeaseFree(name)
        }
    }

    @Test
    @Timeout(60)
    fun `a caller interrupted before the gate never posts and keeps its flag`() {
        val name = "interrupted-before-send"
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            // The adapter's first clock reading is its first act after admission
            // succeeded; interrupting there puts a flag on the caller while the
            // body is encoded, which is exactly the window that used to open
            // straight onto sendAsync. Admission's own check has already passed,
            // so only the gate stands between this flag and the model.
            val (result, flagAfter) = onThread {
                var firstReading = true
                val clock: () -> Long = {
                    if (firstReading) {
                        firstReading = false
                        Thread.currentThread().interrupt()
                    }
                    System.nanoTime()
                }
                adapter(endpoint, name, nanoTime = clock).generate(request)
            }
            assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), result, "the gate sees the caller's interrupt")
            assertTrue(flagAfter, "and the flag stays set on the caller")
            assertEquals(0, endpoint.requests.size, "an interrupted caller never hands an exchange to the transport")
            assertLeaseFree(name)
        }
    }

    // ── AC3: the budget, and the lease it gives back ─────────────────────────

    @Test
    @Timeout(120)
    fun `a stalled body is a timeout that held the lease and gives it back`() {
        val name = "stalled"
        val contention = AtomicReference<DraftAdmission.Acquisition?>()
        LoopbackEndpoint { exchange, released ->
            stallBody(exchange, released, afterHead = { contention.set(DraftAdmission(lockPath(name)).tryAcquire()) })
        }.use { endpoint ->
            val result = adapter(endpoint, name, timeout = Duration.ofSeconds(2)).generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.TIMEOUT), result, "a body that never finishes")
            assertEquals(1, endpoint.requests.size, "a stalled attempt still sent only its one POST")
            assertEquals(
                DraftAdmission.Acquisition.Busy,
                contention.get(),
                "the lease covers the transport, not just the encoding",
            )
            assertLeaseFree(name)
        }
    }

    @Test
    @Timeout(120)
    fun `validation that crosses 600000000000 elapsed nanoseconds is a timeout that gives the lease back`() {
        val name = "late-decode"
        val budget = Duration.ofMinutes(10)
        assertEquals(600_000_000_000L, budget.toNanos(), "the D1 deadline is the ticket's 600,000,000,000 ns")
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val clock = FakeClock(startNanos = 1_000_000L)
            var validated = 0
            val result = adapter(
                endpoint,
                name,
                nanoTime = { clock.read() },
                timeout = budget,
                decodeResponse = { _, _, _ ->
                    validated++
                    clock.advance(600_000_000_000L)
                    DraftDecodeResult.Card("""{"stub":true}""")
                },
            ).generate(request)
            assertEquals(1, validated, "the budget is applied to validation, not skipped before it")
            assertEquals(DraftResult.Failed(DraftFailureCode.TIMEOUT), result, "a draft that lands after the budget")
            assertEquals(1, endpoint.requests.size, "the timeout does not resend")
            assertLeaseFree(name)
        }
    }

    @Test
    @Timeout(120)
    fun `a decoder that blocks past the budget is cancelled and ends as a timeout that gives the lease back`() {
        val name = "decoder-stall-timeout"
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decoderInterrupted = CountDownLatch(1)
        val blockingDecode: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = { _, _, _ ->
            started.countDown()
            try {
                release.await()
            } catch (interrupted: InterruptedException) {
                decoderInterrupted.countDown()
                throw interrupted
            }
            DraftDecodeResult.Card("""{"marker":"released-too-late"}""")
        }
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            try {
                val result = adapter(endpoint, name, timeout = Duration.ofSeconds(2), decodeResponse = blockingDecode).generate(request)
                assertEquals(DraftResult.Failed(DraftFailureCode.TIMEOUT), result, "a validation that outlasts the budget")
                assertTrue(started.await(30, TimeUnit.SECONDS), "the budget is applied to validation, not only to receipt")
                assertEquals(1, endpoint.requests.size, "a stalled validation does not resend")
                assertTrue(decoderInterrupted.await(30, TimeUnit.SECONDS), "cancellation interrupts the stalled decoder")
                assertLeaseFree(name)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    @Timeout(120)
    fun `a budget that closes after decoder submission is a timeout at the pre-wait reading and gives the lease back`() {
        val name = "spent-after-submit"
        val budget = Duration.ofMinutes(10)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decoderInterrupted = CountDownLatch(1)
        val blockingDecode: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = { _, _, _ ->
            started.countDown()
            try {
                release.await()
            } catch (interrupted: InterruptedException) {
                decoderInterrupted.countDown()
                throw interrupted
            }
            DraftDecodeResult.Card("""{"marker":"released-too-late"}""")
        }
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            try {
                // A deterministic fake clock, 175,000,000,000 ns per reading,
                // against the 600,000,000,000 ns budget. The reading before the
                // decoder is handed off is 525,000,000,000 ns spent — still
                // 75,000,000,000 ns short, so the decoder is submitted. The very
                // next reading, the one decodeVerdict takes immediately before it
                // would wait on the task, is 700,000,000,000 ns: 100,000,000,000
                // ns past the budget. The recheck inside the cancellation cleanup
                // reports TIMEOUT without ever starting the wait, and its finally
                // cancels a decoder that already began.
                val clock = FakeClock(startNanos = 1_000_000L, stepNanos = 175_000_000_000L)
                val result = adapter(
                    endpoint,
                    name,
                    nanoTime = { clock.read() },
                    timeout = budget,
                    decodeResponse = blockingDecode,
                ).generate(request)
                assertEquals(
                    DraftResult.Failed(DraftFailureCode.TIMEOUT),
                    result,
                    "a budget that closed during the decoder hand-off is a timeout",
                )
                assertEquals(1, endpoint.requests.size, "the pre-wait timeout does not resend")
                // Cancellation must reach any decoder that got running: whichever
                // side of the hand-off the cancel lands on, none is left blocked.
                // A decoder that reached the wait was interrupted by the cleanup;
                // one cancelled before it ran is already gone and never reports.
                if (started.await(30, TimeUnit.SECONDS)) {
                    assertTrue(
                        decoderInterrupted.await(30, TimeUnit.SECONDS),
                        "cancellation interrupts a decoder that was already running",
                    )
                }
                assertLeaseFree(name)
            } finally {
                release.countDown()
            }
        }
    }

    // ── AC4: interruption ────────────────────────────────────────────────────

    @Test
    @Timeout(120)
    fun `an interrupted attempt reports interrupted with the callers flag restored`() {
        val name = "interrupted"
        LoopbackEndpoint { exchange, released -> stallBody(exchange, released) }.use { endpoint ->
            val (result, flagAfter) = onThread(
                body = { adapter(endpoint, name, timeout = Duration.ofSeconds(30)).generate(request) },
                during = { worker ->
                    assertTrue(awaitRequests(endpoint, 1), "the endpoint must see the POST before the caller is interrupted")
                    worker.interrupt()
                },
            )
            assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), result, "the caller stopped the attempt")
            assertTrue(flagAfter, "the interrupt flag the wait consumed must be back on the caller")
            assertEquals(1, endpoint.requests.size, "an interrupted attempt sent its one POST and no more")
            assertLeaseFree(name)
        }

        // An already-interrupted caller is refused at admission, which is where
        // interruption is caught, and never reaches the endpoint at all.
        val beforeAdmission = "interrupted-at-admission"
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val (refused, flagStillSet) = onThread {
                val adapter = adapter(endpoint, beforeAdmission)
                Thread.currentThread().interrupt()
                adapter.generate(request)
            }
            assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), refused, "admission reports interruption")
            assertTrue(flagStillSet, "admission leaves the caller's flag set")
            assertEquals(0, endpoint.requests.size, "an interrupted caller never connects")
            assertFalse(Files.exists(lockPath(beforeAdmission).parent), "a refused admission leaves no lock behind")
        }
    }

    @Test
    @Timeout(120)
    fun `a card that lands after an interruption or after the budget is never published`() {
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val tooLate = "stub-card-that-arrived-too-late"
            val budget = Duration.ofMinutes(10)

            // Interruption during validation: whatever the decoder handed back is
            // discarded and the caller keeps its flag. Validation runs on its own
            // cancellable task, so the interrupt lands on the attempt's own
            // thread, the way any other stop of the caller would.
            val (interrupted, flagAfter) = onThread {
                val caller = Thread.currentThread()
                adapter(endpoint, "interrupted-during-decode", decodeResponse = { _, _, _ ->
                    caller.interrupt()
                    DraftDecodeResult.Card("""{"marker":"$tooLate"}""")
                }).generate(request)
            }
            assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), interrupted, "the recheck sees the interruption")
            assertTrue(flagAfter, "and the flag is still the caller's on return")
            assertFalse(tooLate in interrupted.toString(), "a discarded card leaves nothing behind ($interrupted)")

            // Set both conditions on the caller before it can settle the outcome.
            val (interruptedAndExpired, flagAfterExpiry) = onThread {
                val clock = FakeClock(startNanos = 1_000_000L)
                var clockReads = 0
                adapter(
                    endpoint,
                    "interrupted-and-expired",
                    nanoTime = {
                        // After start, send gate, response wait, and decoder submission gate.
                        if (++clockReads == 5) {
                            Thread.currentThread().interrupt()
                            clock.advance(budget.toNanos() + 1)
                        }
                        clock.read()
                    },
                    timeout = budget,
                    decodeResponse = { _, _, _ ->
                        DraftDecodeResult.Card("""{"marker":"$tooLate"}""")
                    },
                ).generate(request)
            }
            assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), interruptedAndExpired, "interruption outranks expiry")
            assertTrue(flagAfterExpiry, "and the flag survives that too")

            // Expiry during validation, with no interruption, is the timeout.
            val spent = FakeClock(startNanos = 1_000_000L)
            val expired = adapter(
                endpoint,
                "expired-during-decode",
                nanoTime = { spent.read() },
                timeout = budget,
                decodeResponse = { _, _, _ ->
                    spent.advance(budget.toNanos() + 1)
                    DraftDecodeResult.Card("""{"marker":"$tooLate"}""")
                },
            ).generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.TIMEOUT), expired, "validation ran past the budget")
            assertFalse(tooLate in expired.toString(), "a discarded card leaves nothing in the outcome")
        }
    }

    @Test
    @Timeout(120)
    fun `a caller interrupted during a stalled decoder cancels it and reports interrupted`() {
        val name = "decoder-stall-interrupt"
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decoderInterrupted = CountDownLatch(1)
        val blockingDecode: (ByteArray, DraftLanguage, Int) -> DraftDecodeResult = { _, _, _ ->
            started.countDown()
            try {
                release.await()
            } catch (interrupted: InterruptedException) {
                decoderInterrupted.countDown()
                throw interrupted
            }
            DraftDecodeResult.Card("""{"marker":"released-too-late"}""")
        }
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            try {
                val (result, flagAfter) = onThread(
                    during = { worker ->
                        assertTrue(awaitRequests(endpoint, 1), "the endpoint must see the POST before the caller is interrupted")
                        assertTrue(started.await(30, TimeUnit.SECONDS), "validation must be running when the caller interrupts")
                        worker.interrupt()
                    },
                    body = { adapter(endpoint, name, decodeResponse = blockingDecode).generate(request) },
                )
                assertEquals(DraftResult.Failed(DraftFailureCode.INTERRUPTED), result, "the caller stopped a stalled validation")
                assertTrue(flagAfter, "the interrupt the wait consumed is back on the caller")
                assertEquals(1, endpoint.requests.size, "the interrupted attempt sent its one POST and no more")
                assertTrue(decoderInterrupted.await(30, TimeUnit.SECONDS), "cancellation interrupts the stalled decoder")
                assertLeaseFree(name)
            } finally {
                release.countDown()
            }
        }
    }

    // ── the signed clock ─────────────────────────────────────────────────────

    @Test
    @Timeout(60)
    fun `a signed clock wrap inside the budget is not an expiry`() {
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            // A start reading just under the Long ceiling: `now >= start + budget`
            // would compare a huge positive reading against a deadline that wrapped
            // far into the past and call a brand-new budget spent. A subtraction sees
            // the same few thousand nanoseconds on both sides of the wrap.
            val clock = FakeClock(startNanos = Long.MAX_VALUE - 2_500L)
            val readings = mutableListOf<Long>()
            val result = adapter(
                endpoint,
                "clock-wrap",
                nanoTime = { clock.read().also { readings.add(it) } },
            ).generate(request)
            assertTrue(readings.first() > 0L, "the attempt starts before the signed wrap")
            assertTrue(readings.any { it < 0L }, "the clock wraps during the attempt")
            assertTrue(result is DraftResult.Success, "the attempt succeeds across the signed wrap, got $result")
            assertEquals(provenance, (result as DraftResult.Success).provenance)
            assertEquals(1, endpoint.requests.size, "and still only one POST")
            assertLeaseFree("clock-wrap")
        }
    }

    // ── reacquisition ────────────────────────────────────────────────────────

    @Test
    @Timeout(60)
    fun `a re-request gets the lock back and sends its own post`() {
        val name = "reacquire"
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val first = adapter(endpoint, name).generate(request)
            val second = adapter(endpoint, name).generate(request)
            assertTrue(first is DraftResult.Success, "the first attempt, got $first")
            assertTrue(second is DraftResult.Success, "a re-request after a released lease gets in, got $second")
            assertEquals(2, endpoint.requests.size, "a re-request is a new attempt with its own POST")

            // The same persistent private lock served both attempts and stayed
            // what #93 makes it: this account's own private, never-written file.
            val lockFile = lockPath(name)
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile.parent)))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile)))
            assertEquals(0L, Files.size(lockFile), "the lock file is only a lock handle")
        }
    }

    // ── decoder verdicts and redaction ───────────────────────────────────────

    @Test
    @Timeout(120)
    fun `each decoder verdict maps to its own code and keeps its text out`() {
        val cases = listOf(
            envelopeBytes(russianDraftInner, finish = "length") to DraftFailureCode.OUTPUT_LIMIT,
            envelopeBytes(russianDraftInner, tokensJson = "16000") to DraftFailureCode.OUTPUT_LIMIT,
            envelopeBytes(unsupportedInner) to DraftFailureCode.UNSUPPORTED_PHRASE,
            envelopeBytes("""{"unsupported":true,"reason":""}""") to DraftFailureCode.INVALID_OUTPUT,
            envelopeBytes("это не JSON") to DraftFailureCode.INVALID_OUTPUT,
            envelopeBytes(null) to DraftFailureCode.INVALID_OUTPUT,
            envelopeBytes(germanDraftInner) to DraftFailureCode.INVALID_OUTPUT,
            ByteArray(0) to DraftFailureCode.INVALID_OUTPUT,
        )
        for ((index, pair) in cases.withIndex()) {
            val (body, code) = pair
            LoopbackEndpoint { exchange, _ -> respond(exchange, 200, body) }.use { endpoint ->
                val name = "verdict-$index"
                val result = adapter(endpoint, name).generate(request)
                assertEquals(DraftResult.Failed(code), result, "this response means $code")
                assertEquals(1, endpoint.requests.size, "$code is decided after one POST")
                assertLeaseFree(name)
            }
        }

        // The unsupported verdict's reason is validated and then dropped: it is
        // the model's text about the owner's input, and nothing downstream needs it.
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(unsupportedInner)) }.use { endpoint ->
            val result = adapter(endpoint, "unsupported-reason").generate(request)
            assertEquals(DraftResult.Failed(DraftFailureCode.UNSUPPORTED_PHRASE), result)
            assertFalse("устойчивое" in result.toString(), "the refusal reason stays out ($result)")
        }
    }

    @Test
    @Timeout(120)
    fun `nothing outside the card and its provenance carries the endpoint the key the prompt or the output`() {
        val output = "секретный-вывод-модели"
        val secrets = listOf(output, "test-api-key-123", TEST_PROMPT, LOOPBACK_HOST)

        val failures = listOf(
            // A 429 and a 503 whose bodies carry the model's text.
            Triple(LoopbackEndpoint { exchange, _ -> respond(exchange, 429, output) }, "redact-429", DraftFailureCode.RATE_LIMITED),
            Triple(LoopbackEndpoint { exchange, _ -> respond(exchange, 503, output) }, "redact-503", DraftFailureCode.UNAVAILABLE),
            // One byte past the response cap, with the marker in its first bytes.
            Triple(
                LoopbackEndpoint { exchange, _ -> respond(exchange, 200, oversizedWithMarker(output)) },
                "redact-toolarge",
                DraftFailureCode.RESPONSE_TOO_LARGE,
            ),
            // A 2xx the decoder refuses, whose text is the model's answer.
            Triple(
                LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(output)) },
                "redact-invalid",
                DraftFailureCode.INVALID_OUTPUT,
            ),
            // A validation that ran past the budget and produced this very card.
            Triple(
                LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) },
                "redact-timeout",
                DraftFailureCode.TIMEOUT,
            ),
        )
        for ((endpoint, name, code) in failures) {
            endpoint.use {
                val result = if (name == "redact-timeout") {
                    val clock = FakeClock(startNanos = 1_000_000L)
                    adapter(
                        it,
                        name,
                        nanoTime = { clock.read() },
                        decodeResponse = { _, _, _ ->
                            clock.advance(Duration.ofMinutes(10).toNanos() + 1)
                            DraftDecodeResult.Card("""{"marker":"$output"}""")
                        },
                    ).generate(request)
                } else {
                    adapter(it, name).generate(request)
                }
                assertEquals(DraftResult.Failed(code), result, "$name ends as $code")
                for (secret in secrets) {
                    assertFalse(secret in result.toString(), "$secret leaked into $result")
                }
            }
        }

        // The accepted card is the one place the model's text may appear: the
        // result's own string form names the verdict and nothing else, and the
        // provenance reports the run rather than the endpoint, the key, or the prompt.
        LoopbackEndpoint { exchange, _ -> respond(exchange, 200, envelopeBytes(russianDraftInner)) }.use { endpoint ->
            val result = adapter(endpoint, "redact-success").generate(request)
            assertTrue(result is DraftResult.Success, "expected a draft, got $result")
            val success = result as DraftResult.Success
            assertEquals("Success", success.toString(), "the card stays out of the result's string form")
            assertEquals(
                "DraftProvenance(runtime=mac-studio, model=flash-next, promptVersion=test-v1)",
                success.provenance.toString(),
                "provenance reports the run, never the endpoint, the key, or the prompt",
            )
            assertFalse(TEST_PROMPT in success.toString(), "the prompt stays out")
            assertFalse("test-api-key-123" in success.toString(), "the key stays out")
            assertFalse(LOOPBACK_HOST in success.toString(), "the endpoint stays out")
            assertTrue("делать из мухи слона" in success.cardJson, "and the card itself is still reachable through cardJson")
        }
    }

    private companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val TEST_PROMPT = "Synthetic test prompt."
    }
}
