package app.phrasematch.http

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.storage.CardLibrary
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * T-009's HTTP suite: the §4 envelope and ETag contract of
 * `GET/PUT /cards/{id}` and `GET /history`, exercised through the real Spring
 * MVC stack — the controllers, the scoped [ApiErrorHandler] advice, and the
 * production [app.phrasematch.storage.JdbcCardLibrary] against a
 * Testcontainers PostgreSQL, with the same fresh-seeded-baseline reset T-005's
 * suite uses.
 *
 * Every error assertion reads the actual body: the §4 envelope is exactly
 * `{code, message, retryable}` with the code's own status and retry
 * behavior, and no SQL or driver text reaches the user.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CardHistoryControllerTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var cards: CardLibrary

    @Autowired private lateinit var store: CardStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432
        private const val SEED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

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

    @BeforeEach
    fun resetToSeededState() {
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
    }

    // --- GET /cards/{id} ---------------------------------------------------------------

    @Test
    fun `GET card returns the persisted card with its strong ETag`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))

        val result = mockMvc.perform(get("/api/v1/cards/${card.id}"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("ETag", "\"1\""))
            .andReturn()

        val document = DomainJson.readDocument(result.response.contentAsString)
        assertEquals(
            setOf("id", "revision", "updatedAt", "provenance", "content"),
            document.fieldNames().asSequence().toSet(),
            "the wire Card is exactly §3's envelope",
        )
        assertEquals(card.id.toString(), document.get("id").asText())
        assertEquals(1, document.get("revision").asInt())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(card.updatedAt), document.get("updatedAt").asText())
        assertEquals("seed", document.get("provenance").get("origin").asText())
        assertEquals(fixtureDocument(SEED_FIXTURE), document.get("content")) {
            "the persisted content round-trips unchanged (jsonb value identity)"
        }
    }

    @Test
    fun `GET card for an unknown id answers the not_found envelope`() {
        val response = mockMvc.perform(get("/api/v1/cards/${UUID.randomUUID()}"))
            .andExpect(status().isNotFound)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn().response
        val envelope = assertEnvelope(response, "not_found", 404, retryable = false)
        assertTrue(envelope.get("message").asText().contains("id"), "the message should name what is missing: ${envelope.get("message").asText()}")
    }

    @Test
    fun `GET card with a malformed id answers the invalid_request envelope`() {
        val response = mockMvc.perform(get("/api/v1/cards/not-a-uuid"))
            .andExpect(status().isBadRequest)
            .andReturn().response
        assertEnvelope(response, "invalid_request", 400, retryable = false)
    }

    // --- PUT /cards/{id} -------------------------------------------------------------

    @Test
    fun `PUT applies a valid correction, increments the revision, and preserves provenance and source`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))
        val edited = contentWithMeaning(SEED_FIXTURE, "A user's corrected meaning after review.")

        val result = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(edited)),
        )
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("ETag", "\"2\""))
            .andReturn()

        val document = DomainJson.readDocument(result.response.contentAsString)
        assertEquals(card.id.toString(), document.get("id").asText())
        assertEquals(2, document.get("revision").asInt())
        assertEquals("seed", document.get("provenance").get("origin").asText()) { "a save retains provenance (§3)" }
        assertEquals(content.source.phrase, document.get("content").get("source").get("phrase").asText()) {
            "a save keeps the stored source verbatim (§3)"
        }
        assertEquals("A user's corrected meaning after review.", document.get("content").get("meaning").asText())

        // The updated card is what a subsequent read returns.
        val reread = mockMvc.perform(get("/api/v1/cards/${card.id}"))
            .andExpect(status().isOk)
            .andExpect(header().string("ETag", "\"2\""))
            .andReturn()
        val rereadDocument = DomainJson.readDocument(reread.response.contentAsString)
        assertEquals(document, rereadDocument)
    }

    @Test
    fun `PUT without If-Match answers 428 precondition_required`() {
        val card = seedCard()
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andReturn().response
        assertEnvelope(response, "precondition_required", 428, retryable = false)
    }

    @Test
    fun `PUT with a malformed precondition answers 400 invalid_request`() {
        val card = seedCard()
        val body = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))
        val malformed = listOf("W/\"1\"", "1", "\"abc\"", "*", "\"1\", \"2\"", "\"\"", " \"1\" ")
        for (header in malformed) {
            val response = mockMvc.perform(
                put("/api/v1/cards/${card.id}")
                    .header("If-Match", header)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body),
            )
                .andExpect(status().isBadRequest)
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "If-Match: $header" }
        }
    }

    @Test
    fun `PUT with a stale revision answers 412 stale_revision and leaves the winner stored`() {
        val card = seedCard()
        val winner = contentWithMeaning(SEED_FIXTURE, "The first writer's corrected meaning.")
        val loser = contentWithMeaning(SEED_FIXTURE, "The second writer's corrected meaning.")

        mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(winner)),
        ).andExpect(status().isOk)

        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(loser)),
        )
            .andReturn().response
        val envelope = assertEnvelope(response, "stale_revision", 412, retryable = false)
        assertTrue(envelope.get("message").asText().contains("2"), "the message names the revision to reload: ${envelope.get("message").asText()}")

        // The winner is stored, untouched by the stale attempt.
        val stored = checkNotNull(cards.findCardById(card.id))
        assertEquals(2L, stored.revision)
        assertEquals("The first writer's corrected meaning.", stored.content.meaning)
    }

    @Test
    fun `PUT to a missing id answers 404 not_found even with a valid precondition`() {
        val response = mockMvc.perform(
            put("/api/v1/cards/${UUID.randomUUID()}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andExpect(status().isNotFound)
            .andReturn().response
        assertEnvelope(response, "not_found", 404, retryable = false)
    }

    @Test
    fun `PUT with content that violates the contract answers 400 invalid_request`() {
        val card = seedCard()

        // A schema violation: meaning above the 400-character note limit.
        val tooLong = contentWithMeaning(SEED_FIXTURE, "д. ".repeat(300))
        val schemaResponse = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(tooLong)),
        )
            .andExpect(status().isBadRequest)
            .andReturn().response
        assertEnvelope(schemaResponse, "invalid_request", 400, retryable = false)

        // A verbatim-source violation: valid content, re-spelled phrase (§3).
        val document = fixtureDocument(SEED_FIXTURE) as ObjectNode
        (document.get("source") as ObjectNode).put("phrase", "закручивание гаек")
        val sourceResponse = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.readDocument(DomainJson.mapper.writeValueAsString(document)).toString()),
        )
            .andExpect(status().isBadRequest)
            .andReturn().response
        val envelope = assertEnvelope(sourceResponse, "invalid_request", 400, retryable = false)
        assertTrue(envelope.get("message").asText().contains("source"), "the message should name the violated rule: ${envelope.get("message").asText()}")

        // Neither attempt moved the card.
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision)
    }

    @Test
    fun `PUT with a malformed JSON body answers 400 invalid_request`() {
        val card = seedCard()
        for (body in listOf("{not json", "", DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)).removeSuffix("}") + ", \"extra\": 1}")) {
            val response = mockMvc.perform(
                put("/api/v1/cards/${card.id}")
                    .header("If-Match", "\"1\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body),
            )
                .andExpect(status().isBadRequest)
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "body: ${body.take(40)}" }
        }
    }

    @Test
    fun `PUT with a wrong media type answers 415 unsupported_media_type`() {
        val card = seedCard()
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.TEXT_PLAIN)
                .content(DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE))),
        )
            .andExpect(status().isUnsupportedMediaType)
            .andReturn().response
        assertEnvelope(response, "unsupported_media_type", 415, retryable = false)
    }

    @Test
    fun `PUT above the 32 KiB body cap answers 413 payload_too_large`() {
        val card = seedCard()
        val padded = DomainJson.mapper.writeValueAsString(contentOf(SEED_FIXTURE)) + " ".repeat(32 * 1024)
        val response = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(padded),
        )
            .andReturn().response
        assertEnvelope(response, "payload_too_large", 413, retryable = false)
        assertEquals(1L, checkNotNull(cards.findCardById(card.id)).revision) { "the oversized body was never applied" }
    }

    @Test
    fun `two writers on one revision - one succeeds, one goes stale, and history resolves to the winner`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        val card = checkNotNull(store.findCard(key))
        val lookedUpAt = Instant.parse("2026-12-11T19:00:00Z")
        assertNotNull(store.recordStoredLookup(key, content.source.phrase, lookedUpAt))

        val first = contentWithMeaning(SEED_FIXTURE, "The winning writer's corrected meaning.")
        val second = contentWithMeaning(SEED_FIXTURE, "The losing writer's corrected meaning.")

        mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(first)),
        ).andExpect(status().isOk).andExpect(header().string("ETag", "\"2\""))

        val staleResponse = mockMvc.perform(
            put("/api/v1/cards/${card.id}")
                .header("If-Match", "\"1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(DomainJson.mapper.writeValueAsString(second)),
        )
            .andReturn().response
        assertEnvelope(staleResponse, "stale_revision", 412, retryable = false)

        // The history entry resolves to the winner's card, and the card it
        // resolves to is what the winner wrote.
        val historyResponse = mockMvc.perform(get("/api/v1/history"))
            .andExpect(status().isOk)
            .andReturn().response
        val page = DomainJson.readDocument(historyResponse.contentAsString)
        assertEquals(1, page.get("items").size())
        val item = page.get("items").get(0)
        assertEquals(card.id.toString(), item.get("cardId").asText())
        val resolved = DomainJson.readDocument(
            mockMvc.perform(get("/api/v1/cards/${item.get("cardId").asText()}"))
                .andExpect(status().isOk)
                .andReturn().response.contentAsString,
        )
        assertEquals("The winning writer's corrected meaning.", resolved.get("content").get("meaning").asText())
        assertEquals(2, resolved.get("revision").asInt())
    }

    // --- GET /history -----------------------------------------------------------------

    @Test
    fun `GET history returns recorded submissions newest first with decimal-string ids and an explicit null cursor`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        val card = checkNotNull(store.findCard(key))
        val firstAt = Instant.parse("2026-12-11T19:30:00.123456Z")
        val secondAt = Instant.parse("2026-12-11T19:31:00.654321Z")
        assertNotNull(store.recordStoredLookup(key, content.source.phrase, firstAt))
        assertNotNull(store.recordStoredLookup(key, "  ЗАКРУЧИВАНИЕ  ГАЕК ", secondAt))

        val result = mockMvc.perform(get("/api/v1/history"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn()
        val page = DomainJson.readDocument(result.response.contentAsString)

        assertEquals(setOf("items", "nextBefore"), page.fieldNames().asSequence().toSet())
        assertTrue(page.get("nextBefore").isNull) { "a single page ends with an explicit nextBefore: null (§4)" }
        assertEquals(2, page.get("items").size())
        assertEquals(
            setOf("id", "cardId", "phrase", "sourceLanguage", "lookedUpAt"),
            page.get("items").get(0).fieldNames().asSequence().toSet(),
        )
        // Newest first, ids as decimal strings (§4's bigint rule).
        val newest = page.get("items").get(0)
        val oldest = page.get("items").get(1)
        assertEquals(2, newest.get("id").asInt())
        assertEquals(1, oldest.get("id").asInt())
        assertTrue(newest.get("id").isTextual && oldest.get("id").isTextual) { "ids are JSON strings, not numbers" }
        assertEquals("  ЗАКРУЧИВАНИЕ  ГАЕК ", newest.get("phrase").asText()) { "history keeps the submitted spelling (§3)" }
        assertEquals(content.source.phrase, oldest.get("phrase").asText())
        assertEquals("ru", newest.get("sourceLanguage").asText())
        assertEquals(card.id.toString(), newest.get("cardId").asText())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(secondAt), newest.get("lookedUpAt").asText())
        assertEquals(app.phrasematch.domain.CanonicalUtc.format(firstAt), oldest.get("lookedUpAt").asText())
    }

    @Test
    fun `GET history pages with limit and before and ends at nextBefore null`() {
        recordFiveLookups()

        val firstPage = historyPage(null, "2")
        assertEquals(listOf("5", "4"), firstPage.get("items").map { it.get("id").asText() })
        assertEquals("4", firstPage.get("nextBefore").asText()) { "the cursor is the last item's id as a decimal string" }

        val secondPage = historyPage("4", "2")
        assertEquals(listOf("3", "2"), secondPage.get("items").map { it.get("id").asText() })
        assertEquals("2", secondPage.get("nextBefore").asText())

        val lastPage = historyPage("2", "2")
        assertEquals(listOf("1"), lastPage.get("items").map { it.get("id").asText() })
        assertTrue(lastPage.get("nextBefore").isNull) { "the final page carries nextBefore: null (§4)" }

        // A cursor past the end is an empty final page.
        val beyond = historyPage("1", "1")
        assertEquals(0, beyond.get("items").size())
        assertTrue(beyond.get("nextBefore").isNull)
    }

    @Test
    fun `GET history with the default limit returns twenty items and a cursor when more exist`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        for (index in 1..21) {
            assertNotNull(store.recordStoredLookup(key, "поиск $index", Instant.parse("2026-12-11T20:00:00Z").plusSeconds(index.toLong())))
        }

        val page = historyPage(null, null)
        assertEquals(20, page.get("items").size()) { "the default limit is 20 (§4)" }
        assertEquals("21", page.get("items").get(0).get("id").asText())
        assertEquals("2", page.get("items").get(19).get("id").asText())
        assertEquals("2", page.get("nextBefore").asText()) { "one row remains beyond the page" }

        val rest = historyPage("2", null)
        assertEquals(listOf("1"), rest.get("items").map { it.get("id").asText() })
        assertTrue(rest.get("nextBefore").isNull)
    }

    @Test
    fun `GET history with a malformed or out-of-range limit answers 400 invalid_request`() {
        for (limit in listOf("0", "101", "abc", "2.5", "-1", "", "99999999999999999999")) {
            val response = mockMvc.perform(get("/api/v1/history").param("limit", limit))
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "limit=$limit" }
        }
    }

    @Test
    fun `GET history with a malformed before answers 400 invalid_request`() {
        for (before in listOf("abc", "1.5", "-1", "0x2")) {
            val response = mockMvc.perform(get("/api/v1/history").param("before", before))
                .andReturn().response
            assertEnvelope(response, "invalid_request", 400, retryable = false) { "before=$before" }
        }
    }

    // --- helpers ------------------------------------------------------------------------

    private fun seedCard() =
        checkNotNull(store.findCard(keyOf(contentOf(SEED_FIXTURE)))) { "the seed fixture must be stored" }

    private fun recordFiveLookups() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        for (index in 1..5) {
            assertNotNull(store.recordStoredLookup(key, "поиск $index", Instant.parse("2026-12-11T19:30:00Z").plusSeconds(index * 60L)))
        }
    }

    private fun historyPage(before: String?, limit: String?): JsonNode {
        val request = get("/api/v1/history")
        if (limit != null) request.param("limit", limit)
        if (before != null) request.param("before", before)
        val result = mockMvc.perform(request)
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn()
        return DomainJson.readDocument(result.response.contentAsString)
    }

    /** Asserts the §4 envelope: exactly {code,message,retryable} with the code's status. */
    private fun assertEnvelope(response: MockHttpServletResponse, code: String, status: Int, retryable: Boolean, hint: () -> Any = { "" }): JsonNode {
        val context = hint()
        val document = DomainJson.readDocument(response.contentAsString)
        assertEquals(
            setOf("code", "message", "retryable"),
            document.fieldNames().asSequence().toSet(),
            "the envelope is exactly §4's {code,message,retryable}$context",
        )
        assertEquals(code, document.get("code").asText(), "envelope code$context")
        assertEquals(retryable, document.get("retryable").asBoolean(), "retryable for $code$context")
        val message = document.get("message").asText()
        assertTrue(message.isNotBlank(), "the message is present$context")
        assertEquals(status, response.status, "HTTP status for $code$context")
        return document
    }

    private fun classpathResourceText(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing classpath resource $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(classpathResourceText(fixturePath), CardContent::class.java)

    private fun fixtureDocument(fixturePath: String): JsonNode = DomainJson.readDocument(classpathResourceText(fixturePath))

    private fun contentWithMeaning(fixturePath: String, meaning: String): CardContent {
        val document = fixtureDocument(fixturePath) as ObjectNode
        document.put("meaning", meaning)
        return DomainJson.mapper.convertValue(document, CardContent::class.java)
    }

    private fun keyOf(content: CardContent): LookupKey =
        LookupKey.of(content.source.language, content.source.phrase)
}
