package app.phrasematch.storage

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.HistoryPage
import java.time.Instant
import java.util.UUID

/**
 * The read and correction side of card persistence (poc-plan §3–§5, T-009):
 * card-by-ID reads, cursor-paged lookup history, and atomic revision
 * compare-and-set for user saves. T-005's [CardStore] keeps the writer paths
 * (canonical-key reads, stored-hit history, generated-card persistence)
 * untouched; this interface adds what those deliberately left to later tasks —
 * "Nothing here pages history, edits a card, or touches HTTP".
 *
 * Every operation is one short exchange with the database, in the same style
 * as [CardStore]: explicit transactions hold SQL and finished values only.
 */
interface CardLibrary {

    /**
     * The card stored under [id], or `null` when no row carries it. This is
     * the `GET /cards/{id}` read and the pre-condition check a correction
     * validates against; it reads nothing else.
     */
    fun findCardById(id: UUID): Card?

    /**
     * One page of `GET /history` (§4): at most [limit] items, id descending,
     * exclusive of [before] when given (only rows with `id < before`), each
     * row exactly as it was recorded — submitted phrase, submitted language,
     * stored lookup time.
     *
     * [HistoryPage.nextBefore] is the last returned item's id as a decimal
     * string when at least one more row exists beyond this page, and `null`
     * on the final page. Paging by the exclusive id cursor is what makes a
     * page stable across a newer insertion: a concurrent lookup appends a
     * larger id, which an `id < cursor` walk never revisits.
     */
    fun pageHistory(limit: Int, before: Long?): HistoryPage

    /**
     * Apply one user save as a compare-and-set on the revision (§5 step 5):
     * the card moves to [CardEdit.expectedRevision] + 1 with [CardEdit.content]
     * and [CardEdit.editedAt] stamped as `updated_at`, in one atomic
     * statement, and nothing else about the row changes — provenance, source,
     * and identity survive the edit the way §3 requires.
     *
     * The outcome distinguishes the three results a correction needs:
     *
     * - [CardEditOutcome.Applied] — the save won; [CardEditOutcome.Applied.card]
     *   is the card as stored now, re-read after the write.
     * - [CardEditOutcome.Stale] — the row is no longer at
     *   [CardEdit.expectedRevision]; [CardEditOutcome.Stale.current] is the
     *   card re-read at conflict time (§4: "Re-read the current card on
     *   conflict"), or `null` only if the row vanished from under the write.
     * - [CardEditOutcome.Missing] — no row carries [CardEdit.id].
     *
     * Two writers holding one original revision therefore get exactly one
     * [CardEditOutcome.Applied] and one [CardEditOutcome.Stale], and the
     * stale writer can resolve deliberately by reloading and saving again —
     * the loser's content is dropped, never merged, the same rule §5 step 4
     * draws for racing generations.
     */
    fun applyRevision(edit: CardEdit): CardEditOutcome

    companion object {
        /** §4: history page size defaults to 20 and ranges 1–100. */
        const val MIN_HISTORY_LIMIT: Int = 1
        const val MAX_HISTORY_LIMIT: Int = 100
        const val DEFAULT_HISTORY_LIMIT: Int = 20
    }
}

/**
 * One user save waiting to be applied by [CardLibrary.applyRevision].
 * [expectedRevision] is the revision the editor read (the `If-Match` value
 * made exact by the HTTP layer); [content] arrives fully validated — the
 * store persists what it is handed and re-derives no domain decision, the
 * same division [CardStore] draws; [editedAt] stamps the card's `updated_at`
 * and round-trips at the precision [forPostgres] settles.
 */
data class CardEdit(
    val cardId: UUID,
    val expectedRevision: Long,
    val content: CardContent,
    val editedAt: Instant,
)

/** The three results of [CardLibrary.applyRevision], each distinct on purpose. */
sealed interface CardEditOutcome {

    /** The save won the compare-and-set; [card] is re-read from storage. */
    data class Applied(val card: Card) : CardEditOutcome

    /**
     * The row moved on without this save: [current] is the card as it stands
     * now (re-read at conflict, §4), carrying the winner's content, or `null`
     * if the row vanished between the check and the write.
     */
    data class Stale(val current: Card?) : CardEditOutcome

    /** No row carries the edit's id. */
    data object Missing : CardEditOutcome
}
