package app.phrasematch.community

import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.GoogleTokenVerifier
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.storage.JooqKnowledgeStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #162's suite on real PostgreSQL: signed-in reports on comments and
 * senses, the idempotent repeat, and the refusals behind them, filled
 * through [JooqKnowledgeStore.importSeed] from the same synthetic fixture
 * [CommunityIntegrationTest] uses and served through the real Spring MVC
 * stack.
 *
 * The fixture's stored state, all text synthetic: two English expressions
 * ("Alpha", "Beta"), one sense each, and the two directed variant edges
 * between them. Accounts are real sign-ins, exactly as #160's suite makes
 * them: each test creates an anonymous session, asks for a sign-in nonce,
 * and exchanges an ID token the deterministic [GoogleTokenVerifier] below
 * resolves to the test's subject.
 *
 * What the suite proves:
 *
 * - AC1 (`reportOnACommentQueuesOnePendingRow`): a signed-in report on a
 *   comment answers 201 and stores one pending row with the reporter and
 *   reason;
 * - AC2 (`reportOnASenseQueuesOnePendingRow`): a signed-in report on a
 *   sense answers 201 and stores one pending row;
 * - AC3 (`repeatedReportReturnsTheSameReport`): a second report of the
 *   same target by the same account answers 200 with the same reportId —
 *   whatever the second reason is — and one row;
 * - AC4 (`missingTargetQueuesNothing`): an unknown targetId answers 404
 *   and stores no row;
 * - AC5 (`anonymousReportIsRefused`): a missing credential and an
 *   anonymous session answer 401 and store no row;
 * - AC6 (`invalidBodyIsRejected`): an unknown reason, targetType or
 *   property answers 400 and stores no row.
 *
 * Plus the ticket's other pinned verdicts: a repeat under another
 * spelling of the same target id answers the first report's row,
 * reporting needs no accepted terms, and a jOOQ storage failure is the
 * retryable 503 storage_failure envelope.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CommunitySafetyIntegrationTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A target id no row carries: the route's existence verdicts. */
        val UNKNOWN_ID = UUID.nameUUIDFromBytes("unknown-reporting-id".toByteArray(Charsets.UTF_8))

        /** #160's fixture: two expressions, one sense each, and both directions of the variant edge. */
        val SEED_JSON: String =
            """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-synonym", "label": "two names for one thing"}
              ],
              "expressions": [
                {
                  "key": "synthetic:alpha",
                  "language": "en",
                  "displayText": "Alpha",
                  "senses": [
                    {"key": "s1", "gloss": "the first letter", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                },
                {
                  "key": "synthetic:beta",
                  "language": "en",
                  "displayText": "Beta",
                  "senses": [
                    {"key": "s1", "gloss": "the second letter", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                }
              ],
              "directedAssertions": [
                {
                  "source": {"expression": "synthetic:alpha", "sense": "s1"},
                  "target": {"expression": "synthetic:beta", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:AB"}]
                },
                {
                  "source": {"expression": "synthetic:beta", "sense": "s1"},
                  "target": {"expression": "synthetic:alpha", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:BA"}]
                }
              ]
            }
            """.trimIndent()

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

    /**
     * The deterministic verifier the sign-in routes resolve through: a token
     * string registered here maps to the identity carrying the nonce the
     * nonce route just issued, so an account session is a real sign-in with
     * no Google credential in CI.
     */
    @TestConfiguration
    class DeterministicGoogle {
        @Bean
        @Primary
        fun testGoogleTokenVerifier(): GoogleTokenVerifier = GoogleTokenVerifier { idToken ->
            tokens[idToken] ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }

        companion object {
            val tokens = mutableMapOf<String, VerifiedGoogleIdentity>()
        }
    }

    /** A signed-in account: the credential its routes present and its account principal. */
    private data class AccountSession(val credential: String, val principalId: UUID)

    private val tokenCounter = AtomicInteger()

    private val mapper = ObjectMapper()

    @BeforeEach
    fun resetTablesAndReseed() {
        jdbc.execute(
            "TRUNCATE TABLE reports, sense_comments, variant_likes, terms_acceptances, " +
                "assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
        DeterministicGoogle.tokens.clear()
        knowledgeStore.importSeed(KnowledgeSeed.parse(SEED_JSON))
    }

    // The fixture's stored identity: every id is the name-derived id the
    // import files, derived here from the parsed fixture exactly as the
    // import derives it.
    private val seed: KnowledgeSeed by lazy { KnowledgeSeed.parse(SEED_JSON) }

    private fun senseIdOf(expressionKey: String): UUID {
        val expression = seed.expressions.single { it.key == expressionKey }
        return seedSenseId(expression.language, expression.normalizedText, "s1")
    }

    /** The sense whose comment thread the suite reports on. */
    private val reportedSense: UUID get() = senseIdOf("synthetic:alpha")

    // ── AC1: a report on a comment queues one pending row ────────────────────

    @Test
    fun reportOnACommentQueuesOnePendingRow() {
        val account = signInAccount("synthetic:reporter-comment")
        // The comment's own route needs the terms; the report itself does not.
        acceptTerms(account.credential)
        val commentId = postComment(account.credential, reportedSense, "objectionable sample").path("id").asLong()

        val answer = postReport(account.credential, "comment", commentId.toString(), "spam")

        assertTrue(answer.status == 201, "a new report answers 201, got ${answer.status}")
        assertEquals("pending", answer.body.path("status").asText())
        val reportId = answer.body.path("reportId").asLong()
        assertTrue(reportId > 0, "the answer carries the stored report's id")

        assertEquals(1, countRows("reports"), "the report stores exactly one row")
        val rows = jdbc.queryForMap(
            "SELECT reporter_principal_id, target_type, target_id, reason, status FROM reports",
        )
        assertEquals(account.principalId, rows["reporter_principal_id"], "the row names the reporter")
        assertEquals("comment", rows["target_type"])
        assertEquals(commentId.toString(), rows["target_id"], "the row holds the comment's cursor id as its route spells it")
        assertEquals("spam", rows["reason"])
        assertEquals("pending", rows["status"])
    }

    // ── AC2: a report on a sense queues one pending row ──────────────────────

    @Test
    fun reportOnASenseQueuesOnePendingRow() {
        val account = signInAccount("synthetic:reporter-sense")

        val answer = postReport(account.credential, "sense", reportedSense.toString(), "abuse")

        assertEquals(201, answer.status, "a new report answers 201")
        assertEquals("pending", answer.body.path("status").asText())

        val rows = jdbc.queryForList(
            "SELECT reporter_principal_id, target_type, target_id, reason, status FROM reports",
        )
        assertEquals(1, rows.size, "the report stores exactly one row")
        val row = rows.single()
        assertEquals(account.principalId, row["reporter_principal_id"], "the row names the reporter")
        assertEquals("sense", row["target_type"])
        assertEquals(reportedSense.toString(), row["target_id"], "the row holds the sense's UUID as its route spells it")
        assertEquals("abuse", row["reason"])
        assertEquals("pending", row["status"])
    }

    // ── AC3: a repeat report is idempotent ───────────────────────────────────

    @Test
    fun repeatedReportReturnsTheSameReport() {
        val account = signInAccount("synthetic:reporter-repeat")

        val first = postReport(account.credential, "sense", reportedSense.toString(), "spam")
        assertEquals(201, first.status, "the first report answers 201")
        val reportId = first.body.path("reportId").asLong()

        // The same account reports the same target again as a different
        // reason: 200 with the same reportId, and one row between them.
        val second = postReport(account.credential, "sense", reportedSense.toString(), "abuse")
        assertEquals(200, second.status, "the repeat report answers 200")
        assertEquals(reportId, second.body.path("reportId").asLong(), "the repeat answers the stored reportId")
        assertEquals("pending", second.body.path("status").asText())

        assertEquals(1, countRows("reports"), "the repeat stores no second row")
        val reasons = jdbc.queryForList("SELECT reason FROM reports", String::class.java)
        assertEquals(listOf("spam"), reasons, "the stored reason is the first report's")
    }

    /**
     * The unique constraint compares `target_id` as text, so a repeat in
     * another spelling of the same id — an uppercase UUID for a sense (as
     * Swift's `UUID.uuidString` produces), a leading-zero decimal for a
     * comment — must answer the first report's row (200, same reportId)
     * rather than store a second row under its own spelling.
     */
    @Test
    fun repeatedReportUnderAnotherIdSpellingReturnsTheSameReport() {
        val account = signInAccount("synthetic:reporter-spelling")
        acceptTerms(account.credential)
        val commentId = postComment(account.credential, reportedSense, "another spelling").path("id").asLong()

        // A sense: the same UUID in an uppercase spelling.
        val firstSense = postReport(account.credential, "sense", reportedSense.toString(), "spam")
        assertEquals(201, firstSense.status, "the first report answers 201")
        val repeatedSense = postReport(account.credential, "sense", reportedSense.toString().uppercase(), "abuse")
        assertEquals(200, repeatedSense.status, "the repeat under another spelling answers 200")
        assertEquals(
            firstSense.body.path("reportId").asLong(),
            repeatedSense.body.path("reportId").asLong(),
            "the repeat answers the stored reportId",
        )

        // A comment: a leading-zero spelling of the same decimal cursor.
        val firstComment = postReport(account.credential, "comment", commentId.toString(), "spam")
        assertEquals(201, firstComment.status, "the first comment report answers 201")
        val repeatedComment = postReport(account.credential, "comment", "0$commentId", "other")
        assertEquals(200, repeatedComment.status, "the repeat under another spelling answers 200")
        assertEquals(
            firstComment.body.path("reportId").asLong(),
            repeatedComment.body.path("reportId").asLong(),
            "the repeat answers the stored reportId",
        )

        assertEquals(2, countRows("reports"), "each target holds one row across its spellings")
        val targetIds = jdbc.queryForList("SELECT target_id FROM reports ORDER BY id", String::class.java)
        assertEquals(
            listOf(reportedSense.toString(), commentId.toString()),
            targetIds,
            "the stored ids are the canonical spellings",
        )
    }

    // ── AC4: an unknown target queues nothing ────────────────────────────────

    @Test
    fun missingTargetQueuesNothing() {
        val account = signInAccount("synthetic:reporter-missing")

        val commentRefused = postReport(account.credential, "comment", UNKNOWN_ID.toString(), "spam")
        assertEquals(404, commentRefused.status, "an unknown comment target is 404")
        assertEnvelopeCode(commentRefused.response, "not_found")

        // A well-formed comment id no row carries: refused by the store's existence check.
        val unstoredComment = postReport(account.credential, "comment", "999999999", "spam")
        assertEquals(404, unstoredComment.status, "an unstored comment id is 404")
        assertEnvelopeCode(unstoredComment.response, "not_found")

        val senseRefused = postReport(account.credential, "sense", UNKNOWN_ID.toString(), "spam")
        assertEquals(404, senseRefused.status, "an unknown sense target is 404")
        assertEnvelopeCode(senseRefused.response, "not_found")

        assertEquals(0, countRows("reports"), "the unknown targets stored no row")
    }

    // ── AC5: reporting is signed-in only ─────────────────────────────────────

    @Test
    fun anonymousReportIsRefused() {
        // No credential at all.
        val headerless = mockMvc.perform(
            post("/api/v1/reports")
                .contentType("application/json")
                .content("""{"targetType":"sense","targetId":"$reportedSense","reason":"spam"}"""),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(headerless, "unauthorized")

        // A resolved anonymous session — a principal `google_accounts` does
        // not carry — is the same 401.
        val anonymous = anonymousSession()
        val anonymousRefused = mockMvc.perform(
            post("/api/v1/reports")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("""{"targetType":"sense","targetId":"$reportedSense","reason":"spam"}"""),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(anonymousRefused, "unauthorized")

        // The account check runs before the body is read, so a malformed
        // document from an anonymous session is still 401.
        val malformed = mockMvc.perform(
            post("/api/v1/reports")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("not-json"),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(malformed, "unauthorized")

        assertEquals(0, countRows("reports"), "the refused reports stored no row")
    }

    // ── AC6: an unknown value or property is 400 ─────────────────────────────

    @Test
    fun invalidBodyIsRejected() {
        val account = signInAccount("synthetic:reporter-invalid")

        // An unknown reason.
        val wrongReason = postReport(account.credential, "sense", reportedSense.toString(), "rude")
        assertEquals(400, wrongReason.status, "reason \"rude\" is not a report reason")
        assertEnvelopeCode(wrongReason.response, "invalid_request")

        // An unknown targetType.
        val wrongTarget = postReport(account.credential, "card", reportedSense.toString(), "spam")
        assertEquals(400, wrongTarget.status, "targetType \"card\" is not a report target")
        assertEnvelopeCode(wrongTarget.response, "invalid_request")

        // An unknown property.
        val extraProperty = mockMvc.perform(
            post("/api/v1/reports")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content(
                    """{"targetType":"sense","targetId":"$reportedSense","reason":"spam","note":"see this"}""",
                ),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(extraProperty, "invalid_request")

        // The JSON literal `null` in place of the document.
        val nullBody = mockMvc.perform(
            post("/api/v1/reports")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("null"),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(nullBody, "invalid_request")

        assertEquals(0, countRows("reports"), "the invalid bodies stored no row")
    }

    // ── the ticket's other pinned verdicts ───────────────────────────────────

    @Test
    fun reportingDoesNotRequireAcceptedTerms() {
        // The ticket: "Accepted terms are not required." An account that
        // never accepted the terms still reports.
        val account = signInAccount("synthetic:reporter-no-terms")

        val answer = postReport(account.credential, "sense", reportedSense.toString(), "other")

        assertEquals(201, answer.status, "reporting without accepted terms answers 201, not 403")
        assertEquals(1, countRows("reports"), "the report stores one row")
        assertEquals(0, countRows("terms_acceptances"), "reporting stored no terms acceptance")
    }

    /**
     * A jOOQ storage failure is the retryable 503 envelope: the reports
     * table is renamed away so the store's insert fails, then restored so
     * later tests still see the clean tables.
     */
    @Test
    fun aStorageFailureAnswersTheRetryableStorageFailureEnvelope() {
        val account = signInAccount("synthetic:reporter-storage")

        jdbc.execute("ALTER TABLE reports RENAME TO reports_away")
        try {
            val response = mockMvc.perform(
                post("/api/v1/reports")
                    .header("Authorization", "Bearer ${account.credential}")
                    .contentType("application/json")
                    .content("""{"targetType":"sense","targetId":"$reportedSense","reason":"spam"}"""),
            ).andExpect(status().isServiceUnavailable).andReturn().response
            val envelope = mapper.readTree(response.contentAsByteArray)
            assertEquals("storage_failure", envelope.path("code").asText())
            assertEquals(true, envelope.path("retryable").asBoolean())
            assertEquals(
                "the storage layer failed; the request can be retried",
                envelope.path("message").asText(),
            )
        } finally {
            jdbc.execute("ALTER TABLE reports_away RENAME TO reports")
        }
    }

    // ── the suite's helpers ──────────────────────────────────────────────────

    /** One anonymous session credential — a principal `google_accounts` does not carry. */
    private fun anonymousSession(): String {
        val response = mockMvc.perform(post("/api/v1/sessions/anonymous"))
            .andExpect(status().isCreated)
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray).path("credential").asText()
    }

    /**
     * One real sign-in: an anonymous session asks for a nonce, the test
     * registers an ID token the deterministic verifier resolves to [subject]
     * carrying that nonce, and the exchange answers the account session.
     */
    private fun signInAccount(subject: String): AccountSession {
        val installation = anonymousSession()

        val nonceResponse = mockMvc.perform(
            post("/api/v1/sessions/google/nonce").header("Authorization", "Bearer $installation"),
        ).andExpect(status().isCreated).andReturn().response
        val nonce = mapper.readTree(nonceResponse.contentAsByteArray).path("nonce").asText()

        val token = "test-id-token-${tokenCounter.incrementAndGet()}-$subject"
        DeterministicGoogle.tokens[token] = VerifiedGoogleIdentity(subject, null, null, nonce)

        val exchanged = mockMvc.perform(
            post("/api/v1/sessions/google")
                .header("Authorization", "Bearer $installation")
                .contentType("application/json")
                .content("""{"idToken":"$token"}"""),
        ).andExpect(status().isCreated).andReturn().response
        val body = mapper.readTree(exchanged.contentAsByteArray)
        return AccountSession(body.path("credential").asText(), UUID.fromString(body.path("principalId").asText()))
    }

    /** Accepts the development terms; 204 is the only answer this helper accepts. */
    private fun acceptTerms(credential: String) {
        mockMvc.perform(
            post("/api/v1/terms/acceptance")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content("""{"termsId":"dev-1"}"""),
        ).andExpect(status().isNoContent)
    }

    /** One comment POST on the fixture's sense; 201 is the only answer accepted. */
    private fun postComment(credential: String, senseId: UUID, body: String): JsonNode {
        val response = mockMvc.perform(
            post("/api/v1/senses/$senseId/comments")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content(mapper.writeValueAsString(mapOf("body" to body))),
        ).andExpect(status().isCreated).andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    /** One report POST; the status is the test's to assert, so no status is pinned here. */
    private fun postReport(credential: String, targetType: String, targetId: String, reason: String): ReportAnswer {
        val response = mockMvc.perform(
            post("/api/v1/reports")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content(
                    mapper.writeValueAsString(
                        mapOf("targetType" to targetType, "targetId" to targetId, "reason" to reason),
                    ),
                ),
        ).andReturn().response
        return ReportAnswer(response, mapper.readTree(response.contentAsByteArray))
    }

    /** One report route answer: its raw response, its status, and its parsed body. */
    private data class ReportAnswer(val response: MockHttpServletResponse, val body: JsonNode) {
        val status: Int get() = response.status
    }

    private fun countRows(table: String): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java) ?: error("no count for $table")

    private fun assertEnvelopeCode(response: MockHttpServletResponse, code: String) {
        val envelope = mapper.readTree(response.contentAsByteArray)
        assertEquals(code, envelope.path("code").asText(), "the envelope carries its code: ${envelope.path("message").asText()}")
    }
}