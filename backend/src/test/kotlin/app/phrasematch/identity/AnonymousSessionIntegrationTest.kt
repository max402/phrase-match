package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-155's anonymous-session suite on real PostgreSQL: every test drives the
 * production application — Flyway migrates the container, [SeedCards] seeds
 * it, and the session routes are called over real HTTP against a real Tomcat —
 * because the criteria are about the whole path from an HTTP request to a
 * stored row and back.
 *
 * - AC1: two creations resolve to two different installation principals,
 *   through the create route and the current route alike.
 * - AC2: the credential returned to the caller appears in no stored field —
 *   the database is read directly, every column of every session row is
 *   inspected, and the verifier the row does carry is the SHA-256 of the
 *   credential.
 * - AC3: an unknown credential and an expired credential each answer 401 on
 *   the current route. Expiry is driven by an injected [MutableClock], so the
 *   test moves time past the TTL instead of waiting for it.
 * - AC4: one application restart against the same database — the first
 *   context is closed and a second one started — and the session created
 *   before the restart still resolves to the same principal.
 *
 * Two further cases come from the PR #201 review and pin the boundaries the
 * session routes must not blur: the session routes sit behind the same
 * [app.phrasematch.http.ApiRequestGuard] as every other API route, so a
 * disallowed origin
 * is refused before a session is issued or resolved; and the `Bearer` scheme
 * is required, so a valid credential presented bare or under another scheme
 * gets the same 401 as an unknown one.
 */
@Testcontainers
class AnonymousSessionIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Fixed instants the clock tests start from, far from any real time. */
        private val FIXED_NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: two creations, two principals ───────────────────────────────────

    @Test
    fun twoCreationsResolveToDifferentPrincipalIds() {
        val app = startApp()

        val first = create(app.port)
        val second = create(app.port)

        assertEquals(201, first.status.value(), "creation answers 201 with the credential")
        assertEquals(201, second.status.value())

        assertNotEquals(
            first.body.path("principalId").asText(),
            second.body.path("principalId").asText(),
            "two anonymous creations must be two distinct installation principals",
        )
        assertNotEquals(first.body.path("credential").asText(), second.body.path("credential").asText())

        for (issued in listOf(first, second)) {
            val current = current(app.port, issued.body.path("credential").asText())
            assertEquals(200, current.status.value(), "a freshly issued credential must resolve")
            assertEquals(
                issued.body.path("principalId").asText(),
                current.body.path("principalId").asText(),
                "each credential must resolve to its own principal",
            )
        }
    }

    // ── AC2: the credential is absent from stored fields ─────────────────────

    @Test
    fun storedSessionFieldsDoNotContainTheReturnedCredential() {
        val app = startApp()
        val issued = create(app.port)
        val credential = issued.body.path("credential").asText()
        val principalId = issued.body.path("principalId").asText()

        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM anonymous_sessions").use { result ->
                    val columns = (1..result.metaData.columnCount).map { result.metaData.getColumnName(it) }
                    val found = mutableListOf<List<String>>()
                    while (result.next()) {
                        found += columns.map { result.getString(it) }
                    }
                    assertTrue(found.isNotEmpty(), "the created session must be stored")
                    val row = found.single { it.contains(principalId) }
                    // No stored field anywhere holds the credential, and the
                    // field that names the session's secret holds its digest.
                    for (value in row) {
                        assertTrue(
                            !value.contains(credential),
                            "a stored session field must not contain the credential: \"$value\"",
                        )
                    }
                    val verifierIndex = columns.indexOf("credential_verifier")
                    assertTrue(verifierIndex >= 0, "the session row must carry a verifier column")
                    assertEquals(
                        SessionService.verifierOf(credential),
                        row[verifierIndex],
                        "the stored verifier must be the SHA-256 digest of the credential",
                    )
                    assertNotNull(row[columns.indexOf("principal_id")])
                }
            }
        }
    }

    // ── AC3: unknown and expired credentials each answer 401 ─────────────────

    @Test
    fun unknownCredentialAnswersUnauthorized() {
        val app = startApp()
        create(app.port)

        for (credential in listOf("not-a-real-credential", "", "0123456789abcdef")) {
            val refused = current(app.port, credential)
            assertEquals(401, refused.status.value(), "unknown credential \"$credential\" must be refused")
            assertEquals("unauthorized", refused.body.path("code").asText(), "the refusal is the unauthorized envelope")
        }

        val headerless = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/sessions/current"))
            .GET()
            .build()
        val refused = http.send(headerless, HttpResponse.BodyHandlers.ofString())
        assertEquals(401, refused.statusCode(), "a missing Authorization header must be refused")
        assertEquals("unauthorized", readJson(refused.body()).path("code").asText())
    }

    @Test
    fun expiredCredentialAnswersUnauthorizedOnceTheInjectedClockPassesTheExpiry() {
        val clock = MutableClock(FIXED_NOW)
        val app = startApp(clock = clock)

        val issued = create(app.port)
        val credential = issued.body.path("credential").asText()
        val expiresAt = CanonicalUtc.parse(issued.body.path("expiresAt").asText())

        // Deterministic expiry: the issued session is current at the fixed
        // instant, and its expiry is exactly the TTL past that instant.
        assertEquals(200, current(app.port, credential).status.value())
        assertEquals(FIXED_NOW.plus(SessionService.SESSION_TTL), expiresAt)

        clock.advanceBy(SessionService.SESSION_TTL.plusSeconds(1))

        val expired = current(app.port, credential)
        assertEquals(401, expired.status.value(), "an expired credential must be refused")
        assertEquals("unauthorized", expired.body.path("code").asText())
    }

    // ── AC4: a restart against the same database keeps the session ───────────

    @Test
    fun sessionSurvivesOneRestartAgainstTheSameDatabase() {
        val first = startApp()
        val issued = create(first.port)
        val credential = issued.body.path("credential").asText()
        val principalId = issued.body.path("principalId").asText()
        val expiresAt = issued.body.path("expiresAt").asText()

        // One application restart: the process's context goes down, a new one
        // comes up against the same container database.
        first.context.close()
        startedApps.remove(first.context)
        val second = startApp()

        val current = current(second.port, credential)
        assertEquals(200, current.status.value(), "a still-current session must survive a restart")
        assertEquals(principalId, current.body.path("principalId").asText(), "and resolve to the same principal")
        assertEquals(expiresAt, current.body.path("expiresAt").asText(), "with its original expiry")
    }

    // ── Review (PR #201): the session routes sit behind the request guard ────

    @Test
    fun disallowedOriginIsRefusedBeforeSessionIssuanceAndResolution() {
        val app = startApp()
        val issued = create(app.port)
        val credential = issued.body.path("credential").asText()
        val rowsBefore = countStoredSessions()

        val refusedCreate = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/sessions/anonymous"))
                .header("Origin", "http://example.com")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(403, refusedCreate.statusCode(), "a disallowed Origin on the creation route must be refused")
        assertEquals("forbidden_origin", readJson(refusedCreate.body()).path("code").asText())
        assertEquals(
            rowsBefore,
            countStoredSessions(),
            "the refused creation must not issue a session: the guard answers before the controller runs",
        )

        val refusedCurrent = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/sessions/current"))
                .header("Origin", "http://example.com")
                .header("Authorization", "Bearer $credential")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(403, refusedCurrent.statusCode(), "a disallowed Origin is refused even with a valid credential")
        assertEquals("forbidden_origin", readJson(refusedCurrent.body()).path("code").asText())

        // The positive control: this service's own origin passes the same guard.
        val ownOrigin = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/sessions/anonymous"))
            .header("Origin", "http://127.0.0.1:${app.port}")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val created = http.send(ownOrigin, HttpResponse.BodyHandlers.ofString())
        assertEquals(201, created.statusCode(), "a request from this service's own origin must be accepted")
    }

    // ── Review (PR #201): the Bearer scheme is required ──────────────────────

    @Test
    fun aCredentialWithoutTheBearerSchemeOrWithAnotherSchemeIsRefused() {
        val app = startApp()
        val credential = create(app.port).body.path("credential").asText()

        val variants = listOf(
            credential, // a valid credential presented bare
            "Basic $credential", // a valid credential under an unsupported scheme
            "Bearer", // the scheme word with no separator or value
            "Bearer   ", // the scheme with a blank value
        )
        for (authorization in variants) {
            val refused = currentWithHeader(app.port, authorization)
            assertEquals(401, refused.status.value(), "Authorization \"$authorization\" must be refused")
            assertEquals("unauthorized", refused.body.path("code").asText(), "the refusal is the unauthorized envelope")
        }

        assertEquals(200, current(app.port, credential).status.value(), "the scheme-correct header still resolves")
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /**
     * Starts the production application against the test container on an
     * ephemeral port, optionally with [MutableTimeConfiguration] supplying a
     * primary clock so expiry is deterministic.
     */
    private fun startApp(clock: MutableClock? = null): StartedApp {
        if (clock != null) MutableTimeConfiguration.clock = clock
        val sources = if (clock == null) {
            arrayOf(PhraseMatchApplication::class.java)
        } else {
            arrayOf(PhraseMatchApplication::class.java, MutableTimeConfiguration::class.java)
        }
        // Command-line arguments, not builder `.properties(...)`: those are
        // *default* properties, which the packaged application.yml outranks —
        // the run would silently target the compose database instead of the
        // container. Command-line arguments outrank every config file.
        val context = SpringApplicationBuilder(*sources)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            )
        startedApps += context
        val port = (context as ServletWebServerApplicationContext).webServer!!.port
        return StartedApp(context, port)
    }

    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private data class HttpResult(val status: org.springframework.http.HttpStatusCode, val body: JsonNode)

    private fun create(port: Int): HttpResult {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/anonymous"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        return send(request)
    }

    private fun current(port: Int, credential: String): HttpResult {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/current"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build()
        return send(request)
    }

    private fun currentWithHeader(port: Int, authorization: String): HttpResult {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/current"))
            .header("Authorization", authorization)
            .GET()
            .build()
        return send(request)
    }

    /** How many session rows the shared container database holds right now. */
    private fun countStoredSessions(): Int =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM anonymous_sessions").use { result ->
                    assertTrue(result.next(), "the session count query must answer")
                    result.getInt(1)
                }
            }
        }

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return HttpResult(
            org.springframework.http.HttpStatusCode.valueOf(response.statusCode()),
            readJson(response.body()),
        )
    }

    private fun readJson(body: String): JsonNode =
        app.phrasematch.domain.DomainJson.mapper.readTree(body)

    /**
     * The test-side primary clock: [SessionTimeConfiguration]'s system clock
     * steps aside for it, and the test moves time by hand.
     */
    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = MutableClock(now.atZone(zone).toInstant())

        override fun instant(): Instant = now

        fun advanceBy(duration: Duration) {
            now = now.plus(duration)
        }
    }

    /**
     * Supplies the [MutableClock] as the primary `Clock` bean. The instance is
     * handed over through the companion because `SpringApplicationBuilder`
     * takes classes, and this suite's tests run one at a time.
     */
    @Configuration
    private class MutableTimeConfiguration {
        companion object {
            @Volatile
            lateinit var clock: MutableClock
        }

        @Bean
        @Primary
        fun testSessionClock(): Clock = clock
    }
}
