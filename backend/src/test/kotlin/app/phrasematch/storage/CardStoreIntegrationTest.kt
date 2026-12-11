package app.phrasematch.storage

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardProvenance
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.SeedProvenance
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * T-005's storage suite on real PostgreSQL (poc-plan §8: "Run migrations,
 * atomic card/history writes ... against PostgreSQL Testcontainers").
 *
 * What "real" buys here is the behavior JDBC and Testcontainers cannot fake:
 * Flyway migrating a blank database, `ON CONFLICT` winner semantics under a
 * concurrent insert, a transaction that rolls both card and history back when
 * a write fails mid-way, jsonb and `timestamptz` read-back values, and
 * plpgsql as the way to force the mid-way failure.
 *
 * The Spring context under test is the production one: the Testcontainers
 * database starts blank, Flyway migrates it during context startup, and
 * [SeedCards] — an `ApplicationRunner`, so it runs after the migration —
 * loads the seed fixtures the way a real start would. Each test then resets
 * to a freshly seeded baseline (`TRUNCATE ... RESTART IDENTITY CASCADE` plus
 * [SeedCards.seedAll]) so no test depends on another's rows, and history ids
 * restart deterministically at 1. Because that reset would otherwise hide a
 * startup that stopped seeding, the very first reset inspects the as-started
 * database — before truncating or reseeding — and fails the suite if the
 * fixtures are not already there: see [resetToSeededState].
 *
 * The container's image is pinned to compose.yaml's PostgreSQL image —
 * `the compose database image is the image this suite runs` asserts the two
 * match rather than trusting them to be edited in step.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class CardStoreIntegrationTest {

    @Autowired private lateinit var store: CardStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(DockerImageName.parse("postgres:18"))
            .withDatabaseName("phrasematch")
            .withUsername("phrasematch")
            .withPassword("phrasematch")

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            // A plain JDBC URL at the container's published port: the tc:
            // wrapper URL would route through a second sidecar container for
            // nothing a directly-addressed single container needs.
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
            }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
        }

        /**
         * Whether the as-started database has been probed yet. Static on
         * purpose: that state exists exactly once per container, while JUnit
         * runs a fresh `@BeforeEach` for every test method — the probe belongs
         * to the first reset and to no later one.
         */
        private val startupStateProbed = AtomicBoolean()
    }

    @BeforeEach
    fun resetToSeededState() {
        // Before this method touches anything — and before any test can reach
        // seedAll() — the first reset proves that startup itself stored both
        // fixtures. Without the probe the truncate plus seedAll() below would
        // reseed the database for every test, and the suite would still pass
        // if the ApplicationRunner stopped seeding at startup.
        if (startupStateProbed.compareAndSet(false, true)) {
            assertStartupStoredBothFixtures()
        }
        // CASCADE takes lookup_history with it (its only FK); RESTART IDENTITY
        // puts history's bigint ids back at 1 so row-identity assertions read
        // the same in every run and every order.
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
    }

    /**
     * Both seed fixtures are readable — stable id, revision 1, seed
     * provenance — from context startup alone. This runs on the untouched
     * database Flyway migrated and [SeedCards] seeded, before this suite
     * truncates or calls [SeedCards.seedAll] directly, so what it measures is
     * the `ApplicationRunner`'s work, not a reseed's.
     */
    private fun assertStartupStoredBothFixtures() {
        assertEquals(2, totalCardCount()) { "startup did not seed exactly the two seed fixtures" }
        for (fixtureName in listOf("tighten-screws.json", "dirty-laundry.json")) {
            val content = contentOf("contract/fixtures/seed/$fixtureName")
            val key = LookupKey.of(content.source.language, content.source.phrase)
            val card = checkNotNull(store.findCard(key)) { "seed fixture $fixtureName was not stored by startup" }
            assertEquals(expectedSeedId(key), card.id) { "startup filed $fixtureName under a non-stable id" }
            assertEquals(1L, card.revision)
            assertEquals(SeedProvenance, card.provenance)
        }
    }

    @Test
    fun `compose database image is the image this suite runs`() {
        // The Gradle test task runs with backend/ as its working directory
        // (poc-plan §7 commands run from the repository root), so the shared
        // compose file is ../compose.yaml.
        val composePath = Paths.get("..", "compose.yaml")
        val composeText = Files.readString(composePath)
        val composeImage = Regex("image:\\s*(\\S+)").find(composeText)?.groupValues?.get(1)
        assertNotNull(composeImage) { "no service image found in $composePath" }
        assertEquals(postgres.getDockerImageName(), composeImage)
    }

    @Test
    fun `flyway migrated the blank database with exactly version 1`() {
        // The Testcontainers database is created blank for this run, so one
        // applied migration in the history is proof the migration ran on a
        // blank database and that nothing else touched the schema.
        val history = jdbc.query("SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank", MigrationRowMapper)
        assertEquals(listOf(listOf("1", "cards and history", true)), history)

        assertEquals(
            true,
            jdbc.queryForObject("SELECT to_regclass('public.card_documents') IS NOT NULL", java.lang.Boolean::class.java),
        ) { "V1 did not create card_documents" }
        assertEquals(
            true,
            jdbc.queryForObject("SELECT to_regclass('public.lookup_history') IS NOT NULL", java.lang.Boolean::class.java),
        ) { "V1 did not create lookup_history" }
    }

    /**
     * Whether startup stored the fixtures at all is proved by the probe in
     * [resetToSeededState], on the untouched as-started database. This test
     * then verifies in full what that same code path — [SeedCards.seedAll],
     * which the `ApplicationRunner` calls — writes: the baseline here is one
     * reseed of it, so every assertion below is about production seeding.
     */
    @Test
    fun `startup loads both seed fixtures with stable ids and round-trip content`() {
        assertEquals(2, totalCardCount()) { "seeding produced something other than exactly the two fixtures" }

        for (fixtureName in listOf("tighten-screws.json", "dirty-laundry.json")) {
            val fixturePath = "contract/fixtures/seed/$fixtureName"
            val content = contentOf(fixturePath)
            val key = LookupKey.of(content.source.language, content.source.phrase)

            val card = checkNotNull(store.findCard(key)) { "seed fixture $fixtureName was not loaded at startup" }
            // Stable identity: the id is the key's name-based UUID, so every
            // start — and every fresh database — files this fixture under it.
            assertEquals(expectedSeedId(key), card.id)
            assertEquals(1L, card.revision)
            assertEquals(SeedProvenance, card.provenance)
            assertEquals(content, card.content) { "display forms must round-trip through jsonb unchanged" }
            // Read-side timestamps equal their own canonical text (§3), which
            // is the precision decision [CardStore.forPostgres] settles.
            assertEquals(CanonicalUtc.parse(CanonicalUtc.format(card.updatedAt)), card.updatedAt)

            // The stored document is the fixture document as JSON values: the
            // stored text is compared as a parsed document, because jsonb
            // normalizes key order and whitespace while values survive.
            // queryForObject is @Nullable-annotated, hence String? here — the
            // row was just read, so absence is an error, not an assertion.
            val storedText = checkNotNull(jdbc.queryForObject("SELECT content::text FROM card_documents WHERE id = ?", String::class.java, card.id))
            assertEquals(fixtureDocument(fixturePath), DomainJson.readDocument(storedText))

            val storedColumns = jdbc.query(
                "SELECT source_language, normalized_phrase, origin, provider, model, prompt_version FROM card_documents WHERE id = ?",
                { rs, _ ->
                    listOf(rs.getString("source_language"), rs.getString("normalized_phrase"), rs.getString("origin"), rs.getString("provider"), rs.getString("model"), rs.getString("prompt_version"))
                },
                card.id,
            ).single()
            assertEquals(
                listOf(content.source.language.wireValue, key.normalizedPhrase, "seed", null, null, null),
                storedColumns,
            ) { "seed provenance columns must follow §3: origin seed, no provider fields" }
        }
    }

    @Test
    fun `a normalized lookup resolves the seed card and history keeps the submitted spelling`() {
        val fixturePath = "contract/fixtures/seed/tighten-screws.json"
        val content = contentOf(fixturePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val seedId = expectedSeedId(key)

        // The submitted phrase differs from both the display form and the key
        // on purpose: padded spaces, case, and a U+00A0 between the words.
        val submitted = "  " + key.normalizedPhrase.uppercase(Locale.ROOT).replace(' ', NBSP) + "  "
        val at = Instant.parse("2026-12-11T09:00:00.123456Z")

        val card = checkNotNull(store.recordStoredLookup(key, submitted, at)) { "the stored seed key must resolve" }
        assertEquals(seedId, card.id)
        assertEquals(content.source.phrase, card.content.source.phrase) { "history must not touch the card's display form" }

        val rows = historyRows()
        assertEquals(1, rows.size) { "a successful submission appends exactly one history row" }
        val row = rows.single()
        assertEquals(seedId, row.cardId)
        assertEquals(submitted, row.phrase) { "history stores the phrase exactly as submitted (§3)" }
        assertEquals(content.source.language.wireValue, row.sourceLanguage)
        assertEquals(at, row.lookedUpAt) { "the lookup time must round-trip at stored (microsecond) precision" }

        // Recording history changed nothing about the card itself.
        assertEquals(card, store.findCard(key))
    }

    @Test
    fun `repeated submissions of a stored key append one history row each`() {
        val fixturePath = "contract/fixtures/seed/tighten-screws.json"
        val content = contentOf(fixturePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val seedId = expectedSeedId(key)

        val firstTime = Instant.parse("2026-12-11T09:00:00Z")
        val secondTime = Instant.parse("2026-12-11T09:05:00.123456Z")
        val spellings = listOf(
            content.source.phrase,
            "  " + content.source.phrase.uppercase(Locale.ROOT).replace(' ', NBSP) + "  ",
        )

        assertNotNull(store.recordStoredLookup(key, spellings[0], firstTime))
        assertNotNull(store.recordStoredLookup(key, spellings[1], firstTime))
        assertNotNull(store.recordStoredLookup(key, spellings[0], secondTime))

        // §3: repeats included, ids increasing — one row per submission, never
        // a replace, and every row as the card stood at submission time.
        val rows = historyRows()
        assertEquals(3, rows.size)
        assertEquals(listOf(1L, 2L, 3L), rows.map { it.id }) { "history ids arrive increasing from the restarted identity" }
        assertTrue(rows.all { it.cardId == seedId })
        assertEquals(listOf(spellings[0], spellings[1], spellings[0]), rows.map { it.phrase }) { "each row keeps its own submission's text" }
        assertEquals(listOf(firstTime, firstTime, secondTime), rows.map { it.lookedUpAt })

        // Three lookups, still one card, still revision 1.
        assertEquals(1, cardCountFor(key))
        assertEquals(1L, checkNotNull(store.findCard(key)) { "the card must still be stored" }.revision)
    }

    @Test
    fun `a missed lookup leaves no trace and writes no rows`() {
        val fakePath = "contract/fixtures/fake/make-mountain.json"
        val fake = contentOf(fakePath)
        val key = LookupKey.of(fake.source.language, fake.source.phrase)

        assertNull(store.findCard(key))
        assertNull(store.recordStoredLookup(key, fake.source.phrase, Instant.parse("2026-12-11T09:30:00Z"))) { "a miss must not claim a card or write history" }
        assertEquals(2, totalCardCount()) { "a missed submission may not write a card" }
        assertEquals(0, historyRows().size) { "a missed submission may not write history" }
    }

    @Test
    fun `duplicate generated submissions resolve to one card and append one history row each`() {
        val fakePath = "contract/fixtures/fake/make-mountain.json"
        val content = contentOf(fakePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val provenance = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")
        val firstTime = Instant.parse("2026-12-11T10:00:00.5Z")
        val secondTime = Instant.parse("2026-12-11T10:00:05Z")

        val first = store.insertGeneratedCard(GeneratedCard(key, content, provenance, content.source.phrase, firstTime))
        // A rival generation for the same canonical key, with different content.
        val rival = contentWithMeaning(fakePath, "A rival generation the canonical key must not adopt.")
        val second = store.insertGeneratedCard(GeneratedCard(key, rival, provenance, key.normalizedPhrase, secondTime))

        // The second call returns the winner, not its own content — the
        // stored-card-wins rule of §5 step 4 — and the winner is what
        // findCard reports from here on.
        assertEquals(first, second)
        assertEquals(content.meaning, second.content.meaning) { "the conflicting submission's content is dropped, never merged" }
        assertEquals(1L, first.revision)
        assertEquals(firstTime, first.updatedAt)
        assertEquals(1, cardCountFor(key)) { "canonical duplicates resolve to one card" }

        // Generated provenance round-trips through the store: origin
        // generated with the same provider, model, and prompt version.
        val stored = checkNotNull(store.findCard(key)) { "the winning card must be readable by key" }
        assertEquals(provenance, stored.provenance)
        assertEquals(first.id, stored.id)

        val rows = historyRows()
        assertEquals(2, rows.size) { "each successful submission appends exactly one history row" }
        assertTrue(rows.all { it.cardId == first.id })
        assertEquals(listOf(content.source.phrase, key.normalizedPhrase), rows.map { it.phrase })
        assertEquals(listOf(firstTime, secondTime), rows.map { it.lookedUpAt })
    }

    @Test
    fun `concurrent submissions of one missed key resolve to a single card`() {
        val fakePath = "contract/fixtures/fake/make-mountain.json"
        val content = contentOf(fakePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val provenance = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")
        val submissions = listOf(
            GeneratedCard(key, content, provenance, "делать из мухи слона", Instant.parse("2026-12-11T11:00:00Z")),
            GeneratedCard(key, contentWithMeaning(fakePath, "The other race entrant's meaning."), provenance, "Сделать из мухи слона", Instant.parse("2026-12-11T11:00:01Z")),
        )

        val executor: ExecutorService = Executors.newFixedThreadPool(2)
        try {
            // A gate so both transactions start their insert as simultaneously
            // as two connections allow: one insert lands, the other hits the
            // unique key and takes the winner path (poc-plan §5 step 2-4).
            val gate = CountDownLatch(1)
            val futures = submissions.map { submission ->
                executor.submit(Callable {
                    gate.await(10, TimeUnit.SECONDS)
                    store.insertGeneratedCard(submission)
                })
            }
            gate.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertEquals(results[0], results[1]) { "both calls must return the winning card" }
            assertEquals(1, cardCountFor(key))
            assertEquals(results[0], checkNotNull(store.findCard(key)) { "the winner must be readable by key" })
            assertEquals(2, historyRows().size) { "both lookups completed, so both record history" }
            assertTrue(historyRows().all { it.cardId == results[0].id })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `repeated seed initialization preserves rows, stable ids, and an existing edit`() {
        val fixturePath = "contract/fixtures/seed/tighten-screws.json"
        val content = contentOf(fixturePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val before = checkNotNull(store.findCard(key)) { "the seed card must be stored" }

        // A user correction, written the way the card store itself writes —
        // canonical text, explicit timestamptz cast.
        val editTime = Instant.parse("2026-12-11T12:00:00Z")
        assertEquals(
            1,
            jdbc.update(
                "UPDATE card_documents SET revision = 7, updated_at = ?::timestamptz, content = jsonb_set(content, '{meaning}', ?::jsonb) WHERE id = ?",
                CanonicalUtc.format(editTime),
                "\"edited by the user\"",
                before.id,
            ),
        )

        // Two more initializations — what a restart-and-restart does.
        seedCards.seedAll()
        seedCards.seedAll()

        val after = checkNotNull(store.findCard(key)) { "the corrected card must still be stored" }
        assertEquals(before.id, after.id) { "re-initialization must keep the same rows, not rewrite them" }
        assertEquals(expectedSeedId(key), after.id) { "the stable seed id survives re-initialization and the edit" }
        assertEquals(7L, after.revision) { "a seed run never replaces a corrected row (§3)" }
        assertEquals("edited by the user", after.content.meaning)
        assertEquals(editTime, after.updatedAt) { "the corrected row must not be re-stamped" }
        assertEquals(SeedProvenance, after.provenance) { "a user save retains seed provenance (§3)" }
        assertEquals(2, totalCardCount()) { "re-initialization adds no rows" }

        val dirty = contentOf("contract/fixtures/seed/dirty-laundry.json")
        val untouched = checkNotNull(
            store.findCard(LookupKey.of(dirty.source.language, dirty.source.phrase)),
        ) { "the untouched seed must survive re-initialization" }
        assertEquals(1L, untouched.revision)
    }

    @Test
    fun `a forced history failure rolls back both the card and the history row`() {
        val fakePath = "contract/fixtures/fake/make-mountain.json"
        val content = contentOf(fakePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val at = Instant.parse("2026-12-11T14:00:00Z")
        val submission = GeneratedCard(key, content, GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1"), content.source.phrase, at)

        // The forced failure is a plpgsql trigger on lookup_history: the first
        // statement of each transaction (the card insert, or the card read)
        // succeeds, and the history write then aborts the transaction. That is
        // exactly the mid-transaction failure §4's storage_failure semantics
        // must be safe against — no faked store, no changed production code.
        jdbc.execute("CREATE FUNCTION phrasematch_forced_history_failure() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''forced history failure''; END'")
        jdbc.execute("CREATE TRIGGER phrasematch_forced_history BEFORE INSERT ON lookup_history FOR EACH ROW EXECUTE FUNCTION phrasematch_forced_history_failure()")
        try {
            assertThrows(DataAccessException::class.java) { store.insertGeneratedCard(submission) }
            assertEquals(0, cardCountFor(key)) { "the card insert must roll back with its failed history row" }
            assertEquals(0, historyRows().size) { "a rolled-back submission leaves no history row" }

            // The same forced failure on the stored-hit path: the history write
            // aborts, no history row exists afterwards, and the stored card —
            // which this transaction only read — is untouched.
            val seedContent = contentOf("contract/fixtures/seed/tighten-screws.json")
            val seedKey = LookupKey.of(seedContent.source.language, seedContent.source.phrase)
            assertThrows(DataAccessException::class.java) { store.recordStoredLookup(seedKey, seedContent.source.phrase, at) }
            assertEquals(0, historyRows().size) { "a rolled-back submission leaves no history row" }
            assertNotNull(store.findCard(seedKey))
        } finally {
            jdbc.execute("DROP FUNCTION IF EXISTS phrasematch_forced_history_failure() CASCADE")
        }

        // With the injected failure gone, the identical submission completes —
        // the retry story §4 promises for a retryable storage_failure.
        store.insertGeneratedCard(submission.copy(lookedUpAt = Instant.parse("2026-12-11T14:01:00Z")))
        assertEquals(1, cardCountFor(key))
        assertEquals(1, historyRows().size)
    }

    @Test
    fun `timestamps round-trip at the databases microsecond precision`() {
        val fakePath = "contract/fixtures/fake/make-mountain.json"
        val content = contentOf(fakePath)
        val key = LookupKey.of(content.source.language, content.source.phrase)

        // A nanosecond-precision instant is submitted; PostgreSQL stores
        // microseconds, so the store truncates at the boundary it states
        // (CardStore.forPostgres) and every read-back value is exactly the
        // truncation — never a value CanonicalUtc would refuse.
        val nanos = Instant.parse("2026-12-11T13:00:00.123456789Z")
        val micros = nanos.truncatedTo(ChronoUnit.MICROS)

        val inserted = store.insertGeneratedCard(
            GeneratedCard(key, content, GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1"), content.source.phrase, nanos),
        )
        assertEquals(micros, inserted.updatedAt)
        assertEquals(micros, checkNotNull(store.findCard(key)) { "the generated card must be readable" }.updatedAt)
        assertEquals(micros, historyRows().single().lookedUpAt)
        assertEquals(micros, CanonicalUtc.parse(CanonicalUtc.format(inserted.updatedAt)))
    }

    // --- helpers ----------------------------------------------------------------

    private fun classpathResourceText(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing classpath resource $path — backend/build.gradle.kts packages contract/fixtures from the repository root")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(classpathResourceText(fixturePath), CardContent::class.java)

    private fun fixtureDocument(fixturePath: String) = DomainJson.readDocument(classpathResourceText(fixturePath))

    private fun contentWithMeaning(fixturePath: String, meaning: String): CardContent {
        val document = fixtureDocument(fixturePath) as ObjectNode
        document.put("meaning", meaning)
        return DomainJson.mapper.convertValue(document, CardContent::class.java)
    }

    private fun totalCardCount(): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM card_documents", Int::class.java))

    private fun cardCountFor(key: LookupKey): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM card_documents WHERE source_language = ? AND normalized_phrase = ?",
                Int::class.java,
                key.sourceLanguage.wireValue,
                key.normalizedPhrase,
            ),
        )

    private fun historyRows(): List<HistoryRow> =
        jdbc.query("SELECT id, card_id, phrase, source_language, looked_up_at FROM lookup_history ORDER BY id", HistoryRowMapper)

    /**
     * The seed id formula restated here rather than called from production:
     * these tests pin what [seedCardId] must be, so drift between the store's
     * ids and the contract's expectation fails here instead of matching
     * itself. The zero-byte joins are restated byte-for-byte too.
     */
    private fun expectedSeedId(key: LookupKey): UUID =
        UUID.nameUUIDFromBytes(
            "phrasematch-seed-v1".toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) +
                key.sourceLanguage.wireValue.toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) +
                key.normalizedPhrase.toByteArray(StandardCharsets.UTF_8),
        )

    private data class HistoryRow(
        val id: Long,
        val cardId: UUID,
        val phrase: String,
        val sourceLanguage: String,
        val lookedUpAt: Instant,
    )

    private object HistoryRowMapper : RowMapper<HistoryRow> {
        override fun mapRow(rs: ResultSet, rowNum: Int): HistoryRow =
            HistoryRow(
                id = rs.getLong("id"),
                cardId = rs.getObject("card_id", UUID::class.java),
                phrase = rs.getString("phrase"),
                sourceLanguage = rs.getString("source_language"),
                lookedUpAt = rs.getObject("looked_up_at", OffsetDateTime::class.java).toInstant(),
            )
    }

    private object MigrationRowMapper : RowMapper<List<Any>> {
        override fun mapRow(rs: ResultSet, rowNum: Int): List<Any> =
            listOf(rs.getString("version"), rs.getString("description"), rs.getBoolean("success"))
    }

    // U+00A0 NO-BREAK SPACE, written without an escape so the source is
    // unambiguous about what the constant holds.
    private val NBSP: Char = 0x00A0.toChar()
}
