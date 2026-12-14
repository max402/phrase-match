package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * T-018's pinned suite for the draft configuration and the request encoder.
 * Everything runs without network, database, or Docker: the only I/O is the
 * packaged synthetic test prompt `draft/public-test-prompt.txt` and the
 * throwaway prompt files under [tempDir]. The prompt used throughout is
 * synthetic — no corpus text appears in this file or its resources.
 *
 * The suite proves the four acceptance criteria: invalid settings fail with
 * the fixed cause-free exception before any transport exists (AC1), the
 * encoded body is the exact D1 two-message document (AC2), the prompt and
 * body limits are UTF-8 byte limits measured at 65,537 and 65,536
 * (AC3), and no string representation carries a configuration value or the
 * encoded payload (AC4).
 */
class DraftRequestEncoderTest {

    @TempDir
    lateinit var tempDir: Path

    private val mapper = DomainJson.mapper

    /** The fixed suffix, pinned here independently of the encoder's constant. */
    private val suffix =
        "Если выражение не поддерживается, верни только JSON-объект " +
            "{\"unsupported\":true,\"reason\":\"<краткая причина по-русски>\"}. " +
            "Не добавляй других полей или текста."

    // ── fixtures ────────────────────────────────────────────────────────────

    private fun resourcePromptText(): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(TEST_PROMPT_RESOURCE)) {
            "$TEST_PROMPT_RESOURCE is not on the test classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun writePrompt(bytes: ByteArray, name: String = "prompt.txt"): String {
        val file = tempDir.resolve(name)
        Files.write(file, bytes)
        return file.toString()
    }

    /** A complete, valid environment; each test breaks exactly one setting. */
    private fun validEnv(): MutableMap<String, String> = mutableMapOf(
        "PHRASEMATCH_DRAFT_BASE_URL" to "http://127.0.0.1:18080/v1/",
        "PHRASEMATCH_DRAFT_MODEL" to "flash-next",
        "PHRASEMATCH_DRAFT_PROMPT_FILE" to writePrompt(resourcePromptText().toByteArray(Charsets.UTF_8)),
        "PHRASEMATCH_DRAFT_PROMPT_VERSION" to "test-v1",
        "PHRASEMATCH_DRAFT_API_KEY" to "test-api-key-123",
    )

    private fun config(prompt: String = "Synthetic test prompt.") = DraftConfig(
        completionsUri = URI("http://127.0.0.1:18080/v1/chat/completions"),
        model = "flash-next",
        prompt = prompt,
        promptVersion = "test-v1",
        apiKey = "test-api-key-123",
    )

    private val request = LookupRequest(
        phrase = "  Делать из мухи слона  ",
        sourceLanguage = SourceLanguage.RU,
        targetLanguages = listOf(TargetLanguage.DE, TargetLanguage.EN),
    )

    /** Runs [environment] through the producer and pins the failure's shape. */
    private fun assertInvalid(environment: Map<String, String>): DraftConfigurationException {
        val failure = assertThrows(DraftConfigurationException::class.java) {
            DraftConfig.fromEnvironment(environment)
        }
        assertEquals("Invalid draft configuration.", failure.message)
        assertNull(failure.cause, "the cause must not carry the offending value out")
        assertTrue(failure.suppressed.isEmpty())
        return failure
    }

    // ── AC1: missing or invalid settings ────────────────────────────────────

    @Test
    fun `a valid environment produces the validated configuration`() {
        val config = DraftConfig.fromEnvironment(validEnv())
        assertEquals(URI("http://127.0.0.1:18080/v1/chat/completions"), config.completionsUri)
        assertEquals("flash-next", config.model)
        assertEquals("test-v1", config.promptVersion)
        assertEquals("test-api-key-123", config.apiKey)
        assertEquals(resourcePromptText(), config.prompt)
    }

    @Test
    fun `every missing or blank setting throws the fixed exception`() {
        assertInvalid(emptyMap())
        for (name in validEnv().keys) {
            val missing = validEnv().apply { remove(name) }
            assertInvalid(missing)
            for (blank in listOf("", " ", "\t\n")) {
                assertInvalid(validEnv().apply { this[name] = blank })
            }
        }
    }

    @Test
    fun `an api key with whitespace or control characters is rejected`() {
        for (key in listOf("test key", "test\tkey", "test\nkey", "test\u2003key", "key\u0007", "key\u007F", "key\u0000")) {
            assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_API_KEY"] = key })
        }
        // A key of punctuation and letters is exactly what the rule allows.
        val config = DraftConfig.fromEnvironment(
            validEnv().apply { this["PHRASEMATCH_DRAFT_API_KEY"] = "sk-测试_key.2-~!@#%^&*=+|" },
        )
        assertEquals("sk-测试_key.2-~!@#%^&*=+|", config.apiKey)
    }

    @Test
    fun `the base url must be an absolute http s url with host and explicit port`() {
        for (base in listOf(
            "ftp://127.0.0.1:18080/v1",
            "/v1",
            "127.0.0.1:18080/v1",
            "http://127.0.0.1/v1",
            "http://127.0.0.1:70000/v1",
            "http://127.0.0.1:0/v1",
            "https://127.0.0.1:0/v1",
            "http:///v1",
        )) {
            assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = base })
        }
        assertEquals(
            URI("https://127.0.0.1:18443/v1/chat/completions"),
            DraftConfig.fromEnvironment(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = "https://127.0.0.1:18443/v1" }).completionsUri,
        )
        assertEquals(
            URI("http://[::1]:18080/v1/chat/completions"),
            DraftConfig.fromEnvironment(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = "http://[::1]:18080/v1" }).completionsUri,
        )
    }

    @Test
    fun `the scheme comparison is case-insensitive and the raw URL text survives`() {
        // URI scheme names are case-insensitive; java.net.URI keeps the case
        // as written, and the result is built from the original text so the
        // scheme and path reach the endpoint exactly as configured.
        assertEquals(
            URI("HTTPS://127.0.0.1:18443/v1/chat/completions"),
            DraftConfig.fromEnvironment(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = "HTTPS://127.0.0.1:18443/v1/" }).completionsUri,
        )
        assertEquals(
            URI("HtTp://127.0.0.1:18080/v1/chat/completions"),
            DraftConfig.fromEnvironment(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = "HtTp://127.0.0.1:18080/v1" }).completionsUri,
        )
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = "HTTPSx://127.0.0.1:18443/v1" })
    }

    @Test
    fun `the base url carries no credentials, query, or fragment`() {
        for (base in listOf(
            "http://user@127.0.0.1:18080/v1",
            "http://user:pw@127.0.0.1:18080/v1",
            "http://127.0.0.1:18080/v1?debug=1",
            "http://127.0.0.1:18080/v1#frag",
            "http://127.0.0.1:18080/v1#",
        )) {
            assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = base })
        }
    }

    @Test
    fun `the completions uri keeps the raw path and appends after stripping trailing slashes`() {
        fun completionsFor(baseUrl: String): String =
            DraftConfig.fromEnvironment(validEnv().apply { this["PHRASEMATCH_DRAFT_BASE_URL"] = baseUrl })
                .completionsUri.toString()

        // The ticket's example, and the same result from extra trailing slashes.
        assertEquals("http://127.0.0.1:18080/v1/chat/completions", completionsFor("http://127.0.0.1:18080/v1/"))
        assertEquals("http://127.0.0.1:18080/v1/chat/completions", completionsFor("http://127.0.0.1:18080/v1///"))
        // No path at all still lands on the endpoint.
        assertEquals("http://127.0.0.1:18080/chat/completions", completionsFor("http://127.0.0.1:18080"))
        // The raw path survives verbatim: case is not folded and the escape
        // is not re-encoded by a URI round trip.
        assertEquals(
            "http://127.0.0.1:18080/api/V1%2Fv2/chat/completions",
            completionsFor("http://127.0.0.1:18080/api/V1%2Fv2/"),
        )
    }

    // ── the external prompt ─────────────────────────────────────────────────

    @Test
    fun `a prompt that is not strict utf-8 is rejected`() {
        for (bytes in listOf(
            byteArrayOf(0xFF.toByte()),
            byteArrayOf('A'.code.toByte(), 0xC3.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()),
            "а".toByteArray(Charsets.UTF_8) + byteArrayOf(0xD0.toByte()),
        )) {
            assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(bytes) })
        }
    }

    @Test
    fun `a blank prompt is rejected`() {
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt("  \n\t \n".toByteArray(Charsets.UTF_8)) })
    }

    @Test
    fun `a relative or missing prompt path is rejected`() {
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = "prompt.txt" })
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = tempDir.resolve("absent.txt").toString() })
    }

    @Test
    fun `a nonregular prompt file is rejected before it is opened`() {
        // A directory is never a prompt.
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = tempDir.toString() })
        // A device such as /dev/zero supplies unlimited NUL bytes at a
        // reported size of zero: without a regularity check it would read to
        // the cap and pass every content check (AC1).
        val zero = File("/dev/zero")
        assumeTrue(zero.exists(), "/dev/zero is not present on this platform")
        assertInvalid(validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = zero.toString() })
    }

    @Test
    fun `the prompt limit is 65,537 utf-8 bytes and bytes are preserved`() {
        // 21,845 euro signs (3 bytes each) plus one Cyrillic letter (2 bytes)
        // is exactly 65,537 bytes — accepted, and every byte survives as text.
        val exactLimit = "€".repeat(21_845) + "а"
        assertEquals(65_537, exactLimit.toByteArray(Charsets.UTF_8).size)
        val config = DraftConfig.fromEnvironment(
            validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(exactLimit.toByteArray(Charsets.UTF_8)) },
        )
        assertEquals(exactLimit, config.prompt)

        // One byte past the limit — exactLimit plus a single ASCII character —
        // is a configuration failure, not a trim.
        val oneOver = (exactLimit + "x").toByteArray(Charsets.UTF_8)
        assertEquals(65_538, oneOver.size)
        assertInvalid(
            validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(oneOver) },
        )

        // A multibyte code point split across the 65,537 boundary is malformed
        // UTF-8, so it fails on the bytes rather than on the limit. The text
        // prefix is encoded to bytes before the raw lead byte is appended —
        // concatenating the array onto the String would append its
        // representation instead — and the fixture is exactly 65,537 bytes:
        // 65,536 valid bytes and one dangling 0xD0 at the boundary itself.
        val splitFixture = ("€".repeat(21_845) + "A").toByteArray(Charsets.UTF_8) + byteArrayOf(0xD0.toByte())
        assertEquals(65_537, splitFixture.size)
        assertInvalid(
            validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(splitFixture) },
        )

        // 65,536 bytes of well-formed multibyte text is within the limit.
        val withinLimit = "€".repeat(21_844) + "аа"
        assertEquals(65_536, withinLimit.toByteArray(Charsets.UTF_8).size)
        val accepted = DraftConfig.fromEnvironment(
            validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(withinLimit.toByteArray(Charsets.UTF_8)) },
        )
        assertEquals(withinLimit, accepted.prompt)

        // A file far past the limit is refused on its size even though the
        // read itself stopped at byte 65,537.
        assertInvalid(
            validEnv().apply { this["PHRASEMATCH_DRAFT_PROMPT_FILE"] = writePrompt(ByteArray(200_000) { 'x'.code.toByte() }) },
        )
    }

    // ── AC2: the exact body ─────────────────────────────────────────────────

    @Test
    fun `the encoded body is exactly the D1 two-message document`() {
        val bytes = DraftRequestEncoder.encode(config(), request)
        assertTrue(bytes != null)

        // Exact bytes: field order, escaping, and every fixed value.
        val systemContent = "Synthetic test prompt.\\n\\n" + suffix.replace("\"", "\\\"")
        val userContent = mapper.writeValueAsString(request).replace("\"", "\\\"")
        val expected =
            """{"model":"flash-next","messages":[{"role":"system","content":"$systemContent"},{"role":"user","content":"$userContent"}],""" +
                """"stream":false,"max_tokens":16000,"chat_template_kwargs":{"enable_thinking":true}}"""
        assertEquals(expected, checkNotNull(bytes).toString(Charsets.UTF_8))

        // The same document read back through the contract mapper: the user
        // message carries the original request, phrase spacing included.
        val body = DomainJson.readDocument(bytes.toString(Charsets.UTF_8))
        assertEquals(listOf("model", "messages", "stream", "max_tokens", "chat_template_kwargs"), fieldNames(body))
        assertEquals("flash-next", body.get("model").asText())
        assertTrue(body.get("stream").isBoolean)
        assertFalse(body.get("stream").asBoolean())
        assertTrue(body.get("max_tokens").isIntegralNumber)
        assertEquals(16_000L, body.get("max_tokens").longValue())
        assertTrue(body.get("chat_template_kwargs").get("enable_thinking").asBoolean())

        val messages = body.get("messages")
        assertEquals(2, messages.size())
        assertEquals("system", messages.get(0).get("role").asText())
        assertEquals("Synthetic test prompt.\n\n$suffix", messages.get(0).get("content").asText())
        assertEquals("user", messages.get(1).get("role").asText())
        val user = DomainJson.readDocument(messages.get(1).get("content").asText())
        assertEquals("  Делать из мухи слона  ", user.get("phrase").asText())
        assertEquals("ru", user.get("sourceLanguage").asText())
        assertEquals(listOf("de", "en"), user.get("targetLanguages").map { it.asText() })
    }

    @Test
    fun `a supplementary character split across writer chunks survives in the system message`() {
        val prompt = "x".repeat(3_999) + "😀"
        val bytes = checkNotNull(DraftRequestEncoder.encode(config(prompt), request))
        assertTrue(bytes.size < DraftRequestEncoder.MAX_BODY_BYTES)
        val body = DomainJson.readDocument(bytes.toString(Charsets.UTF_8))
        assertEquals("$prompt\n\n$suffix", body.get("messages").get(0).get("content").asText())
    }

    private fun fieldNames(node: com.fasterxml.jackson.databind.JsonNode): List<String> {
        val names = mutableListOf<String>()
        node.fieldNames().forEach { names += it }
        return names
    }

    // ── AC3: the body limit is a UTF-8 byte limit at 65,536/65,537 ─────────

    /** The body's byte overhead around one prompt character, from the encoder itself. */
    private fun overheadBytes(): Int = checkNotNull(DraftRequestEncoder.encode(config("x"), request)).size - 1

    @Test
    fun `an encoded body of 65,536 bytes encodes and 65,537 returns null`() {
        val overhead = overheadBytes()
        val atLimitPrompt = "x".repeat(65_536 - overhead)
        val atLimit = DraftRequestEncoder.encode(config(atLimitPrompt), request)
        assertTrue(atLimit != null)
        val bytes = checkNotNull(atLimit)
        assertEquals(65_536, bytes.size)

        // The complete evidence on the accepted candidate: the limit-sized
        // body decodes back to the exact document — the limit-filling prompt
        // arrives verbatim and every fixed field is intact, so the cap did
        // not trim, shift, or corrupt the tail of the payload.
        val body = DomainJson.readDocument(bytes.toString(Charsets.UTF_8))
        assertEquals(listOf("model", "messages", "stream", "max_tokens", "chat_template_kwargs"), fieldNames(body))
        val messages = body.get("messages")
        assertEquals(2, messages.size())
        assertEquals("system", messages.get(0).get("role").asText())
        assertEquals("$atLimitPrompt\n\n$suffix", messages.get(0).get("content").asText())
        assertEquals("user", messages.get(1).get("role").asText())
        val user = DomainJson.readDocument(messages.get(1).get("content").asText())
        assertEquals("  Делать из мухи слона  ", user.get("phrase").asText())
        assertEquals("ru", user.get("sourceLanguage").asText())
        assertEquals(listOf("de", "en"), user.get("targetLanguages").map { it.asText() })
        assertEquals("flash-next", body.get("model").asText())
        assertFalse(body.get("stream").asBoolean())
        assertEquals(16_000L, body.get("max_tokens").longValue())
        assertTrue(body.get("chat_template_kwargs").get("enable_thinking").asBoolean())

        // Byte 65,537 is the sentinel: one byte past the limit — the same
        // document plus one ASCII character — is refused, and the refusal is
        // deterministic across repeated encodes.
        assertNull(DraftRequestEncoder.encode(config(atLimitPrompt + "x"), request))
        assertNull(DraftRequestEncoder.encode(config(atLimitPrompt + "x"), request))
    }

    @Test
    fun `the body limit counts utf-8 bytes, not characters`() {
        val overhead = overheadBytes()

        // A three-byte code point early in the prompt: the body lands exactly
        // on 65,536 with it, and one byte further the same code point would
        // straddle 65,537 — the limit refuses it.
        val withEuro = "€" + "x".repeat(65_533 - overhead)
        val atLimit = checkNotNull(DraftRequestEncoder.encode(config(withEuro), request))
        assertEquals(65_536, atLimit.size)
        // The accepted candidate at a multibyte boundary carries the full
        // evidence: the three-byte code point survives verbatim at the head
        // of the prompt, byte-exact, not replaced or truncated.
        val body = DomainJson.readDocument(atLimit.toString(Charsets.UTF_8))
        val systemContent = body.get("messages").get(0).get("content").asText()
        assertEquals("€" + "x".repeat(65_533 - overhead) + "\n\n$suffix", systemContent)
        assertNull(DraftRequestEncoder.encode(config(withEuro + "x"), request))

        // A code point straddling the cap itself: positioned so the first
        // byte of a three-byte euro sign is body byte 65,537 — the sentinel
        // byte — the sign's two remaining bytes cannot fit the encoder's
        // destination buffer, the next code point does not fit, and the
        // request is refused. The probe locates the prompt's first body byte
        // from the encoder itself, so the construction holds if the fixed
        // scaffolding around the prompt ever changes.
        val probe = checkNotNull(DraftRequestEncoder.encode(config("PROBE"), request))!!.toString(Charsets.UTF_8)
        val promptStart = probe.indexOf("PROBE")
        val straddling = "x".repeat(65_536 - promptStart) + "€"
        assertNull(DraftRequestEncoder.encode(config(straddling), request))

        // Measured in characters, the limit would accept far more text: these
        // 21,846 code points are already 65,537 prompt bytes, so the body is
        // over the limit and encodes to null.
        val manyCodePoints = "€".repeat(21_845) + "а"
        assertEquals(21_846, manyCodePoints.length)
        assertEquals(65_537, manyCodePoints.toByteArray(Charsets.UTF_8).size)
        assertNull(DraftRequestEncoder.encode(config(manyCodePoints), request))
    }

    @Test
    fun `an oversized serialization is refused at the byte limit, not after the full document`() {
        // The embedded request serialization carries the same cap: this phrase
        // alone is 90,000 UTF-8 bytes, so the inner serialization reaches the
        // limit and the request is refused without a body ever being built.
        val hugePhrase = "€".repeat(30_000)
        assertEquals(90_000, hugePhrase.toByteArray(Charsets.UTF_8).size)
        assertNull(DraftRequestEncoder.encode(config(), request.copy(phrase = hugePhrase)))

        // A request far past any limit must still encode to null: the
        // serialization stops at the cap instead of materializing the whole
        // document, so the refusal costs the limit — not the input — of work.
        val enormous = request.copy(phrase = "€".repeat(2_000_000))
        assertNull(DraftRequestEncoder.encode(config(), enormous))

        // The cap does not distort an accepted body: the same request sized
        // under the body limit still encodes to its exact bytes.
        val justUnder = request.copy(phrase = "x".repeat(64_900))
        assertEquals(65_442, checkNotNull(DraftRequestEncoder.encode(config(), justUnder)).size)
        // And a phrase whose serialization passes the inner cap while the body
        // around it does not is still refused.
        assertNull(DraftRequestEncoder.encode(config(), request.copy(phrase = "x".repeat(65_000))))
    }

    // ── AC4: redaction in every string representation ───────────────────────

    @Test
    fun `the configuration string representation carries no input value`() {
        val redacted = DraftConfig(
            completionsUri = URI("http://secret-host.invalid:18080/v1/chat/completions"),
            model = "secret-model",
            prompt = "Secret prompt text",
            promptVersion = "secret-version",
            apiKey = "secret-api-key",
        ).toString()
        for (secret in listOf("secret-host.invalid", "secret-model", "Secret prompt text", "secret-version", "secret-api-key")) {
            assertFalse(redacted.contains(secret), "$secret leaked into $redacted")
        }
    }

    @Test
    fun `the configuration exception and its representation omit every sensitive input`() {
        val environment = validEnv().apply {
            this["PHRASEMATCH_DRAFT_BASE_URL"] = "ftp://secret-host.invalid:18080/v1"
            this["PHRASEMATCH_DRAFT_MODEL"] = "secret-model"
            this["PHRASEMATCH_DRAFT_PROMPT_VERSION"] = "secret-version"
            this["PHRASEMATCH_DRAFT_API_KEY"] = "secret api key"
        }
        val failure = assertInvalid(environment)
        val representation = failure.toString()
        for (secret in listOf("secret-host.invalid", "secret-model", "secret-version", "secret api key", "PhraseMatch draft writer")) {
            assertFalse(representation.contains(secret), "$secret leaked into $representation")
        }
    }

    @Test
    fun `the encoder string representation carries no configuration or payload`() {
        val representation = DraftRequestEncoder.toString()
        for (secret in listOf("Делать", "Synthetic test prompt", "flash-next", "test-api-key-123")) {
            assertFalse(representation.contains(secret), "$secret leaked into $representation")
        }
    }

    private companion object {
        const val TEST_PROMPT_RESOURCE = "draft/public-test-prompt.txt"
    }
}
