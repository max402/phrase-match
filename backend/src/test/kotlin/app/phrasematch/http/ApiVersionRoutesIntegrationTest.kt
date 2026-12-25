package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #288's route-version suite on real PostgreSQL, set up like
 * [app.phrasematch.identity.AnonymousSessionIntegrationTest]: Flyway migrates
 * the container, [app.phrasematch.storage.SeedCards] seeds it, and the
 * production application answers real HTTP requests against a real Tomcat.
 * The criteria are about where the routes are served, so each one drives the
 * real mappings — the moved tree answers under `/api/v1`, and its old
 * `/api/v2` spelling answers 404 because nothing is mapped there any more
 * (no alias, no redirect: nothing was released).
 *
 * - AC1 (`sessionRoutesAreServedOnlyUnderV1`): the session routes are served
 *   under `/api/v1/sessions` — anonymous creation answers 201 with the three
 *   issued fields, the current route resolves the issued credential — and the
 *   old `/api/v2/sessions/anonymous` spelling answers 404.
 * - AC2 (`preferencesAreServedOnlyUnderV1`): `GET /api/v1/preferences` with a
 *   session answers 200, a `PUT /api/v1/preferences` stores and answers with
 *   the submitted document, and the old `GET /api/v2/preferences` answers 404.
 * - AC3 (`adminTreeUnderV1NeedsAnAdministrator`): in PoC mode the
 *   administration tree `/api/v1/admin` is administrator-only in every mode —
 *   `GET /api/v1/admin/cards` answers 401 `unauthorized` without a
 *   credential and 403 `admin_required` with an anonymous session.
 */
@Testcontainers
class ApiVersionRoutesIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: the session routes are served only under /api/v1 ────────────────

    @Test
    fun sessionRoutesAreServedOnlyUnderV1() {
        val app = startApp()

        val created = post(app.port, "/api/v1/sessions/anonymous")
        assertEquals(201, created.statusCode, "the v1 creation route answers 201")
        assertFalse(created.body.path("principalId").asText().isBlank(), "the issued body carries its principal")
        assertFalse(created.body.path("credential").asText().isBlank(), "the issued body carries its credential")
        assertFalse(created.body.path("expiresAt").asText().isBlank(), "the issued body carries its expiry")

        val current = get(app.port, "/api/v1/sessions/current", bearer(created.body.path("credential").asText()))
        assertEquals(200, current.statusCode, "the v1 current route resolves the issued credential")
        assertEquals(
            created.body.path("principalId").asText(),
            current.body.path("principalId").asText(),
            "the current route resolves to the issuing principal",
        )

        // The old spelling is served by nothing: no alias, no redirect.
        assertEquals(404, post(app.port, "/api/v2/sessions/anonymous").statusCode)
        assertEquals(404, get(app.port, "/api/v2/sessions/current").statusCode)
    }

    // ── AC2: the preferences routes are served only under /api/v1 ────────────

    @Test
    fun preferencesAreServedOnlyUnderV1() {
        val app = startApp()
        val credential = post(app.port, "/api/v1/sessions/anonymous")
            .body.path("credential").asText()

        val defaults = get(app.port, "/api/v1/preferences", bearer(credential))
        assertEquals(200, defaults.statusCode, "the v1 preferences route answers a session with the defaults")
        assertEquals("en", defaults.body.path("uiLanguage").asText())
        assertEquals(
            listOf("de", "en"),
            defaults.body.path("targetLanguages").map { it.asText() },
            "an unsaved principal reads the approved defaults",
        )

        // A distinct submitted document comes back stored, through the v1 route.
        val submitted = """{"targetLanguages":["en"],"uiLanguage":"de"}"""
        val stored = put(app.port, "/api/v1/preferences", bearer(credential), submitted)
        assertEquals(200, stored.statusCode, "the v1 PUT stores the submitted preferences")
        assertEquals("de", stored.body.path("uiLanguage").asText())
        assertEquals(listOf("en"), stored.body.path("targetLanguages").map { it.asText() })

        val reread = get(app.port, "/api/v1/preferences", bearer(credential))
        assertEquals(200, reread.statusCode)
        assertEquals("de", reread.body.path("uiLanguage").asText())
        assertEquals(listOf("en"), reread.body.path("targetLanguages").map { it.asText() })

        // The old spelling is served by nothing.
        assertEquals(404, get(app.port, "/api/v2/preferences", bearer(credential)).statusCode)
    }

    // ── AC3: the administration tree under /api/v1 needs an administrator ────

    @Test
    fun adminTreeUnderV1NeedsAnAdministrator() {
        val app = startApp(mode = "poc")

        val headerless = get(app.port, "/api/v1/admin/cards")
        assertEquals(401, headerless.statusCode, "the administration tree needs authentication in every mode")
        assertEquals("unauthorized", headerless.body.path("code").asText())

        val anonymous = post(app.port, "/api/v1/sessions/anonymous")
        val credential = anonymous.body.path("credential").asText()
        val refused = get(app.port, "/api/v1/admin/cards", bearer(credential))
        assertEquals(403, refused.statusCode, "an anonymous session holds no administrator grant")
        assertEquals("admin_required", refused.body.path("code").asText())
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /**
     * Starts the production application against the test container on an
     * ephemeral port, optionally with an explicit development mode so the
     * administration tree's rule is exercised under the named mode rather
     * than the unset default.
     */
    private fun startApp(mode: String? = null): StartedApp {
        val modeArgument = mode?.let { "--phrasematch.development.mode=$it" }
        val arguments = listOfNotNull(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            modeArgument,
        ).toTypedArray()
        // Command-line arguments outrank every config file, so the run targets
        // the container database the way the other identity suites target it.
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(*arguments)
        startedApps += context
        val port = (context as ServletWebServerApplicationContext).webServer!!.port
        return StartedApp(context, port)
    }

    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private fun bearer(credential: String): String = "Bearer $credential"

    private fun post(port: Int, path: String): Response {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        return send(request)
    }

    private fun get(port: Int, path: String, authorization: String? = null): Response {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        if (authorization != null) builder.header("Authorization", authorization)
        return send(builder.GET().build())
    }

    private fun put(port: Int, path: String, authorization: String, body: String): Response {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Authorization", authorization)
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return send(request)
    }

    private class Response(val statusCode: Int, val body: JsonNode)

    private fun send(request: HttpRequest): Response {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Response(
            response.statusCode(),
            app.phrasematch.domain.DomainJson.mapper.readTree(response.body()),
        )
    }
}