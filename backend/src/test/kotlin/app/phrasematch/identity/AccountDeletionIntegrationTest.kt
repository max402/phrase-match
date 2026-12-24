package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.MissingNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatusCode
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-171's soft-delete suite on real PostgreSQL: every test drives the
 * production application — Flyway migrates the container (including V6's
 * `deletion_requested_at` column), [SeedCards] seeds it, and the routes are
 * called over real HTTP against a real Tomcat — because the criteria are about
 * the whole path from an HTTP request to stored rows. The suite runs in CI
 * with the rest of `./gradlew test`.
 *
 * The verifier is the deterministic fake bean of the sign-in suite: a token
 * string maps to a [VerifiedGoogleIdentity] carrying the nonce the nonce route
 * just issued, so an account session here is a real sign-in through the real
 * exchange routes, and the account rows the delete works on are rows the
 * application itself wrote.
 *
 * The criteria these cases pin:
 * - AC1 (`confirmedDeleteRecordsTheRequestTime`): a confirmed delete answers
 *   204 and stores the injected clock's instant — truncated to the
 *   microseconds `timestamptz` keeps, from a clock deliberately finer than a
 *   microsecond — in `deletion_requested_at`;
 * - AC2 (`deleteRevokesOnlyThatAccountsSessions`): after the delete every
 *   session credential of that account answers 401 on the current route —
 *   both of two live sessions, in one transaction — while another account's
 *   session still answers 200 and its `deletion_requested_at` is still NULL;
 * - AC3 (`refusedDeletesChangeNothing`): an anonymous (non-account) session,
 *   an absent credential, and an unknown credential each answer 401 with no
 *   row changed and the caller's session still current — including an
 *   anonymous session whose confirm body is missing or wrong, because the
 *   account check runs before the body is read — and a wrong or missing
 *   confirm value on an account session answers 400 with no row changed and
 *   the account's sessions still working;
 * - AC4 (`softDeleteKeepsTheAccountData`): after the delete the account's
 *   `google_accounts`, `lookup_history` and `principal_preferences` rows all
 *   still exist — the 30-day window has data to recover.
 *
 * The container database is shared by the suite, so every assertion about
 * counts is scoped to the principals or the provider subject its own test
 * created.
 */
@Testcontainers
class AccountDeletionIntegrationTest {

    private companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Every instant in this suite comes from a clock fixed at this value:
         *  the fraction is deliberately finer than a microsecond, so the
         *  truncation `timestamptz` needs is visible in what is stored. */
        val FIXED_NOW: Instant = Instant.parse("2026-01-01T00:00:00.123456789Z")

        /** What PostgreSQL keeps of [FIXED_NOW]: the instant the delete must store. */
        val STORED_NOW: Instant = FIXED_NOW.truncatedTo(ChronoUnit.MICROS)

        /** The confirmation body the ticket's success case submits. */
        const val CONFIRMED = """{"confirm":"DELETE"}"""

        const val PREFERENCES_A = """{"targetLanguages":["de","en"],"uiLanguage":"en"}"""
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: 204, and the clock's instant stored ─────────────────────────────

    @Test
    fun confirmedDeleteRecordsTheRequestTime() {
        val subject = newSubject()
        val app = startApp()

        val account = signedInAccount(app, subject)
        assertNull(
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject),
            "before the delete the account is not awaiting deletion",
        )

        val deleted = deleteAccount(app.port, account.credential, CONFIRMED)
        assertEquals(204, deleted.status.value(), "AC1: a confirmed delete answers 204, got: $deleted")
        assertEquals("", deleted.raw, "AC1: the 204 carries no body")

        assertEquals(
            STORED_NOW,
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject),
            "AC1: deletion_requested_at holds the injected clock's instant, truncated to microseconds " +
                "($FIXED_NOW must be stored as $STORED_NOW)",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account.principalId),
            "AC1: the delete's one transaction also revoked the account's sessions",
        )
    }

    // ── AC2: every session of the account dies, another account's lives ──────

    @Test
    fun deleteRevokesOnlyThatAccountsSessions() {
        val subjectA = newSubject()
        val subjectB = newSubject()
        val app = startApp()

        // Two installations sign into account A, so its principal holds two
        // live session credentials; a third installation signs into account B.
        val firstA = signedInAccount(app, subjectA, "gh171-ac2-a1-token-" + UUID.randomUUID())
        val secondA = signedInAccount(app, subjectA, "gh171-ac2-a2-token-" + UUID.randomUUID())
        val accountB = signedInAccount(app, subjectB, "gh171-ac2-b-token-" + UUID.randomUUID())

        assertEquals(firstA.principalId, secondA.principalId, "both installations land on account A")
        assertNotEquals(firstA.principalId, accountB.principalId, "B is an account of its own")
        assertEquals(
            2,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", firstA.principalId),
            "account A holds two live sessions before the delete",
        )
        for (credential in listOf(firstA.credential, secondA.credential, accountB.credential)) {
            assertEquals(200, current(app.port, credential).status.value(), "every session is current before the delete")
        }

        val deleted = deleteAccount(app.port, firstA.credential, CONFIRMED)
        assertEquals(204, deleted.status.value(), "AC2: the confirmed delete answers 204, got: $deleted")

        assertEquals(
            401,
            current(app.port, firstA.credential).status.value(),
            "AC2: the credential the delete was called with no longer resolves",
        )
        assertEquals("unauthorized", current(app.port, firstA.credential).body.path("code").asText())
        assertEquals(
            401,
            current(app.port, secondA.credential).status.value(),
            "AC2: the account's other session credential is revoked too",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", firstA.principalId),
            "AC2: every session row of the account is gone",
        )

        // Another account's session still answers 200, and its account row is
        // untouched: the delete reached only the one principal.
        val bCurrent = current(app.port, accountB.credential)
        assertEquals(200, bCurrent.status.value(), "AC2: another account's session still resolves")
        assertEquals(accountB.principalId, bCurrent.body.path("principalId").asText())
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", accountB.principalId),
            "AC2: and its session row is untouched",
        )
        assertNull(
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subjectB),
            "AC2: account B is not awaiting deletion",
        )
        assertEquals(
            STORED_NOW,
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subjectA),
            "AC2: account A's row is the one marked",
        )
    }

    // ── AC3: a refused delete changes nothing ────────────────────────────────

    @Test
    fun refusedDeletesChangeNothing() {
        val subject = newSubject()
        val app = startApp()

        // An anonymous (non-account) session is refused with the one 401
        // envelope, and nothing changes: no account row appears, the anonymous
        // session row survives, and it still resolves. The baselines are taken
        // after the installation exists, so they are the state the refused
        // delete has to leave behind.
        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        val anonymousRefused = deleteAccount(app.port, installation.credential, CONFIRMED)
        assertEquals(401, anonymousRefused.status.value(), "AC3: an anonymous session gets 401, got: $anonymousRefused")
        assertEquals("unauthorized", anonymousRefused.body.path("code").asText())
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE principal_id = ?::uuid", installation.principalId),
            "AC3: the anonymous principal is not an account and gained none",
        )
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "AC3: no account row changed")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "AC3: no session row changed")
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "AC3: the anonymous session still works after its refused delete",
        )

        // The account check runs before the body is read: an anonymous
        // session with a missing or wrong confirm is still the same 401,
        // not the 400 an account session would get for that body.
        for (body in listOf("""{"confirm":"yes"}""", null)) {
            val refused = deleteAccount(app.port, installation.credential, body)
            assertEquals(
                401,
                refused.status.value(),
                "AC3: an anonymous session with body $body gets 401, got: $refused",
            )
            assertEquals("unauthorized", refused.body.path("code").asText())
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "AC3: still no account row")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "AC3: still no session row")
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "AC3: the anonymous session still works after a refused delete with a bad confirm",
        )

        // No credential and an unknown one: the same 401, nothing changed.
        for (credential in listOf(null, "not-a-real-credential")) {
            val refused = deleteAccount(app.port, credential, CONFIRMED)
            assertEquals(401, refused.status.value(), "AC3: credential \"$credential\" must be refused, got: $refused")
            assertEquals("unauthorized", refused.body.path("code").asText())
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "AC3: still no account row")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "AC3: still no session row")

        // An account session, and a delete whose confirm value is not DELETE:
        // 400, and still nothing changed — the account's sessions work and
        // its row is unmarked.
        val account = signedInAccount(app, subject)
        assertNull(
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject),
            "the account is unmarked before the refused deletes",
        )
        val accountSessions = rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account.principalId)

        val wrongConfirm = deleteAccount(app.port, account.credential, """{"confirm":"yes"}""")
        assertEquals(400, wrongConfirm.status.value(), "AC3: a wrong confirm value is 400, got: $wrongConfirm")
        assertEquals("invalid_request", wrongConfirm.body.path("code").asText())

        val noBody = deleteAccount(app.port, account.credential, null)
        assertEquals(400, noBody.status.value(), "AC3: a missing body is 400, got: $noBody")
        assertEquals("invalid_request", noBody.body.path("code").asText())

        assertNull(
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject),
            "AC3: neither refused delete marked the account",
        )
        assertEquals(
            accountSessions,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account.principalId),
            "AC3: neither refused delete revoked a session",
        )
        assertEquals(
            200,
            current(app.port, account.credential).status.value(),
            "AC3: the account's session still works after the refused deletes",
        )

        // The positive control: the refusals changed nothing, so the confirmed
        // delete still goes through with the same credential and the same body.
        val deleted = deleteAccount(app.port, account.credential, CONFIRMED)
        assertEquals(204, deleted.status.value(), "AC3: the confirmed delete after the refusals answers 204")
        assertEquals(
            STORED_NOW,
            storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject),
            "and it is the confirmed delete, not a refused one, that marks the account",
        )
    }

    // ── AC4: the account's data survives the delete ──────────────────────────

    @Test
    fun softDeleteKeepsTheAccountData() {
        val subject = newSubject()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val phrase = "gh171-ac4-lookup-" + UUID.randomUUID()

        val account = signedInAccount(app, subject)

        // The account owns a lookup and a saved preferences row before the
        // delete: rows the 30-day window has to be able to recover.
        store.recordLookup(LookupOwnerId(UUID.fromString(account.principalId)), cardId, phrase, SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, account.credential, PREFERENCES_A).status.value())
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM lookup_history WHERE phrase = ?", phrase),
            "the lookup row exists before the delete",
        )
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM principal_preferences WHERE principal_id = ?::uuid", account.principalId),
            "the preferences row exists before the delete",
        )

        val deleted = deleteAccount(app.port, account.credential, CONFIRMED)
        assertEquals(204, deleted.status.value(), "AC4: the confirmed delete answers 204, got: $deleted")

        // AC4: every row of the account still exists, owned by the account.
        assertEquals(
            listOf(listOf(account.principalId, subject)),
            rows(
                "SELECT principal_id::text, provider_subject FROM google_accounts WHERE provider_subject = ?",
                subject,
            ),
            "AC4: the account row survives the delete",
        )
        assertEquals(
            listOf(listOf(account.principalId)),
            rows("SELECT principal_id::text FROM lookup_history WHERE phrase = ?", phrase),
            "AC4: the account's lookup history survives the delete",
        )
        assertEquals(
            listOf(listOf(account.principalId)),
            rows(
                "SELECT principal_id::text FROM principal_preferences WHERE principal_id = ?::uuid",
                account.principalId,
            ),
            "AC4: the account's saved preferences survive the delete",
        )
        // The sessions were the only thing the delete removed.
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account.principalId),
            "AC4: the account's sessions are revoked, its data is not",
        )
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** A provider subject of its own, so each test's account assertions cannot
     *  be disturbed by another test's rows in the shared container database. */
    private fun newSubject(): String = "gh171-subject-" + UUID.randomUUID()

    /**
     * Signs one installation into [subject] through the real routes — an
     * anonymous session, a nonce for it, and the exchange — and returns the
     * account session.
     */
    private fun signedInAccount(app: StartedApp, subject: String, token: String = "gh171-token-" + UUID.randomUUID()): Issued {
        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val account = issuedOf(exchange(app.port, installation.credential, token))
        assertEquals(201, account.status, "the sign-in issues the account session")
        return account
    }

    /**
     * Starts the production application against the test container on an
     * ephemeral port, with [TestConfiguration] supplying the fixed clock and
     * the deterministic fake verifier for this test's tokens.
     */
    private fun startApp(
        tokens: MutableMap<String, VerifiedGoogleIdentity> = mutableMapOf(),
    ): StartedApp {
        TestConfiguration.state = TestState(FixedClock.of(FIXED_NOW), tokens)
        // Command-line arguments, not builder `.properties(...)`: those are
        // default properties the packaged application.yml outranks, and the run
        // would silently target the compose database instead of the container.
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java, TestConfiguration::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            )
        startedApps += context
        return StartedApp(context, (context as ServletWebServerApplicationContext).webServer!!.port, tokens)
    }

    private class StartedApp(
        val context: ConfigurableApplicationContext,
        val port: Int,
        /** The same table [TestConfiguration]'s fake verifier reads. */
        val tokens: MutableMap<String, VerifiedGoogleIdentity>,
    )

    private data class HttpResult(val status: HttpStatusCode, val body: JsonNode, val raw: String)

    /** A 201 session body, in one shape. */
    private data class Issued(val status: Int, val principalId: String, val credential: String, val expiresAt: Instant)

    private fun issuedOf(result: HttpResult) = Issued(
        result.status.value(),
        result.body.path("principalId").asText(),
        result.body.path("credential").asText(),
        CanonicalUtc.parse(result.body.path("expiresAt").asText()),
    )

    private fun post(port: Int, path: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    /**
     * The sign-in pair the exchange route requires: issue a nonce for
     * [credential]'s session, then teach the fake verifier that [token]
     * verifies to [identity] carrying exactly that nonce.
     */
    private fun prepareSignIn(app: StartedApp, credential: String, token: String, identity: VerifiedGoogleIdentity) {
        val issued = postBearer(app.port, "/api/v2/sessions/google/nonce", credential)
        assertEquals(201, issued.status.value(), "the nonce route issues a nonce for a current session, got: $issued")
        app.tokens[token] = identity.copy(nonce = issued.body.path("nonce").asText())
    }

    /** `POST /api/v2/sessions/google` with a Bearer session credential. */
    private fun exchange(port: Int, credential: String, idToken: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/sessions/google"))
            .header("Authorization", "Bearer $credential")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"idToken":"$idToken"}"""))
            .build(),
    )

    private fun postBearer(port: Int, path: String, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $credential")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    /**
     * `DELETE /api/v1/account` with an optional Bearer credential, an optional
     * body, and the JSON media type the confirmed body travels with.
     */
    private fun deleteAccount(port: Int, credential: String?, body: String?): HttpResult {
        val publisher = if (body != null) {
            HttpRequest.BodyPublishers.ofString(body)
        } else {
            HttpRequest.BodyPublishers.noBody()
        }
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/account"))
            .method("DELETE", publisher)
        credential?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        return send(builder.build())
    }

    private fun current(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/sessions/current"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    private fun putPreferences(port: Int, credential: String, json: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/preferences"))
            .header("Authorization", "Bearer $credential")
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(json))
            .build(),
    )

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val raw = response.body()
        // A 204 carries no body at all; the rest are one JSON document.
        val body = if (raw.isEmpty()) MissingNode.getInstance() else readJson(raw)
        return HttpResult(HttpStatusCode.valueOf(response.statusCode()), body, raw)
    }

    private fun readJson(body: String): JsonNode = app.phrasematch.domain.DomainJson.mapper.readTree(body)

    private fun <T> withConnection(action: (Connection) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            action(connection)
        }

    /** Every row of [sql] as strings, in column order. */
    private fun rows(sql: String, vararg values: Any?): List<List<String?>> = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                val width = result.metaData.columnCount
                val found = mutableListOf<List<String?>>()
                while (result.next()) {
                    found += (1..width).map { column -> result.getObject(column)?.toString() }
                }
                found
            }
        }
    }

    private fun rowCount(sql: String, vararg values: Any?): Int = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                assertTrue(result.next(), "the count query must answer: $sql")
                result.getInt(1)
            }
        }
    }

    /**
     * The first column of the first row, read as an instant, or `null` when
     * the row or the column is empty. `timestamptz` is read through
     * [java.time.OffsetDateTime]: the driver refuses a direct `Instant`
     * conversion for that type.
     */
    private fun storedInstant(sql: String, vararg values: Any?): Instant? = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                if (!result.next()) return@use null
                result.getObject(1, OffsetDateTime::class.java)?.toInstant()
            }
        }
    }

    /** Any stored card id: the fixture history rows hang off a real card. */
    private fun firstStoredCardId(): UUID = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id FROM card_documents ORDER BY id LIMIT 1").use { result ->
                assertTrue(result.next(), "the seeded cards must be stored")
                result.getObject("id", UUID::class.java)
            }
        }
    }

    /** The clock every instant in this suite is computed from. */
    private class FixedClock private constructor(private val now: Instant, private val zone: ZoneId) : Clock() {
        companion object {
            fun of(instant: Instant): FixedClock = FixedClock(instant, ZoneOffset.UTC)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = zone

        override fun withZone(zone: ZoneId): Clock = FixedClock(now, zone)
    }

    /** What [TestConfiguration]'s beans hand back for the current test. */
    private class TestState(
        val clock: Clock,
        val tokens: MutableMap<String, VerifiedGoogleIdentity>,
    )

    /**
     * The test-side primary beans: the fixed clock every deletion timestamp is
     * taken from, and the deterministic [GoogleTokenVerifier] the exchange
     * route resolves its tokens through. The state is handed over through the
     * companion because `SpringApplicationBuilder` takes classes, and the tests
     * of this suite run one at a time.
     */
    @Configuration
    private class TestConfiguration {

        companion object {
            @Volatile
            var state: TestState? = null
        }

        @Bean
        @Primary
        fun testSessionClock(): Clock = state!!.clock

        @Bean
        @Primary
        fun testGoogleTokenVerifier(): GoogleTokenVerifier = GoogleTokenVerifier { idToken ->
            state!!.tokens[idToken]
                ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }
    }
}