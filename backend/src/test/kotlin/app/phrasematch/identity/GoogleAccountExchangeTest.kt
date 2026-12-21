package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.http.IdentityController
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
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
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatusCode
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-159's sign-in suite on real PostgreSQL: every test drives the production
 * application — Flyway migrates the container, [SeedCards] seeds it, and the
 * v2 routes are called over real HTTP against a real Tomcat — because the
 * criteria are about the whole path from an HTTP request to stored rows.
 *
 * The verifier is replaced by a deterministic fake bean: a token string maps
 * to a [VerifiedGoogleIdentity], or to the refusal an invalid credential
 * raises. Real Google credentials stay out of CI (the ticket's out-of-scope
 * list); the claims policy those refusals stand for — wrong audience, expired,
 * unreadable token — is proven against the real signature and claims checks by
 * [GoogleTokenVerifierTest], which needs no Docker either. What this suite
 * proves is what the exchange does with a verdict: which rows it writes, which
 * rows it moves, which sessions it ends, and what it refuses to write at all.
 *
 * The criteria these cases pin:
 * - AC1 — a second sign-in for one verified subject returns a session for the
 *   original account principal id, whatever the token's display profile says,
 *   and the stored profile becomes the newest verified one;
 * - AC2 — a wrong audience, an expired credential, and an unreadable token each
 *   answer 401 and leave zero new account and session rows;
 * - AC3 — two installations linking to one subject share one account: each
 *   installation's history and preferences transfer to the account, each
 *   exchange ends only its own principal's sessions, and the account keeps the
 *   settings of whichever sign-in created it;
 * - AC4 — the submitted token appears in no stored field of any table, while
 *   the account row holds exactly what the token was verified to.
 *
 * Two further cases come from the route itself: every credential and body this
 * route cannot read is refused before any row is written, and a storage failure
 * inside the exchange's transaction rolls back the account row, the transferred
 * rows, the ended installation sessions, and the new session row together.
 *
 * The clock is fixed at an instant with a sub-microsecond fraction, so the
 * microsecond truncation PostgreSQL's `timestamptz` needs is visible in what is
 * stored and in what the wire returns. The container database is shared by the
 * suite, so every assertion about counts is scoped to the principals or the
 * provider subject its own test created.
 */
@Testcontainers
class GoogleAccountExchangeTest {

    private companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Every session in this suite is issued at this instant: the fraction
         *  is deliberately finer than a microsecond. */
        val FIXED_NOW: Instant = Instant.parse("2026-01-01T00:00:00.123456789Z")

        /** What PostgreSQL keeps of [FIXED_NOW], and what must come back. */
        val STORED_NOW: Instant = FIXED_NOW.truncatedTo(ChronoUnit.MICROS)

        /** The two preferences documents this suite writes. */
        const val PREFERENCES_A = """{"targetLanguages":["de","en"],"uiLanguage":"en"}"""
        const val PREFERENCES_B = """{"targetLanguages":["en"],"uiLanguage":"de"}"""
        const val PREFERENCES_A_TEXT = "de,en/en"
        const val PREFERENCES_B_TEXT = "en/de"
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: one subject, one stable account id ──────────────────────────────

    @Test
    fun aSecondSignInForOneSubjectReturnsTheOriginalAccountIdWithTheNewestProfile() {
        val subject = newSubject()
        val firstToken = "gh159-first-token-" + UUID.randomUUID()
        val secondToken = "gh159-second-token-" + UUID.randomUUID()
        val app = startApp(
            tokens = mapOf(
                firstToken to VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"),
                secondToken to VerifiedGoogleIdentity(subject, "rowan.w@example.com", "Rowan W. Writer"),
            ),
        )

        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val first = issuedOf(exchange(app.port, installation.credential, firstToken))

        assertEquals(201, first.status, "a verified exchange issues a session")
        assertNotEquals(installation.principalId, first.principalId, "the account principal is not the installation's")
        assertEquals(
            STORED_NOW.plus(SessionService.SESSION_TTL),
            first.expiresAt,
            "the account session lives as long as an anonymous one, from the injected clock",
        )
        assertEquals(STORED_NOW, storedInstant("SELECT created_at FROM google_accounts WHERE provider_subject = ?", subject))
        assertEquals(
            listOf(listOf(first.principalId, subject, "rowan@example.com", "Rowan Writer")),
            rows(
                "SELECT principal_id::text, provider_subject, email, display_name FROM google_accounts WHERE provider_subject = ?",
                subject,
            ),
            "the account row holds the verified subject and the profile this token asserted",
        )
        assertEquals(
            listOf(listOf(SessionService.verifierOf(first.credential))),
            rows("SELECT credential_verifier FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId),
            "the account session is stored as a verifier, like every other session",
        )
        assertEquals(STORED_NOW, storedInstant("SELECT created_at FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId))
        assertEquals(
            STORED_NOW.plus(SessionService.SESSION_TTL),
            storedInstant("SELECT expires_at FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId),
            "the stored expiry is the one the wire returned, to the microsecond",
        )
        assertEquals(200, current(app.port, first.credential).status.value(), "the new credential resolves")
        assertEquals(first.principalId, current(app.port, first.credential).body.path("principalId").asText())

        // The installation's own session went with the exchange.
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", installation.principalId),
            "the exchange ends the session it was called with",
        )
        assertEquals(401, current(app.port, installation.credential).status.value())

        // The same verified subject, a different display profile: AC1's repeat.
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val second = issuedOf(exchange(app.port, first.credential, secondToken))

        assertEquals(201, second.status, "a repeat sign-in issues a session too")
        assertEquals(first.principalId, second.principalId, "AC1: the repeat returns the original account id")
        assertNotEquals(first.credential, second.credential, "and a fresh credential")
        assertEquals(
            accountsBefore,
            rowCount("SELECT count(*) FROM google_accounts"),
            "no account row is added by a repeat, whatever the profile says",
        )
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "one subject is one account row",
        )
        assertEquals(
            listOf(listOf("rowan.w@example.com", "Rowan W. Writer")),
            rows("SELECT email, display_name FROM google_accounts WHERE provider_subject = ?", subject),
            "the display profile is refreshed from the newest verified claims",
        )
        assertEquals(200, current(app.port, second.credential).status.value(), "the new credential resolves to the account")
        assertEquals(first.principalId, current(app.port, second.credential).body.path("principalId").asText())
    }

    // ── AC2: a refused credential writes nothing ─────────────────────────────

    @Test
    fun wrongAudienceExpiredAndUnreadableCredentialsCreateNoAccountAndNoSession() {
        val subject = newSubject()
        val goodToken = "gh159-good-token-" + UUID.randomUUID()
        val wrongAudienceToken = "gh159-wrong-audience-token-" + UUID.randomUUID()
        val expiredToken = "gh159-expired-token-" + UUID.randomUUID()
        val unreadableToken = "gh159-unreadable-token-" + UUID.randomUUID()
        val app = startApp(
            tokens = mapOf(goodToken to VerifiedGoogleIdentity(subject, null, null)),
            rejections = mapOf(
                wrongAudienceToken to "the ID token's audience is not one of this deployment's client IDs",
                expiredToken to "the ID token has expired",
                unreadableToken to "the ID token is not a signed JWS token",
            ),
        )

        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        for (token in listOf(wrongAudienceToken, expiredToken, unreadableToken)) {
            val refused = exchange(app.port, installation.credential, token)
            assertEquals(401, refused.status.value(), "AC2: a refused credential is the 401 envelope, got: $refused")
            assertEquals("unauthorized", refused.body.path("code").asText(), "for $token")
            assertEquals(false, refused.body.path("retryable").asBoolean(), "the refusal is not retryable for $token")
            assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no account row for $token")
            assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "no session row for $token")
        }
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "no account exists for a subject whose every credential was refused",
        )
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "a refused exchange leaves the installation's own session current",
        )

        // The positive control: the same installation, a good credential.
        val issued = issuedOf(exchange(app.port, installation.credential, goodToken))
        assertEquals(201, issued.status)
        assertEquals(1, rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject))
    }

    // ── AC3: two installations, one account, each session rotated out ────────

    @Test
    fun twoInstallationsForOneSubjectShareOneAccountAndEachExchangeEndsOnlyItsOwnSessions() {
        val subject = newSubject()
        val aToken = "gh159-a-token-" + UUID.randomUUID()
        val bToken = "gh159-b-token-" + UUID.randomUUID()
        val identity = VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer")
        val app = startApp(tokens = mapOf(aToken to identity, bToken to identity))
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Two installations of the same person, each with its own lookups and
        // its own saved preferences.
        val a = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val b = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        store.recordLookup(LookupOwnerId(UUID.fromString(a.principalId)), cardId, "gh159-ac3-a-lookup", SourceLanguage.RU, FIXED_NOW)
        store.recordLookup(LookupOwnerId(UUID.fromString(b.principalId)), cardId, "gh159-ac3-b-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, a.credential, PREFERENCES_A).status.value())
        assertEquals(200, putPreferences(app.port, b.credential, PREFERENCES_B).status.value())

        val aSession = issuedOf(exchange(app.port, a.credential, aToken))
        assertEquals(201, aSession.status)
        val account = aSession.principalId
        assertNotEquals(a.principalId, account, "A's installation principal is not the account principal")
        assertEquals(
            401,
            current(app.port, a.credential).status.value(),
            "AC3: the exchange rotates out of the installation session it was called with",
        )

        // Ownership transfer, seen through the API: the account's history holds
        // A's lookup, and the account reads A's saved preferences.
        assertEquals(200, current(app.port, aSession.credential).status.value())
        assertTrue(
            "gh159-ac3-a-lookup" in historyPhrases(app.port, aSession.credential),
            "the account's history holds the installation's lookup: ${historyPhrases(app.port, aSession.credential)}",
        )
        assertEquals(PREFERENCES_A_TEXT, preferencesText(getPreferences(app.port, aSession.credential).body), "a new account takes the installation's settings")

        // The second installation links to the same account.
        val accountsBeforeB = rowCount("SELECT count(*) FROM google_accounts")
        val bSession = issuedOf(exchange(app.port, b.credential, bToken))

        assertEquals(201, bSession.status)
        assertEquals(account, bSession.principalId, "AC3: the second installation lands on the same account id")
        assertNotEquals(aSession.credential, bSession.credential)
        assertEquals(
            accountsBeforeB,
            rowCount("SELECT count(*) FROM google_accounts"),
            "and not on a second account row",
        )
        assertEquals(
            401,
            current(app.port, b.credential).status.value(),
            "AC3: B's installation session is rotated out too",
        )

        // Both installations' lookups are the account's now.
        val accountPhrases = historyPhrases(app.port, bSession.credential)
        assertTrue(
            listOf("gh159-ac3-a-lookup", "gh159-ac3-b-lookup").all { it in accountPhrases },
            "both transferred lookups are the account's: $accountPhrases",
        )
        assertEquals(PREFERENCES_A_TEXT, preferencesText(getPreferences(app.port, bSession.credential).body), "the account's own settings win over a second installation's")

        // Nothing is left owned by a principal that has signed in, and the
        // account holds exactly one preferences row: A's document.
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM lookup_history WHERE principal_id IN (?::uuid, ?::uuid)", a.principalId, b.principalId),
            "no history row keeps an installation owner after both sign-ins",
        )
        assertEquals(
            listOf(listOf(account, PREFERENCES_A_TEXT.substringBefore('/'), PREFERENCES_A_TEXT.substringAfter('/'))),
            rows(
                "SELECT principal_id::text, array_to_string(target_languages, ',') AS targets, ui_language FROM principal_preferences " +
                    "WHERE principal_id IN (?::uuid, ?::uuid, ?::uuid)",
                account,
                a.principalId,
                b.principalId,
            ),
            "one preferences row for the account, the installation's row dropped, nothing owned by an installation principal",
        )

        // Session rotation reaches only the calling principal: A's account
        // session survives B's sign-in, and both live sessions name the account.
        assertEquals(
            2,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account),
            "both sign-ins leave one live session for the account principal",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id IN (?::uuid, ?::uuid)", a.principalId, b.principalId),
            "and no live session for either installation principal",
        )
        assertEquals(200, current(app.port, aSession.credential).status.value(), "A's account session outlives B's sign-in")
        assertEquals(account, current(app.port, aSession.credential).body.path("principalId").asText())
        assertEquals(200, current(app.port, bSession.credential).status.value())
        assertEquals(account, current(app.port, bSession.credential).body.path("principalId").asText())
    }

    // ── AC4: the request token reaches no stored field ───────────────────────

    @Test
    fun theSubmittedGoogleTokenAppearsInNoStoredFieldOfAnyTable() {
        val sentinel = "GH159SENTINEL" + UUID.randomUUID().toString().replace("-", "") + "GOOGLEIDTOKEN"
        val subject = newSubject()
        val app = startApp(tokens = mapOf(sentinel to VerifiedGoogleIdentity(subject, "writer@example.com", "W. Riter")))

        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val issued = issuedOf(exchange(app.port, installation.credential, sentinel))
        assertEquals(201, issued.status, "the sentinel token is a valid exchange")

        assertEquals(
            listOf(listOf(issued.principalId, subject, "writer@example.com", "W. Riter")),
            rows(
                "SELECT principal_id::text, provider_subject, email, display_name FROM google_accounts WHERE provider_subject = ?",
                subject,
            ),
            "the account row holds what the token was verified to, not the token",
        )
        assertEquals(
            listOf(listOf(SessionService.verifierOf(issued.credential))),
            rows("SELECT credential_verifier FROM anonymous_sessions WHERE principal_id = ?::uuid", issued.principalId),
            "and the session row holds only the digest of the credential it issued",
        )

        val hits = storedValuesContaining(sentinel)
        assertEquals(emptyList<String>(), hits, "AC4: the submitted token appears in no stored text field: $hits")
        // The same scan does find a value this exchange did store, so the
        // emptiness above is the scan working, not the scan being blind.
        assertEquals(
            listOf("google_accounts.provider_subject"),
            storedValuesContaining(subject),
            "the scan reads the row the exchange wrote",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", installation.principalId),
            "the installation's session row went with the exchange, so no old row can carry the token either",
        )
    }

    // ── the exchange's one transaction, failed halfway through ───────────────

    @Test
    fun aStorageFailureInsideTheExchangeTransactionRollsBackEveryRowItWouldHaveTouched() {
        val subject = newSubject()
        val token = "gh159-rollback-token-" + UUID.randomUUID()
        val app = startApp(tokens = mapOf(token to VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer")))
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        store.recordLookup(LookupOwnerId(UUID.fromString(installation.principalId)), cardId, "gh159-rollback-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, installation.credential, PREFERENCES_A).status.value())
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        // The exchange's third statement — the history transfer — is made to
        // fail by removing the column it writes, inside the transaction. Then
        // every statement of that transaction has to be undone with it.
        executeDdl("ALTER TABLE lookup_history DROP COLUMN principal_id")
        try {
            val failed = exchange(app.port, installation.credential, token)
            assertEquals(503, failed.status.value(), "a storage failure is the retryable storage verdict, got: $failed")
            assertEquals("storage_failure", failed.body.path("code").asText())
            assertEquals(true, failed.body.path("retryable").asBoolean())

            assertEquals(
                0,
                rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
                "the account row rolled back with the failure",
            )
            assertEquals(
                sessionsBefore,
                rowCount("SELECT count(*) FROM anonymous_sessions"),
                "neither the deleted installation session nor the new account session took effect",
            )
            assertEquals(
                200,
                current(app.port, installation.credential).status.value(),
                "the caller's session is still current, because its delete rolled back too",
            )
            assertEquals(
                1,
                rowCount("SELECT count(*) FROM principal_preferences WHERE principal_id = ?::uuid", installation.principalId),
                "the preferences row never moved",
            )
        } finally {
            executeDdl("ALTER TABLE lookup_history ADD COLUMN principal_id uuid")
        }
    }

    // ── the route refuses what it cannot read, before writing anything ───────

    @Test
    fun anAbsentOrUnresolvableSessionCredentialIsRefusedAndWritesNothing() {
        val subject = newSubject()
        val token = "gh159-header-token-" + UUID.randomUUID()
        val app = startApp(tokens = mapOf(token to VerifiedGoogleIdentity(subject, null, null)))
        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        for (authorization in listOf(
            null, // no header at all
            token, // the Google token where a session credential belongs
            "Basic $token", // an unsupported scheme
            "Bearer", // the scheme word with no value
            "Bearer   ", // the scheme with a blank value
            "Bearer not-a-real-credential", // an unknown credential
        )) {
            val refused = exchangeWithHeader(app.port, authorization, token)
            assertEquals(401, refused.status.value(), "Authorization \"$authorization\" must be refused")
            assertEquals("unauthorized", refused.body.path("code").asText())
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "a refused credential creates no account")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "and no session")
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "the refused token never reached the verifier",
        )
        assertEquals(200, current(app.port, installation.credential).status.value(), "positive control: the real credential still resolves")
        assertEquals(201, exchange(app.port, installation.credential, token).status.value())
    }

    @Test
    fun everyBodyThisRouteCannotReadIsRefusedBeforeTheTokenIsVerified() {
        val subject = newSubject()
        val token = "gh159-body-token-" + UUID.randomUUID()
        val app = startApp(tokens = mapOf(token to VerifiedGoogleIdentity(subject, null, null)))
        val installation = issuedOf(post(app.port, "/api/v2/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        val cases = listOf(
            // a wrong or missing media type is the §4 415, whatever the body says
            Triple("""{"idToken":"some-token"}""", "text/plain", 415),
            Triple("""{"idToken":"some-token"}""", null, 415),
            // the body is one `idToken` string: the strict wire rules refuse
            // a renamed property, an extra one, a missing one, a null, nothing
            Triple("{\"token\":\"some-token\"}", "application/json", 400),
            Triple("{\"idToken\":\"some-token\",\"extra\":1}", "application/json", 400),
            Triple("{}", "application/json", 400),
            Triple("""{"idToken":null}""", "application/json", 400),
            Triple("", "application/json", 400),
            // blank and over-long tokens are refused here, not by the verifier:
            // the fake verifier's unknown-token refusal is 401, so a 400 below
            // is this route's own check having run first
            Triple("""{"idToken":""}""", "application/json", 400),
            Triple("""{"idToken":"   "}""", "application/json", 400),
            Triple("""{"idToken":"${"a".repeat(IdentityController.MAX_ID_TOKEN_CHARACTERS + 1)}"}""", "application/json", 400),
        )
        for ((body, contentType, expected) in cases) {
            val refused = exchangeBody(app.port, "Bearer ${installation.credential}", contentType, body)
            assertEquals(expected, refused.status.value(), "body \"$body\" as $contentType must answer $expected, got: $refused")
            assertEquals(
                if (expected == 415) "unsupported_media_type" else "invalid_request",
                refused.body.path("code").asText(),
                "for body \"$body\"",
            )
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no refused body wrote an account row")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "and no session row")

        // The cap and the media-type rule are not stricter than they claim.
        // A maximal token reaches the verifier, which refuses an unknown token
        // with 401 — so the 400 on one character more was this route's own cap.
        val maximalBody = """{"idToken":"${"b".repeat(IdentityController.MAX_ID_TOKEN_CHARACTERS)}"}"""
        val maximal = exchangeBody(app.port, "Bearer ${installation.credential}", "application/json", maximalBody)
        assertEquals(401, maximal.status.value(), "a maximal token is read by the route and refused by the verifier")
        assertEquals("unauthorized", maximal.body.path("code").asText())
        assertEquals(
            201,
            exchangeBody(
                app.port,
                "Bearer ${installation.credential}",
                "application/json; charset=UTF-8",
                """{"idToken":"$token"}""",
            ).status.value(),
            "a concrete JSON type with a parameter is accepted",
        )
        assertEquals(accountsBefore + 1, rowCount("SELECT count(*) FROM google_accounts"), "and that last exchange did create the account")
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** A provider subject of its own, so each test's account assertions cannot
     *  be disturbed by another test's rows in the shared container database. */
    private fun newSubject(): String = "gh159-subject-" + UUID.randomUUID()

    /**
     * Starts the production application against the test container on an
     * ephemeral port, with [TestConfiguration] supplying the fixed clock and
     * the deterministic fake verifier for this test's tokens.
     */
    private fun startApp(
        tokens: Map<String, VerifiedGoogleIdentity>,
        rejections: Map<String, String> = emptyMap(),
    ): StartedApp {
        TestConfiguration.state = TestState(FixedClock.of(FIXED_NOW), tokens, rejections)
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
        return StartedApp(context, (context as ServletWebServerApplicationContext).webServer.port)
    }

    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private data class HttpResult(val status: HttpStatusCode, val body: JsonNode)

    /** A 201 session body, or the session a creation returned, in one shape. */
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

    /** `POST /api/v2/sessions/google` with a Bearer session credential. */
    private fun exchange(port: Int, credential: String, idToken: String): HttpResult =
        exchangeBody(port, "Bearer $credential", "application/json", """{"idToken":"$idToken"}""")

    private fun exchangeWithHeader(port: Int, authorization: String?, idToken: String): HttpResult =
        exchangeBody(port, authorization, "application/json", """{"idToken":"$idToken"}""")

    /** The exchange route with a chosen Authorization header, Content-Type, and body. */
    private fun exchangeBody(port: Int, authorization: String?, contentType: String?, body: String?): HttpResult {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/sessions/google"))
            .POST(HttpRequest.BodyPublishers.ofString(body.orEmpty()))
        authorization?.let { builder.header("Authorization", it) }
        contentType?.let { builder.header("Content-Type", it) }
        return send(builder.build())
    }

    private fun current(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/sessions/current"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    private fun getHistory(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/history"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    /** The phrases one page of a principal's history holds. */
    private fun historyPhrases(port: Int, credential: String): List<String> =
        getHistory(port, credential).body.path("items").map { it.path("phrase").asText() }

    private fun getPreferences(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v2/preferences"))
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

    /** The preferences document as one comparable string: `targets/ui`. */
    private fun preferencesText(body: JsonNode): String =
        body.path("targetLanguages").joinToString(",") { it.asText() } + "/" + body.path("uiLanguage").asText()

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return HttpResult(HttpStatusCode.valueOf(response.statusCode()), readJson(response.body()))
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
     * The first column of the first row, read as an instant. `timestamptz` is
     * read through [java.time.OffsetDateTime]: the driver refuses a direct
     * `Instant` conversion for that type.
     */
    private fun storedInstant(sql: String, vararg values: Any?): Instant? = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                if (result.next()) result.getObject(1, OffsetDateTime::class.java)?.toInstant() else null
            }
        }
    }

    private fun executeDdl(sql: String) = withConnection { connection ->
        connection.createStatement().use { statement -> statement.execute(sql) }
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

    /**
     * Every `locus` in the public schema whose text column carries [needle]:
     * one probe per text column of every table, `flyway_schema_history` aside.
     *
     * The scan covers the types a token could land in — `text` and
     * `character varying`. It does not cover `jsonb` or `text[]` values, which
     * this exchange writes nowhere, nor `uuid` columns, which cannot hold a
     * Google token.
     */
    private fun storedValuesContaining(needle: String): List<String> {
        val columns: List<Pair<String, String>> = withConnection { connection ->
            connection.prepareStatement(
                "SELECT table_name, column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'public' AND data_type IN ('text', 'character varying') " +
                    "AND table_name <> 'flyway_schema_history' " +
                    "ORDER BY table_name, column_name",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val found = mutableListOf<Pair<String, String>>()
                    while (result.next()) {
                        found += result.getString("table_name") to result.getString("column_name")
                    }
                    found
                }
            }
        }
        assertTrue(columns.isNotEmpty(), "the schema must expose text columns to scan")
        return withConnection { connection ->
            columns.flatMap { column ->
                // The locus is a literal, not a parameter: PostgreSQL cannot
                // infer the type of an untyped placeholder in the select list.
                val locus = "${column.first}.${column.second}"
                val sql = "SELECT '$locus' AS locus FROM \"${column.first}\" WHERE \"${column.second}\" LIKE ?"
                val hits = mutableListOf<String>()
                connection.prepareStatement(sql).use { statement ->
                    statement.setString(1, "%$needle%")
                    statement.executeQuery().use { result ->
                        while (result.next()) {
                            hits += result.getString("locus")
                        }
                    }
                }
                hits
            }
        }
    }

    /** The clock every session in this suite is issued at. */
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
        val tokens: Map<String, VerifiedGoogleIdentity>,
        val rejections: Map<String, String>,
    )

    /**
     * The test-side primary beans: the fixed clock the issued expiries are
     * computed from, and the deterministic [GoogleTokenVerifier] the exchange
     * route resolves its token through.
     *
     * The fake receives the token string exactly as the route received it —
     * which is what makes AC4's scan mean something — and answers it with the
     * identity or the refusal this test declared. The state is handed over
     * through the companion because `SpringApplicationBuilder` takes classes,
     * and the tests of this suite run one at a time.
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
            val current = state!!
            current.rejections[idToken]?.let { reason -> throw GoogleTokenRejectedException(reason) }
            current.tokens[idToken]
                ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }
    }
}
