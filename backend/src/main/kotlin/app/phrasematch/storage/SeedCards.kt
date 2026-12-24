package app.phrasematch.storage

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.core.io.Resource
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * Loads the curated seed fixtures from `contract/fixtures/seed/` at startup and
 * keeps the store seeded (poc-plan §3, §8). It implements
 * [SmartInitializingSingleton], which Spring invokes from
 * `afterSingletonsInstantiated()` after every singleton — including the
 * Flyway migration of the schema — is instantiated and before the web server
 * starts, so seeding always meets a migrated `card_documents` and finishes
 * before the first request can be served.
 *
 * Three properties the task pins, and how each is enforced:
 *
 * - **Idempotent.** Every insert is `ON CONFLICT (source_language,
 *   normalized_phrase) DO NOTHING`. A repeated start re-derives the same keys
 *   and inserts nothing, so nothing is re-stamped or duplicated.
 * - **Never replaces corrected rows.** `DO NOTHING` is also the whole edit
 *   story: a user save raises the row's revision and rewrites its content, and
 *   the next seed run reads that row, claims the key, and leaves the row
 *   exactly as saved. Seeds are an origin, not a refresh.
 * - **Stable ids.** A seed card's UUID is name-derived from its canonical key
 *   ([seedCardId]), not random: the same fixture under the same key gets the
 *   same id on every start and on every database, so "the same rows" after a
 *   restart is checkable by id, and a client that cached a seed id keeps
 *   finding the same card.
 *
 * A fixture that fails contract validation fails the *start*, before any
 * insert: seed data is curated, and a silently-skipped broken fixture is a
 * seed corpus nobody reviewed. All fixtures are validated before the first
 * insert, so a start either loads the whole curated set or loads nothing.
 */
@Component
class SeedCards(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
) : SmartInitializingSingleton {

    override fun afterSingletonsInstantiated() {
        seedAll()
    }

    /**
     * Insert every classpath seed fixture under its canonical key, ignoring
     * keys that already hold a card. Public because the storage suite drives
     * repeated initialization through exactly this method — the acceptance
     * claim is about *this* code path running twice, not about a restart
     * approximating it.
     */
    fun seedAll() {
        val fixtures = fixtureResources().map { resource ->
            val text = resource.inputStream.use { input -> input.readBytes().toString(Charsets.UTF_8) }
            Triple(resource.filename ?: resource.toString(), text, DomainJson.readDocument(text))
        }
        val problems = fixtures
            .flatMap { (filename, _, document) -> CardContentValidator.validateContent(document).map { "$filename: $it" } }
            .sorted()
        check(problems.isEmpty()) {
            "seed fixtures failed contract validation, refusing to start: ${problems.joinToString("; ")}"
        }

        // One startup instant for the whole set: every seed this start writes
        // is stamped alike, and repeated starts stamp only rows they actually
        // created (the conflict skip touches nothing).
        val seededAt = Instant.now().forPostgres()
        transactions.execute<Unit> {
            for ((_, text, document) in fixtures) {
                val content = DomainJson.mapper.convertValue(document, CardContent::class.java)
                val key = LookupKey.of(content.source.language, content.source.phrase)
                jdbc.update(
                    INSERT_SEED_SQL,
                    seedCardId(key),
                    key.sourceLanguage.wireValue,
                    key.normalizedPhrase,
                    text,
                    seededAt,
                )
            }
        }
    }

    private fun fixtureResources(): List<Resource> =
        PathMatchingResourcePatternResolver()
            .getResources(SEED_FIXTURE_PATTERN)
            .sortedBy { it.filename }
            .ifEmpty {
                error(
                    "no seed fixtures found on the classpath at $SEED_FIXTURE_PATTERN — " +
                        "backend/build.gradle.kts packages contract/fixtures from the repository root",
                )
            }

    private companion object {
        const val SEED_FIXTURE_PATTERN = "classpath*:contract/fixtures/seed/*.json"

        // The fixture text is stored verbatim as the JSONB value: what the
        // contract publishes is what the database holds (jsonb normalizes key
        // order, not values), and validation ran over this exact text.
        const val INSERT_SEED_SQL = """
            INSERT INTO card_documents
                (id, source_language, normalized_phrase, content, revision, origin, provider, model, prompt_version, updated_at)
            VALUES (?, ?, ?, ?::jsonb, 1, 'seed', NULL, NULL, NULL, ?::timestamptz)
            ON CONFLICT (source_language, normalized_phrase) DO NOTHING
        """
    }
}

/**
 * The seed row's UUID: version 3 (name-based) from the canonical key, so the
 * identity a seed card carries is a function of its key rather than a roll of
 * the dice. The zero-byte joiners are load-bearing for uniqueness: a
 * normalized phrase never contains a control character — §3 rejects control
 * characters in card text, and the key is normalization of card text — so the
 * three joined parts cannot slide into each other to fake a collision.
 */
internal fun seedCardId(key: LookupKey): UUID =
    UUID.nameUUIDFromBytes(
        "phrasematch-seed-v1".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0) +
            key.sourceLanguage.wireValue.toByteArray(Charsets.UTF_8) +
            byteArrayOf(0) +
            key.normalizedPhrase.toByteArray(Charsets.UTF_8),
    )
