package app.phrasematch.http

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.HistoryPage
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.storage.CardEdit
import app.phrasematch.storage.CardEditOutcome
import app.phrasematch.storage.CardLibrary
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionSystemException

/**
 * T-009 review round 1: the scoped advice's mapping of transaction-layer
 * failures that never surface as [org.springframework.dao.DataAccessException]s.
 *
 * A valid PUT whose initial read succeeds and whose write transaction cannot
 * start — pool exhaustion, a closed datasource ([CannotCreateTransactionException])
 * — or whose transaction system fails ([TransactionSystemException]) must
 * answer the sanitized `503 storage_failure` envelope, not the container's raw
 * 500 and not the driver's own text.
 *
 * These run on a standalone MockMvc with a fake [CardLibrary]: no Spring
 * context, no database, because the advice mapping is the unit under test.
 * The production wiring of the same advice against real storage is covered by
 * [CardHistoryControllerTest].
 */
class ApiErrorHandlerTest {

    private val fixtureText: String =
        checkNotNull(javaClass.classLoader.getResourceAsStream("contract/fixtures/seed/tighten-screws.json"))
            .use { it.readBytes().toString(Charsets.UTF_8) }

    private val fixtureContent: CardContent = DomainJson.mapper.readValue(fixtureText, CardContent::class.java)

    @Test
    fun `a write transaction that fails to start answers 503 storage_failure`() {
        val library = FailingCardLibrary(
            CannotCreateTransactionException("could not create transaction; pool exhausted"),
        )

        val response = performValidPut(library)

        assertStorageFailureEnvelope(response)
        assertEquals(1, library.reads, "the initial read succeeded before the write failed")
    }

    @Test
    fun `a transaction system failure answers 503 storage_failure`() {
        val library = FailingCardLibrary(
            TransactionSystemException("unexpected rollback", RuntimeException("connection reset by peer")),
        )

        val response = performValidPut(library)

        assertStorageFailureEnvelope(response)
        assertEquals(1, library.reads)
    }

    /** One valid correction PUT through the real controller and the real advice. */
    private fun performValidPut(library: FailingCardLibrary): MockHttpServletResponse {
        val mockMvc: MockMvc = MockMvcBuilders.standaloneSetup(CardController(library))
            .setControllerAdvice(ApiErrorHandler())
            .build()
        return mockMvc.perform(
            put("/api/v1/cards/${library.card.id}")
                .header("If-Match", "\"1\"")
                .contentType("application/json")
                .content(fixtureText),
        )
            .andReturn()
            .response
    }

    /** Asserts the §4 envelope for the storage verdict: fixed message, retryable. */
    private fun assertStorageFailureEnvelope(response: MockHttpServletResponse) {
        assertEquals(503, response.status)
        val document = DomainJson.readDocument(response.contentAsString)
        assertEquals(setOf("code", "message", "retryable"), document.fieldNames().asSequence().toSet())
        assertEquals("storage_failure", document.get("code").asText())
        assertTrue(document.get("retryable").asBoolean(), "storage_failure is retryable per its code")
        val message = document.get("message").asText()
        assertTrue(message.isNotBlank())
        assertFalse(message.contains("pool exhausted") || message.contains("connection reset")) {
            "no driver or infrastructure text reaches the user: $message"
        }
    }

    /**
     * A [CardLibrary] whose reads work and whose write transaction fails the
     * configured way — exactly the review's scenario: the initial read of the
     * PUT succeeds, then the write cannot even start.
     */
    private inner class FailingCardLibrary(private val failure: RuntimeException) : CardLibrary {

        val card: Card = Card(
            id = UUID.randomUUID(),
            revision = 1L,
            updatedAt = Instant.parse("2026-12-11T12:00:00Z"),
            provenance = SeedProvenance,
            content = fixtureContent,
        )

        var reads: Int = 0
            private set

        override fun findCardById(id: UUID): Card {
            reads++
            return card
        }

        override fun pageHistory(limit: Int, before: Long?): HistoryPage = HistoryPage(emptyList(), null)

        override fun applyRevision(edit: CardEdit): CardEditOutcome = throw failure
    }
}