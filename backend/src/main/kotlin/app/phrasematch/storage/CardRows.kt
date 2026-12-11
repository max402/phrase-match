package app.phrasematch.storage

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardProvenance
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.SeedProvenance
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.RowMapper

/**
 * The card-row SQL and mapping shared by T-005's writer paths
 * ([JdbcCardStore]) and T-009's read and correction paths ([JdbcCardLibrary]).
 * Extracted verbatim from the writer so both sides file a stored row under
 * one definition of what a card is: the same columns, the same jsonb-to-text
 * decode through [DomainJson] (so a stored document faces the same strict wire
 * rules a submitted one does), and the same §3 provenance shapes, with an
 * unknown origin label a failure rather than a quietly defaulted value.
 */
internal object CardRows {

    /** Base select for one card row; callers append their `WHERE` clause. */
    const val SELECT_CARD_SQL = """
        SELECT id, revision, updated_at, origin, provider, model, prompt_version, content::text AS content
        FROM card_documents
    """

    /** One stored row to one [Card], identical for every reader of card rows. */
    val rowMapper: RowMapper<Card> = RowMapper { rs, _ ->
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
}
