package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-156's principal-scoped data suite on real PostgreSQL: every test drives
 * the production application — Flyway migrates the container, the
 * principal-scoped routes are called over real HTTP against a real Tomcat,
 * and the fixture history
 * is written through the durable-job history write interface
 * ([PrincipalDataStore.recordLookup]) — because the criteria are about the
 * whole path from a Bearer credential to a stored, owner-scoped row and back.
 *
 * - AC1: interleaved A and B history rows return only A's rows over both
 *   pages, and A's `nextBefore` is derived from A's own ids.
 * - AC2: a cursor copied from B's history does not expose a B row.
 * - AC3: a preference update changes only the authenticated principal's
 *   row; the other principal keeps seeing its own (default) preferences.
 * - AC4: the migration test asserts the selected fate of the legacy row —
 *   the shared PoC history stays unowned (`principal_id` NULL) and visible
 *   on the local v1 path only, never to a v2 principal.
 * - Reverse isolation: the v1 local PoC path returns only the legacy,
 *   unowned rows even when principal-owned rows interleave with them, and
 *   its `nextBefore` is derived from the legacy rows alone.
 *
 * The routes bind the principal from the session: a final case pins that
 * every principal-scoped data route answers 401 without a resolvable credential.
 */
@Testcontainers
class PrincipalDataIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Fixed instants the fixture lookups are recorded at. */
        private val FIXED_LOOKUP_AT: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: interleaved history, only the owner's rows over both pages ──────

    @Test
    fun interleavedFixtureReturnsOnlyTheOwnersRowsOverBothPages() {
        val app = startApp()
        val a = createSession(app.port)
        val b = createSession(app.port)
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Interleaved A and B lookups, recorded through the history write
        // interface the durable jobs will use.
        val fixture = listOf(
            Triple(a.principalId, "gh156-ac1-a1", 1),
            Triple(b.principalId, "gh156-ac1-b1", 2),
            Triple(a.principalId, "gh156-ac1-a2", 3),
            Triple(b.principalId, "gh156-ac1-b2", 4),
            Triple(a.principalId, "gh156-ac1-a3", 5),
        )
        for ((principalId, phrase, _) in fixture) {
            store.recordLookup(LookupOwnerId(principalId), cardId, phrase, SourceLanguage.RU, FIXED_LOOKUP_AT)
        }
        val idsById = storedIdsByPhrase(fixture.map { it.second })
        val aIds = fixture.filter { it.first == a.principalId }.map { idsById.getValue(it.second) }.toSet()
        val bIds = fixture.filter { it.first == b.principalId }.map { idsById.getValue(it.second) }.toSet()

        // Page one of A's history: only A's two newest rows, and the cursor
        // that continues the walk is A's own second id — derived from A's
        // rows alone, never one of B's interleaved ids.
        val first = getHistory(app.port, a.credential, "limit=2")
        assertEquals(200, first.status.value())
        val firstPhrases = first.body.path("items").map { it.path("phrase").asText() }
        assertEquals(listOf("gh156-ac1-a3", "gh156-ac1-a2"), firstPhrases, "page one holds only A's newest rows")
        val nextBefore = first.body.path("nextBefore").asText()
        assertEquals(
            idsById.getValue("gh156-ac1-a2").toString(),
            nextBefore,
            "nextBefore must be A's own id, not a B id interleaved with it",
        )
        assertTrue(nextBefore.toLong() in aIds, "nextBefore is derived from A's rows only")
        assertTrue(nextBefore.toLong() !in bIds, "nextBefore is never one of B's ids")

        // Page two continues the same owner-scoped walk: A's oldest row,
        // then the explicit end.
        val second = getHistory(app.port, a.credential, "limit=2&before=$nextBefore")
        assertEquals(200, second.status.value())
        val secondPhrases = second.body.path("items").map { it.path("phrase").asText() }
        assertEquals(listOf("gh156-ac1-a1"), secondPhrases, "page two holds A's oldest row and nothing else")
        assertTrue(second.body.path("nextBefore").isNull, "the walk ends explicitly at A's last row")

        // Over both pages, only A's rows: every id and every phrase is A's.
        val walkedPhrases = firstPhrases + secondPhrases
        val aPhrases = fixture.filter { it.first == a.principalId }.map { it.second }.toSet()
        val bPhrases = fixture.filter { it.first == b.principalId }.map { it.second }.toSet()
        assertEquals(aPhrases, walkedPhrases.toSet(), "both pages together return exactly A's rows")
        assertTrue(walkedPhrases.none { it in bPhrases }, "no B row appears on either page")
        val allIds = (first.body.path("items") + second.body.path("items")).map { it.path("id").asLong() }
        assertTrue(allIds.all { it in aIds }, "every returned id is one of A's own history ids")
    }

    // ── AC2: a cursor copied from B exposes no B row ─────────────────────────

    @Test
    fun aCursorCopiedFromTheOtherPrincipalDoesNotExposeItsRow() {
        val app = startApp()
        val a = createSession(app.port)
        val b = createSession(app.port)
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val fixture = listOf(
            Triple(a.principalId, "gh156-ac2-a1", 1),
            Triple(b.principalId, "gh156-ac2-b1", 2),
            Triple(a.principalId, "gh156-ac2-a2", 3),
            Triple(b.principalId, "gh156-ac2-b2", 4),
        )
        for ((principalId, phrase, _) in fixture) {
            store.recordLookup(LookupOwnerId(principalId), cardId, phrase, SourceLanguage.RU, FIXED_LOOKUP_AT)
        }
        val idsById = storedIdsByPhrase(fixture.map { it.second })

        // A copies a cursor from B's own history — B's newer row id, which
        // sits above B's older row. An unscoped walk below that cursor would
        // return B's older row; the owner predicate must refuse it.
        val bCursor = idsById.getValue("gh156-ac2-b2")
        val scoped = getHistory(app.port, a.credential, "before=$bCursor")
        assertEquals(200, scoped.status.value())
        val phrases = scoped.body.path("items").map { it.path("phrase").asText() }
        assertEquals(
            listOf("gh156-ac2-a2", "gh156-ac2-a1"),
            phrases,
            "the cursor filters A's rows only; B's older row below the same cursor stays invisible",
        )
        assertTrue(
            phrases.none { it.startsWith("gh156-ac2-b") },
            "a cursor copied from B must not expose a B row",
        )
    }

    // ── Reverse isolation: the v1 path never sees principal-owned rows ───────

    @Test
    fun theV1HistoryPathReturnsOnlyLegacyRowsAmongInterleavedPrincipalRows() {
        val app = startApp()
        val a = createSession(app.port)
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Legacy shared-PoC rows (unowned, the way the running PoC wrote
        // them) interleaved with A's principal-owned rows in insertion
        // order, so legacy and principal ids genuinely interleave.
        insertLegacyHistoryRow(cardId, "gh156-v1-legacy-1")
        store.recordLookup(LookupOwnerId(a.principalId), cardId, "gh156-v1-a1", SourceLanguage.RU, FIXED_LOOKUP_AT)
        insertLegacyHistoryRow(cardId, "gh156-v1-legacy-2")
        store.recordLookup(LookupOwnerId(a.principalId), cardId, "gh156-v1-a2", SourceLanguage.RU, FIXED_LOOKUP_AT)
        insertLegacyHistoryRow(cardId, "gh156-v1-legacy-3")

        val idsById = storedIdsByPhrase(
            listOf("gh156-v1-legacy-1", "gh156-v1-legacy-2", "gh156-v1-legacy-3", "gh156-v1-a1", "gh156-v1-a2"),
        )
        val legacyIds = listOf("gh156-v1-legacy-1", "gh156-v1-legacy-2", "gh156-v1-legacy-3")
            .map { idsById.getValue(it) }.toSet()
        val aIds = listOf("gh156-v1-a1", "gh156-v1-a2").map { idsById.getValue(it) }.toSet()

        // The initial v1 page, session-less: the two newest *legacy* rows —
        // an unscoped query would surface A's newest rows among them.
        val first = getV1History(app.port, "limit=2")
        assertEquals(200, first.statusCode())
        val firstPhrases = readJson(first.body()).path("items").map { it.path("phrase").asText() }
        assertEquals(
            listOf("gh156-v1-legacy-3", "gh156-v1-legacy-2"),
            firstPhrases,
            "the v1 initial page returns only legacy rows",
        )

        // The cursor is derived from legacy rows alone: the second-newest
        // legacy id, never one of A's interleaved ids.
        val cursor = readJson(first.body()).path("nextBefore").asText()
        assertEquals(idsById.getValue("gh156-v1-legacy-2").toString(), cursor)
        assertTrue(cursor.toLong() in legacyIds, "nextBefore is one of the legacy ids")
        assertTrue(cursor.toLong() !in aIds, "nextBefore is never one of A's interleaved ids")

        // The cursor-based v1 page: legacy rows only, and the walk ends.
        val second = getV1History(app.port, "limit=2&before=$cursor")
        assertEquals(200, second.statusCode())
        val secondBody = readJson(second.body())
        assertEquals(
            listOf("gh156-v1-legacy-1"),
            secondBody.path("items").map { it.path("phrase").asText() },
            "the v1 cursor page returns only legacy rows",
        )
        assertTrue(secondBody.path("nextBefore").isNull, "the v1 walk ends explicitly at the last legacy row")

        // The reverse of AC2's cursor copy: a cursor taken from A's history
        // still exposes no A row on the v1 path.
        val withACursor = getV1History(app.port, "before=${idsById.getValue("gh156-v1-a2")}")
        assertEquals(200, withACursor.statusCode())
        assertEquals(
            listOf("gh156-v1-legacy-2", "gh156-v1-legacy-1"),
            readJson(withACursor.body()).path("items").map { it.path("phrase").asText() },
            "even under a principal's cursor the v1 path returns only legacy rows",
        )
    }

    // ── AC3: a preference update changes only its principal's row ────────────

    @Test
    fun aPreferenceUpdateChangesOnlyTheAuthenticatedPrincipalRow() {
        val app = startApp()
        val a = createSession(app.port)
        val b = createSession(app.port)

        // B, who has never saved, reads the approved defaults.
        val bDefaults = getPreferences(app.port, b.credential)
        assertEquals(200, bDefaults.status.value())
        assertEquals(
            """{"targetLanguages":["de","en"],"uiLanguage":"en"}""",
            bDefaults.body.toString(),
            "a principal without a stored row reads the approved defaults",
        )

        // A updates its targets and UI language; the answer is what A stored.
        val updated = putPreferences(app.port, a.credential, """{"targetLanguages":["en"],"uiLanguage":"fr"}""")
        assertEquals(200, updated.status.value())
        assertEquals(
            """{"targetLanguages":["en"],"uiLanguage":"fr"}""",
            updated.body.toString(),
            "the update answers with the stored result",
        )

        // A reads back its own update; B still sees its own preferences.
        val aRead = getPreferences(app.port, a.credential)
        assertEquals(
            """{"targetLanguages":["en"],"uiLanguage":"fr"}""",
            aRead.body.toString(),
            "A reads back the preferences it saved",
        )
        val bAfter = getPreferences(app.port, b.credential)
        assertEquals(
            """{"targetLanguages":["de","en"],"uiLanguage":"en"}""",
            bAfter.body.toString(),
            "B still sees its own preferences after A's update",
        )

        // At the storage level, A's update wrote exactly one row — A's — and
        // B's later update touched only B's row.
        val afterA = storedPreferenceOwners()
        assertEquals(listOf(a.principalId).sorted(), afterA, "A's update created only A's preferences row")

        // A saves a different document. The upsert must rewrite A's existing
        // row rather than insert a second one.
        val rewritten = putPreferences(app.port, a.credential, """{"targetLanguages":["de"],"uiLanguage":"en"}""")
        assertEquals(200, rewritten.status.value())
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            rewritten.body.toString(),
            "A's rewrite answers with the stored result",
        )
        val aRewritten = getPreferences(app.port, a.credential)
        assertEquals(200, aRewritten.status.value())
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            aRewritten.body.toString(),
            "A reads back the second document it saved",
        )
        assertEquals(
            listOf(a.principalId).sorted(),
            storedPreferenceOwners(),
            "A's rewrite left exactly one preferences row, still A's",
        )

        putPreferences(app.port, b.credential, """{"targetLanguages":["de"],"uiLanguage":"de"}""")
        assertEquals(
            listOf(a.principalId, b.principalId).sorted(),
            storedPreferenceOwners(),
            "both principals now hold their own row",
        )
        val aStill = getPreferences(app.port, a.credential)
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            aStill.body.toString(),
            "B's update left A's rewritten row untouched",
        )
    }

    // ── AC4: the legacy row's selected fate under the migration ─────────────

    @Test
    fun theMigrationLeavesTheLegacyRowUnownedOnTheLocalPoCPathOnly() {
        // A database of its own so the migration can be observed step by
        // step: stop at V3, write the legacy row the way the running PoC
        // would have, then migrate to the present.
        val legacy = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
        legacy.start()
        try {
            Flyway.configure()
                .dataSource(legacy.jdbcUrl, legacy.username, legacy.password)
                .locations("classpath:db/migration")
                .target("3")
                .load()
                .migrate()

            // The legacy row: a shared PoC history entry with no principal —
            // the V1 shape, before the scoping column exists.
            val legacyCardId = UUID.randomUUID()
            DriverManager.getConnection(legacy.jdbcUrl, legacy.username, legacy.password).use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO card_documents
                        (id, source_language, normalized_phrase, content, revision, origin, updated_at)
                    VALUES (?, 'ru', 'gh156 legacy phrase', '{}'::jsonb, 1, 'seed', '2026-01-01T00:00:00Z'::timestamptz)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, legacyCardId)
                    statement.execute()
                }
                connection.prepareStatement(
                    """
                    INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at)
                    VALUES (?, 'gh156-legacy', 'ru', '2026-01-01T00:00:00Z'::timestamptz)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, legacyCardId)
                    it.execute()
                }
            }

            // Migrate to the present: V4 runs over the legacy row.
            Flyway.configure()
                .dataSource(legacy.jdbcUrl, legacy.username, legacy.password)
                .locations("classpath:db/migration")
                .load()
                .migrate()

            // The selected fate (Default A): the legacy row survives, keeps a
            // NULL owner, and is transferred to no one.
            DriverManager.getConnection(legacy.jdbcUrl, legacy.username, legacy.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT principal_id FROM lookup_history WHERE phrase = 'gh156-legacy'",
                    ).use { result ->
                        assertTrue(result.next(), "the legacy row survives the migration")
                        assertNull(result.getObject("principal_id"), "the legacy row keeps a NULL owner")
                        assertTrue(!result.next(), "exactly one legacy row")
                    }
                }
            }

            val app = startApp(
                jdbcUrl = legacy.jdbcUrl,
                username = legacy.username,
                password = legacy.password,
            )

            // The local PoC path still serves it...
            val v1 = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/history")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, v1.statusCode())
            val v1Phrases = readJson(v1.body()).path("items").map { it.path("phrase").asText() }
            assertTrue(
                "gh156-legacy" in v1Phrases,
                "the legacy row stays on the local PoC path: GET /api/v1/history still serves it",
            )

            // ...and no v2 principal ever sees it, not even with its id
            // copied as a cursor.
            val legacyId = readJson(v1.body()).path("items")
                .first { it.path("phrase").asText() == "gh156-legacy" }
                .path("id").asText()
            for (credential in listOf(createSession(app.port).credential, createSession(app.port).credential)) {
                val scoped = getHistory(app.port, credential)
                assertEquals(200, scoped.status.value())
                assertEquals(
                    emptyList<String>(),
                    scoped.body.path("items").map { it.path("phrase").asText() },
                    "the unowned legacy row is invisible to every v2 principal",
                )
                assertTrue(scoped.body.path("nextBefore").isNull, "an empty scoped history ends explicitly")
                val withLegacyCursor = getHistory(app.port, credential, "before=$legacyId")
                assertEquals(200, withLegacyCursor.status.value())
                assertEquals(
                    emptyList<String>(),
                    withLegacyCursor.body.path("items").map { it.path("phrase").asText() },
                    "the legacy row's own id as a cursor still exposes no row to a v2 principal",
                )
            }
        } finally {
            legacy.stop()
        }
    }

    // ── The principal is bound on every principal-scoped data route ─────────

    @Test
    fun everyV2DataRouteRefusesACallerWithoutAResolvedSession() {
        val app = startApp()
        val issued = createSession(app.port)

        val refusals = listOf(
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v2/history")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/preferences")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/preferences"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString("""{"targetLanguages":["de"],"uiLanguage":"de"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
        )
        for (refused in refusals) {
            assertEquals(401, refused.statusCode(), "a headerless request must be refused")
            assertEquals("unauthorized", readJson(refused.body()).path("code").asText())
        }

        val unknown = getHistory(app.port, "not-a-real-credential")
        assertEquals(401, unknown.status.value(), "an unknown credential is refused alike")
        assertEquals("unauthorized", unknown.body.path("code").asText())

        // The positive control: the issued credential binds the principal.
        assertEquals(200, getHistory(app.port, issued.credential).status.value())
        assertEquals(200, getPreferences(app.port, issued.credential).status.value())
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /**
     * Starts the production application on an ephemeral port against [jdbcUrl]
     * (the shared test container by default), with Flyway migrating and the
     * seed cards loading as they do in production.
     */
    private fun startApp(
        jdbcUrl: String = postgres.jdbcUrl,
        username: String = postgres.username,
        password: String = postgres.password,
    ): StartedApp {
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=$jdbcUrl",
                "--spring.datasource.username=$username",
                "--spring.datasource.password=$password",
            )
        startedApps += context
        val port = (context as ServletWebServerApplicationContext).webServer!!.port
        return StartedApp(context, port)
    }

    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private data class Session(val principalId: UUID, val credential: String)

    private data class HttpResult(val status: org.springframework.http.HttpStatusCode, val body: JsonNode)

    private fun createSession(port: Int): Session {
        val response = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/anonymous"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(201, response.statusCode(), "session creation answers 201")
        val body = readJson(response.body())
        return Session(UUID.fromString(body.path("principalId").asText()), body.path("credential").asText())
    }

    private fun getHistory(port: Int, credential: String, query: String? = null): HttpResult {
        val url = "http://127.0.0.1:$port/api/v2/history" + (query?.let { "?$it" } ?: "")
        return send(
            HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer $credential")
                .GET()
                .build(),
        )
    }

    private fun getPreferences(port: Int, credential: String): HttpResult {
        return send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
                .header("Authorization", "Bearer $credential")
                .GET()
                .build(),
        )
    }

    private fun putPreferences(port: Int, credential: String, json: String): HttpResult {
        return send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
                .header("Authorization", "Bearer $credential")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build(),
        )
    }

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return HttpResult(org.springframework.http.HttpStatusCode.valueOf(response.statusCode()), readJson(response.body()))
    }

    private fun readJson(body: String): JsonNode = DomainJson.mapper.readTree(body)

    /** The local PoC path: `GET /api/v1/history`, session-less. */
    private fun getV1History(port: Int, query: String? = null): HttpResponse<String> {
        val url = "http://127.0.0.1:$port/api/v1/history" + (query?.let { "?$it" } ?: "")
        return http.send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }

    /** A shared-PoC history row the way the running PoC wrote it: no principal. */
    private fun insertLegacyHistoryRow(cardId: UUID, phrase: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(
                "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at) " +
                    "VALUES (?, ?, 'ru', '2026-01-01T00:00:00Z'::timestamptz)",
            ).use { statement ->
                statement.setObject(1, cardId)
                statement.setString(2, phrase)
                statement.execute()
            }
        }
    }

    /** Any stored card id: the fixture history rows hang off a real card. */
    private fun firstStoredCardId(): UUID =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM card_documents ORDER BY id LIMIT 1").use { result ->
                    assertTrue(result.next(), "the seeded cards must be stored")
                    result.getObject("id", UUID::class.java)
                }
            }
        }

    /** The stored history id of each named fixture phrase. */
    private fun storedIdsByPhrase(phrases: List<String>): Map<String, Long> {
        val placeholders = phrases.joinToString(", ") { "?" }
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(
                "SELECT phrase, id FROM lookup_history WHERE phrase IN ($placeholders)",
            ).use { statement ->
                phrases.forEachIndexed { index, phrase -> statement.setString(index + 1, phrase) }
                statement.executeQuery().use { result ->
                    val found = mutableMapOf<String, Long>()
                    while (result.next()) {
                        found[result.getString("phrase")] = result.getLong("id")
                    }
                    assertEquals(phrases.toSet(), found.keys, "every fixture phrase must be stored exactly once")
                    found
                }
            }
        }
    }

    /** The principals holding a preferences row, in row order. */
    private fun storedPreferenceOwners(): List<UUID> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT principal_id FROM principal_preferences ORDER BY principal_id").use { result ->
                    val owners = mutableListOf<UUID>()
                    while (result.next()) {
                        owners += result.getObject("principal_id", UUID::class.java)
                    }
                    owners.sorted()
                }
            }
        }
}
