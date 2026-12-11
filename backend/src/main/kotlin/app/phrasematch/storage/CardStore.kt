package app.phrasematch.storage

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Persistence for canonical cards and their lookup history (poc-plan §3, §5).
 *
 * Three operations, each a single short exchange with the database:
 *
 * - [findCard] — the canonical read of §5 step 1, deliberately not wrapped in
 *   a transaction: a probe against the unique key takes no locks and writes
 *   nothing, and the lookup service must be able to check storage before it
 *   even acquires a generation slot.
 * - [recordStoredLookup] — the same step's *hit* path made atomic: read the
 *   stored card and append the history row in one transaction, so a completed
 *   stored lookup either has its history row or the whole submission failed
 *   and has none (§4: "there is no history entry").
 * - [insertGeneratedCard] — §5 step 4 made atomic: insert the generated card
 *   so an existing card on the canonical key survives the attempt, return the
 *   winning record, and append the history row in the same transaction.
 *
 * Timestamps round-trip at the precision PostgreSQL actually stores — see
 * [forPostgres]. Nothing here pages history, edits a card, or touches HTTP;
 * those belong to later tasks.
 */
interface CardStore {

    /**
     * The card stored under [key], or `null` when the key has none. This reads
     * and writes nothing else: it is the pre-slot check of §5 step 1, and
     * calling it again once the generation slot is acquired — before the
     * provider of step 3 runs — is the recheck step 2 requires.
     */
    fun findCard(key: LookupKey): Card?

    /**
     * Submit [key] against the stored card and record the lookup atomically:
     * the returned card is the one history now points at. [submittedPhrase]
     * and [lookedUpAt] enter history exactly as given (down to microseconds —
     * see [forPostgres]) and never touch the card, so the display form and
     * the spelling as submitted stay separate the way §3 draws them.
     *
     * Returns `null` — and writes no history row — when the key has no stored
     * card: the check and the write are one transaction, so a miss is a miss
     * with no trace, which is what makes it safe to treat `null` as "go to
     * the provider".
     */
    fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card?

    /**
     * Persist a completed generation and its history row in one transaction
     * (§5 step 4). If another card already holds the canonical key — a racing
     * generation, or a seed loaded under the same key — the existing card
     * wins outright: the submission's content is dropped, never merged, and
     * the returned card is the winner, the same value [findCard] gives from
     * then on. The history row records the submission against the winning
     * card either way, because the lookup did complete.
     */
    fun insertGeneratedCard(submission: GeneratedCard): Card
}

/**
 * A completed provider generation waiting to be persisted by
 * [CardStore.insertGeneratedCard].
 *
 * [content] arrives fully validated (§5 step 4 validates before anything
 * persists — the store persists what it is handed and re-derives no domain
 * decision), and it arrives as a value, not a callback: there is no seam
 * through which a provider or model call could end up inside the database
 * transaction that writes it. [provenance] is the §3 generated form, so a
 * submission cannot claim to be a seed. [lookedUpAt] stamps both rows the
 * card insert writes — the card's `updated_at` and history's `looked_up_at`
 * are the same instant, the instant the lookup completed.
 */
data class GeneratedCard(
    val key: LookupKey,
    val content: CardContent,
    val provenance: GeneratedProvenance,
    val submittedPhrase: String,
    val lookedUpAt: Instant,
)

/**
 * The timestamp form the store writes, and the precision decision the T-004
 * review asked to settle before the read side reuses [CanonicalUtc]:
 * [lookedUpAt]-style instants are truncated to microseconds and then written
 * as [CanonicalUtc] text with an explicit `::timestamptz` cast.
 *
 * Microseconds because that is all a PostgreSQL `timestamptz` holds: an
 * instant finer than that (the JVM can carry nanoseconds) would be cut by the
 * server on write and come back different from what was submitted. Cutting it
 * here, deliberately and visibly, makes the store's contract a round-trip —
 * every timestamp the store returns equals the truncation of what it wrote,
 * so `CanonicalUtc.parse(CanonicalUtc.format(read))` equals `read` for every
 * timestamp this store hands out, and readers of read-back timestamps never
 * see a value their parser would disagree with. Casting through the canonical
 * form on write also means the zone is pinned by the text (`Z`), not by the
 * session timezone of whichever connection happens to run the statement.
 */
internal fun Instant.forPostgres(): String =
    CanonicalUtc.format(this.truncatedTo(ChronoUnit.MICROS))
