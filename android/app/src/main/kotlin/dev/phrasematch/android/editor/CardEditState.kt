package dev.phrasematch.android.editor

import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.ValidationIssue
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.FetchedCard
import java.util.UUID

/** The lifecycle phase of the card-correction editor (#84).
 *
 *  Every phase that still carries a user draft keeps that draft: validation
 *  problems ([INVALID]), transport failures ([FAILED]) and stale revisions
 *  ([CONFLICT], [RELOAD_FAILED]) never discard unsaved input, and nothing here
 *  saves by itself — a PUT leaves this machine only from an explicit `save()`.
 *
 *  [LOADING] covers both reads that start work: the initial open and a
 *  deliberate reload for review. The two are told apart by [CardEditState.draft]
 *  — none on an open, retained on a reload — and they end in different phases:
 *  an open ends in [EDITING] or [LOADING_FAILED], a reload in [RELOADED] or
 *  [RELOAD_FAILED]. */
enum class CardEditPhase {

    /** The editor is closed: no card, no draft, nothing in flight. */
    IDLE,

    /** A read is in flight — the initial open, or a deliberate reload of the
     *  card being edited. */
    LOADING,

    /** The initial read failed and no draft was ever seeded, so the fix is the
     *  open path again (`retryOpen`), not a reload: there is nothing to review. */
    LOADING_FAILED,

    /** A draft is open for editing at [CardEditState.submitRevision]. */
    EDITING,

    /** A save is in flight. Its result belongs to the save that started it and
     *  lands nowhere once that save has been retired or cancelled. */
    SAVING,

    /** The save succeeded: [CardEditState.saved] carries the stored card, the
     *  draft is the content the backend accepted, and the revision it submits
     *  against is the one that card carries. */
    SAVED,

    /** The PUT met `412`: the stored card moved past the revision it submitted
     *  against. The draft is retained and exactly one uncached re-read was
     *  attempted. [CardEditState.persistedForReview] is the card that re-read
     *  found, or null when the re-read itself failed — in which case the
     *  current revision is unknown and resubmission stays blocked until a read
     *  succeeds. */
    CONFLICT,

    /** A deliberate reload for review succeeded: [CardEditState.persistedForReview]
     *  holds the current card, [CardEditState.submitRevision] is its revision,
     *  and the draft was left alone. */
    RELOADED,

    /** A deliberate reload for review failed. The draft is retained and the
     *  read can be asked for again. */
    RELOAD_FAILED,

    /** The client's own edit checks refused the draft, so
     *  [CardEditState.validationErrors] lists the problems — including the whole-body
     *  `payload_too_large` verdict the editor owns — while the draft is retained.
     *  Nothing was sent. */
    INVALID,

    /** The save failed without a verdict about the draft: a transport failure,
     *  a non-conflict status, or a store that would not take the saved card. The
     *  draft and the revision it submits against are both retained. */
    FAILED,
}

/** The whole state of the card editor, published as one immutable value.
 *
 *  [draft] is the user's work and it survives every failure: it is seeded only
 *  by a successful open and re-seeded only by a successful save, so a validation
 *  refusal, a stale revision, a failed re-read and a transport failure all keep
 *  the exact text the writer last typed. [submitRevision] is the revision the
 *  next save would put in `If-Match`, and it moves only with a card the client
 *  actually read: the opened card, a saved card, or a successfully re-read one.
 *  [persistedForReview] is the latest server card offered for comparison after a
 *  conflict or a deliberate reload — kept visible across validation failures and
 *  failed retries so the writer can see what their draft would replace.
 *
 *  [validationErrors] are the current draft's own verdicts from
 *  [dev.phrasematch.android.contract.CardContentValidator.validateEdit] plus the
 *  whole-body cap the editor owns; [failure] is the
 *  [MobileFailure][dev.phrasematch.android.lookup.MobileFailure] category of a
 *  read or save that did not answer. */
data class CardEditState(
    val phase: CardEditPhase = CardEditPhase.IDLE,
    val cardId: UUID? = null,
    val draft: CardContent? = null,
    val submitRevision: Long? = null,
    val persistedForReview: CardEnvelope? = null,
    val validationErrors: List<ValidationIssue> = emptyList(),
    val failure: MobileFailure? = null,
    val saved: FetchedCard? = null,
)
