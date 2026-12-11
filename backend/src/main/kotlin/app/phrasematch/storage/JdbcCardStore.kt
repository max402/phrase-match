package app.phrasematch.storage

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardProvenance
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.SeedProvenance
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

/**
 * The [CardStore] on Spring JDBC against PostgreSQL (poc-plan §2: "Spring JDBC
 * and short transactions").
 *
 * Transaction boundaries are explicit [TransactionTemplate] calls, and every
 * boundary holds SQL and nothing else: the content JSON is serialized before
 * the transaction opens, timestamps are formatted before it opens, and the
 * store's parameters are finished values — the storage API has no callback
 * seam through which a provider or model call could ever execute inside a
 * transaction (§5 step 4: "External work takes place outside database
 * transactions"). A model call that hangs therefore never holds a database
 * connection or a row lock.
 *
 * Isolation is the PostgreSQL default, READ COMMITTED, and the atomic
 * operations rely on what that gives at each statement boundary:
 * `INSERT ... ON CONFLICT DO NOTHING` waits out a racing insert of the same
 * key and then skips, and the winner select that follows sees the row the
 * racing transaction committed. A card row that vanishes between the conflict
 * skip and the select aborts the transaction instead of writing history
 * against a dead id.
 */
@Repository
class JdbcCardStore(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
) : CardStore {

    override fun findCard(key: LookupKey): Card? = selectByKey(key)

    override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
        transactions.execute {
            val card = selectByKey(key) ?: return@execute null
            insertHistory(card.id, key.sourceLanguage.wireValue, submittedPhrase, lookedUpAt)
            card
        }

    override fun insertGeneratedCard(submission: GeneratedCard): Card {
        val contentJson = DomainJson.mapper.writeValueAsString(submission.content)
        val key = submission.key
        return checkNotNull(
            transactions.execute {
                val cardId = UUID.randomUUID()
                val inserted = jdbc.update(
                    INSERT_GENERATED_CARD_SQL,
                    cardId,
                    key.sourceLanguage.wireValue,
                    key.normalizedPhrase,
                    contentJson,
                    submission.provenance.provider,
                    submission.provenance.model,
                    submission.provenance.promptVersion,
                    submission.lookedUpAt.forPostgres(),
                )
                // inserted == 0 is the ON CONFLICT skip: another card already
                // owns the key, its row is the winner, and the submission's
                // content is discarded rather than merged.
                val winner =
                    (if (inserted > 0) selectById(cardId) else selectByKey(key))
                        ?: error("the card under key \"$key\" vanished inside its own transaction")
                insertHistory(winner.id, key.sourceLanguage.wireValue, submission.submittedPhrase, submission.lookedUpAt)
                winner
            },
        )
    }

    private fun selectByKey(key: LookupKey): Card? =
        jdbc.query(SELECT_CARD_SQL + " WHERE source_language = ? AND normalized_phrase = ?", cardRowMapper, key.sourceLanguage.wireValue, key.normalizedPhrase)
            .firstOrNull()

    private fun selectById(id: UUID): Card? =
        jdbc.query(SELECT_CARD_SQL + " WHERE id = ?", cardRowMapper, id)
            .firstOrNull()

    private fun insertHistory(cardId: UUID, sourceLanguage: String, submittedPhrase: String, lookedUpAt: Instant) {
        jdbc.update(INSERT_HISTORY_SQL, cardId, submittedPhrase, sourceLanguage, lookedUpAt.forPostgres())
    }

    /**
     * One stored row to one [Card]. The content JSONB is selected cast to
     * text and decoded through [DomainJson], so stored cards face the same
     * strict wire rules as submitted ones — a stored document with a field the
     * contract does not know is a failure here, not a quietly defaulted value.
     * jsonb reorders keys and normalizes whitespace on storage; value identity
     * survives, which is what a JSON-object round-trip promises.
     */
    private val cardRowMapper = RowMapper { rs, _ ->
        Card(
            id = rs.getObject("id", UUID::class.java),
            revision = rs.getLong("revision"),
            updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
            provenance = readProvenance(rs),
            content = DomainJson.mapper.readValue(rs.getString("content"), CardContent::class.java),
        )
    }

    private fun readProvenance(rs: ResultSet): CardProvenance =
        when (val origin = rs.getString("origin")) {
            SeedProvenance.ORIGIN -> SeedProvenance
            GeneratedProvenance.ORIGIN ->
                GeneratedProvenance(
                    provider = rs.getString("provider"),
                    model = rs.getString("model"),
                    promptVersion = rs.getString("prompt_version"),
                )
            else -> error("stored row carries unknown card origin \"$origin\"")
        }

    private companion object {
        const val SELECT_CARD_SQL = """
            SELECT id, revision, updated_at, origin, provider, model, prompt_version, content::text AS content
            FROM card_documents
        """

        const val INSERT_GENERATED_CARD_SQL = """
            INSERT INTO card_documents
                (id, source_language, normalized_phrase, content, revision, origin, provider, model, prompt_version, updated_at)
            VALUES (?, ?, ?, ?::jsonb, 1, 'generated', ?, ?, ?, ?::timestamptz)
            ON CONFLICT (source_language, normalized_phrase) DO NOTHING
        """

        const val INSERT_HISTORY_SQL = """
            INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at)
            VALUES (?, ?, ?, ?::timestamptz)
        """
    }
}
