package app.phrasematch.identity

import app.phrasematch.domain.HistoryPage
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import java.time.Instant
import java.util.UUID

/**
 * GH-156: the identity-side types of the principal-scoped MVP data path —
 * the owner identifier history rows are scoped to, the server-owned
 * preferences value, and the persistence seam [JooqPrincipalDataStore]
 * implements. They live in this one file because the ticket names it as the
 * identity home of the principal-data types, and the seam, its owner
 * identifier, and its preferences value are one contract.
 */

/**
 * The identifier a lookup-history row is scoped to: the principal id of the
 * [SessionPrincipal] whose session produced the lookup. A distinct type
 * rather than a bare UUID so the owner parameter of a scoped read or write
 * cannot be confused with a session row id or a card id at a call site.
 */
data class LookupOwnerId(val value: UUID)

/**
 * The server-owned preferences a principal can read and write (owner
 * decision 2026-12-20, "all defaults", Default A): the target language
 * selection and the UI language. The approved defaults are the current PoC
 * configuration — the fixed `de, en` target pair and an English UI.
 *
 * The value is typed and closed: the two fields above are the whole
 * approved set, [DomainJson]'s strict wire rules refuse unknown or missing
 * properties on the way in, and a principal who has never saved receives
 * [DEFAULT] — there is no stored row to read. The target list must be a
 * non-empty set of distinct contract labels; its order is the principal's
 * own and is preserved as submitted.
 */
data class UserPreferences(
    val targetLanguages: List<TargetLanguage>,
    val uiLanguage: String,
) {
    init {
        require(targetLanguages.isNotEmpty()) { "target languages must not be empty" }
        require(targetLanguages.distinct().size == targetLanguages.size) {
            "target languages must not repeat a label"
        }
        require(UI_LANGUAGE_TAG.matches(uiLanguage)) {
            "ui language must be a simple language tag such as \"en\" or \"pt-BR\", got \"$uiLanguage\""
        }
    }

    companion object {
        /** A simple BCP-47-shaped tag: a 2–3 letter language, optional subtags. */
        private val UI_LANGUAGE_TAG = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")

        /**
         * The approved defaults: the current PoC target pair and an English UI.
         * Declared after [UI_LANGUAGE_TAG] on purpose: companion properties
         * initialize in order, and constructing [DEFAULT] runs the `init`
         * validation above.
         */
        val DEFAULT = UserPreferences(listOf(TargetLanguage.DE, TargetLanguage.EN), "en")
    }
}

/**
 * The persistence seam of the principal-scoped MVP data path, implemented by
 * `JooqPrincipalDataStore`. Every method is bound to one principal: history
 * reads and the history write interface for durable jobs take a
 * [LookupOwnerId], and the preference reads and writes take the resolved
 * [SessionPrincipal] — the owner is never a caller-supplied parameter a
 * client could point at another principal's rows.
 *
 * [pageHistory] applies owner filtering before cursor filtering and limit:
 * a cursor copied from another principal's history selects that owner's id
 * range but still returns only this owner's rows, and the page's
 * `nextBefore` is derived from this owner's rows alone, so walking one
 * principal's history never visits or reports another's.
 */
interface PrincipalDataStore {

    /**
     * One page of the owner's history: at most [limit] items, id descending,
     * exclusive of [before] when given, each item exactly as recorded.
     * [HistoryPage.nextBefore] is the last returned item's id as a decimal
     * string when more of *this owner's* rows exist beyond the page, and
     * `null` at the end — the v1 decimal cursor representation, preserved
     * for existing clients.
     */
    fun pageHistory(owner: LookupOwnerId, limit: Int, before: Long?): HistoryPage

    /**
     * Records one completed lookup into the owner's history. This is the
     * history write interface the durable lookup jobs write through: the
     * row carries the owner from the first insert, so a job's history is
     * scoped without a later backfill.
     */
    fun recordLookup(
        owner: LookupOwnerId,
        cardId: UUID,
        phrase: String,
        sourceLanguage: SourceLanguage,
        lookedUpAt: Instant,
    )

    /**
     * The principal's stored preferences, or [UserPreferences.DEFAULT] when
     * the principal has never saved any — reading never creates a row.
     */
    fun getPreferences(principal: SessionPrincipal): UserPreferences

    /**
     * Stores [preferences] as the principal's own, replacing any earlier
     * value, and answers with the stored result re-read from storage. Only
     * the authenticated principal's row is touched: another principal's
     * stored preferences (or absence of one) are unaffected.
     */
    fun updatePreferences(principal: SessionPrincipal, preferences: UserPreferences): UserPreferences
}
