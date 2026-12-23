package dev.phrasematch.android.editor

import androidx.lifecycle.ViewModel
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardContentValidator
import dev.phrasematch.android.contract.ValidationIssue
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.FetchedCard
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** The body cap §4 puts on every JSON request: the backend refuses a larger one
 *  with `413 payload_too_large` before it decodes anything, so the editor says
 *  the same thing about the body it is about to send instead of paying for the
 *  round trip. Measured on the encoded PUT body — the UTF-8 bytes of the content
 *  document [WireJson.encodeContent] hands the transport. */
internal const val MAX_PUT_BODY_BYTES = 32 * 1024

/** The code §4's `413` carries, reported by this editor about the whole body.
 *  [CardContentValidator] never emits it — the editor owns it — and paths name
 *  the document rather than one field, because the cap is a whole-body verdict. */
internal const val CODE_PAYLOAD_TOO_LARGE = "payload_too_large"

/** The path the whole-body verdicts carry: the PUT body's own document. */
internal const val PATH_BODY = "content"

/** What a save attempt ended as, before any of it reaches the state. */
private sealed interface SaveOutcome {

    /** The PUT was accepted and returned the stored card. */
    data class Stored(val fetched: FetchedCard) : SaveOutcome

    /** The PUT met `412`: the stored card is at another revision. */
    data object Stale : SaveOutcome

    /** The save ended without a verdict about the draft. */
    data class Refused(val error: ClientFailure) : SaveOutcome
}

/** What the single automatic re-read after a conflict ended as. */
private sealed interface RereadOutcome {

    /** The read answered with the card the stored one is at now. */
    data class Found(val fetched: FetchedCard) : RereadOutcome

    /** The read itself failed, so the current revision is unknown. */
    data class Missing(val error: ClientFailure) : RereadOutcome
}

/** Drives the Android card-correction editor (#84): it opens the *current* card
 *  through an uncached read, saves the complete edited content against the
 *  revision it read, and keeps the writer's draft through every failure so the
 *  conflict can be resolved deliberately.
 *
 * # One automatic re-read, and nothing else automatic
 *
 * [save] sends at most one PUT, and a `412` from that PUT earns exactly **one**
 * uncached GET — the [ClientFailure.Conflict][dev.phrasematch.android.network.ClientFailure.Conflict]
 * this client reports carries no re-read of its own, unlike the Swift client's.
 * Nothing else resends anything: after the re-read the editor waits for the
 * writer, and [canSubmit] is the eligibility flag for the one explicit re-submit.
 * A re-read that found the newer card puts it in
 * [CardEditState.persistedForReview] and moves [CardEditState.submitRevision] to
 * its revision; a re-read that failed leaves the revision where it was, so the
 * editor never PUTs against a number it did not read.
 *
 * # What the draft survives
 *
 * The draft is seeded only by a successful open and replaced only by a successful
 * save. A validation refusal, a transport failure, a `412`, a failed re-read and
 * a failed deliberate reload all keep the exact content the writer last typed,
 * and so does the latest server card the editor read — kept in
 * [CardEditState.persistedForReview] across validation problems and failed retries
 * so the comparison the writer needs to resolve the conflict stays on screen.
 *
 * `validationErrors` always carries the **current** draft's verdict against the
 * **current** comparison card: [CardContentValidator.validateEdit] (the draft's
 * own issues, the verbatim-source rule and the fixed list structure) plus this
 * type's whole-body cap, and it is recomputed on every edit and after every
 * successful read, including the conflict re-read. So a draft whose structure no
 * longer matches the card a re-read found is reported and unsubmittable at the
 * same moment, and [structureMatchesPersisted] can never disagree with the error
 * list.
 *
 * # Identity, retirement and sessions
 *
 * Every read and save started here carries its own operation identity. An
 * identity is retired by the next [open], [reloadCurrent] or [save], by
 * [cancel], and by [close]; a retired or cancelled operation's answer — its card,
 * its `412`, its failure, its store write's outcome — is checked against it again
 * before it lands, so a callback that raced the retirement cannot repaint an
 * editor that has moved on. That covers a changed selection (the screen opens
 * another card, which retires this one), a cancelled operation, and a replaced
 * backend: a session swap cancels [BackendSession.scope]
 * ([AppContainer][dev.phrasematch.android.app.AppContainer] does it), which
 * cancels every job started here and fails the same liveness check for anything
 * that had already resumed.
 *
 * # Dirty state
 *
 * The editor's work is *dirty* while its draft differs from the content the
 * editor last read from this backend or saved to it — clean on a fresh open,
 * dirty on the first keystroke that changes anything, clean again once the save
 * lands. [reportDirtyState] is called with [editorId] whenever that verdict
 * changes, and with false when the editor closes, so the session owner can hold a
 * backend change while unsaved writing exists
 * ([registerDirtyDraft][dev.phrasematch.android.app.AppViewModel.registerDirtyDraft]
 * is the container-side half the screen wires here).
 *
 * @param session the backend session to edit against: its client performs the
 *  reads and the save, its store keeps the saved snapshot, and its scope is the
 *  parent of every job started here.
 * @param networkMonitor the device's connectivity, read once per [open]. An open
 *  the monitor reports as offline sends nothing at all — the draft it cannot seed
 *  would be a revision the device has not read.
 * @param editorId the identity this editor registers its dirty state under.
 * @param reportDirtyState where the dirty verdict goes: called with [editorId] on
 *  every change, and with false when the editor is closed. Defaults to nowhere, so
 *  a screen that does not gate backend changes needs no wiring. */
class CardEditorViewModel(
    private val session: BackendSession,
    private val networkMonitor: NetworkMonitor,
    val editorId: UUID = UUID.randomUUID(),
    private val reportDirtyState: (UUID, Boolean) -> Unit = { _, _ -> },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(CardEditState())

    /** Everything the editor shows, current and every later change. Read-only:
     *  the only way in is a user action on this type. */
    val state: StateFlow<CardEditState> = _state.asStateFlow()

    /** The job of the session being edited against. Cancelling it — which is what
     *  replacing a backend does — cancels every read and save started here. */
    private val sessionJob: Job = checkNotNull(session.scope.coroutineContext[Job]) {
        "a backend session owns a job"
    }

    /** Everything asynchronous this type starts. Its job is a child of
     *  [sessionJob], so a session swap reaches it without a poll, and [close]
     *  cancels it, so nothing outlives the editor.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the identity and
     *  dirty flags below single-writer: the public methods run on the UI thread and
     *  every continuation that could touch them is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob(sessionJob) + Dispatchers.Main)

    /** Bumped once per started operation, so no two operations share an identity. */
    private var nextOperationId = 0

    /** The identity of the operation whose answer may still reach this editor, or
     *  null once it has been retired or cancelled. */
    private var activeOperationId: Int? = null

    /** The job of the operation [activeOperationId] belongs to. Held rather than
     *  merely started: retiring an operation is what cancels it, and cancelling the
     *  client call underneath it is what stops a request nobody will read. */
    private var workJob: Job? = null

    /** Whether the automatic re-read after a `412` is still on its way. The phase
     *  is already [CardEditPhase.CONFLICT] by then, so it cannot say this. */
    private var rereadInFlight = false

    /** The latest card this editor read from the server: the document the draft is
     *  compared against when nothing is on review, and the source of the revision a
     *  save submits against. It only ever moves with a card the client actually
     *  read, so a submission is never built on a number that was inferred. */
    private var comparisonCard: CardEnvelope? = null

    /** The content this editor last read from this backend or saved to it: what a
     *  draft is compared against to decide whether unsaved writing exists. A
     *  deliberate reload does not move it, because a reload changes the comparison
     *  card and not what the writer has already saved. */
    private var loadedContent: CardContent? = null

    /** The dirty verdict last reported to [reportDirtyState], so it is called on a
     *  change and not on every state publication. */
    private var reportedDirty = false

    // ---- the flags the form reads ------------------------------------------

    /** Whether an explicit save would send anything.
     *
     *  All of these must hold: a draft exists, it carries no open validation
     *  problem, a revision was actually read, and the draft's list structure still
     *  matches the card the next PUT would replace. After a conflict or a deliberate
     *  reload the read must also have *succeeded* —
     *  [CardEditState.persistedForReview] present — because the revision to submit
     *  against is only known from a card the client read. No phase ever sends
     *  anything by itself: [CardEditPhase.SAVING] is a PUT already on its way, and
     *  [CardEditPhase.LOADING_FAILED] and [CardEditPhase.RELOAD_FAILED] are retries
     *  of a read, not of a save. */
    val canSubmit: Boolean get() = canSubmit(_state.value)

    /** Whether the draft's editable list structure — target labels, per-target
     *  variant and warning counts, usage-note count — still matches the card the
     *  next PUT would replace: the card on review after a conflict or a reload, and
     *  otherwise the card being edited. True when nothing is known about the
     *  persisted card, because the PUT replaces the full content and the form cannot
     *  show entries the stored card has or lacks. */
    val structureMatchesPersisted: Boolean
        get() {
            val current = _state.value
            return structureMatches(current.draft, comparisonOf(current))
        }

    /** Whether a deliberate re-read of the current card can be asked for: the card
     *  is known, the draft is retained, and no operation is in flight. A failed
     *  *initial* read is not here — it has no draft to retain and nothing to review,
     *  so its retry goes through [retryOpen]. */
    val canReload: Boolean get() = canReload(_state.value)

    /** Whether this editor holds writing the backend does not: the draft differs
     *  from the content this editor last read from this backend or saved to it.
     *  Nothing is dirty before the first open lands and nothing stays dirty after a
     *  save lands. */
    val isDirty: Boolean
        get() {
            val draft = _state.value.draft ?: return false
            val loaded = loadedContent ?: return true
            return draft != loaded
        }

    // ---- open and its retry ------------------------------------------------

    /** Open [cardId] for editing: read the card over the network — never from the
     *  device's own cache, because the revision to submit against must be the one
     *  the backend holds — and seed the full draft at that revision.
     *
     *  Anything still in flight is retired first, so a selection change silences
     *  the read or save it replaced: its answer cannot land on this card. An open
     *  the connectivity monitor reports as offline sends nothing at all and ends in
     *  [CardEditPhase.LOADING_FAILED] with [MobileFailure.Offline] beside it, which
     *  [retryOpen] answers once the device has a network again. */
    fun open(cardId: UUID) {
        // A job launched on a retired session never runs, so LOADING would never end.
        if (!session.scope.isActive) return
        retireWork()
        comparisonCard = null
        loadedContent = null
        publish { CardEditState(phase = CardEditPhase.LOADING, cardId = cardId) }

        if (!networkMonitor.connected.value) {
            publish { current ->
                current.copy(phase = CardEditPhase.LOADING_FAILED, failure = MobileFailure.Offline)
            }
            return
        }

        val id = beginOperation()
        val captured = session
        workJob = workScope.launch { runOpen(id, captured, cardId) }
    }

    /** Retry a failed *initial* read: re-runs [open], so a successful retry enters
     *  [CardEditPhase.EDITING] with the card's current content as the draft at its
     *  current revision. A no-op in every other phase — a draft that exists is
     *  retried through [reloadCurrent], which keeps it. */
    fun retryOpen() {
        val current = _state.value
        if (current.phase != CardEditPhase.LOADING_FAILED) return
        val cardId = current.cardId ?: return
        open(cardId)
    }

    private suspend fun runOpen(id: Int, captured: BackendSession, cardId: UUID) {
        val outcome: ReadOutcome = read(captured, cardId)
        when (outcome) {
            is ReadOutcome.Found -> {
                val card = outcome.fetched.card
                // The card the draft is measured against moves *before* the state that
                // seeds the draft from it, so the dirty verdict the publication reports
                // is computed against the card that produced the draft and not against
                // the one it replaced. A landing that was retired puts the old anchors
                // back: a retired read changes nothing about the editor at all.
                val heldComparison = comparisonCard
                val heldContent = loadedContent
                comparisonCard = card
                loadedContent = card.content
                val landed = land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.EDITING,
                        draft = card.content,
                        submitRevision = card.revision,
                        persistedForReview = null,
                        validationErrors = validationFor(card.content, card),
                        failure = null,
                        saved = null,
                    )
                }
                if (!landed) {
                    comparisonCard = heldComparison
                    loadedContent = heldContent
                }
            }

            is ReadOutcome.Missing ->
                land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.LOADING_FAILED,
                        failure = FailureMapper.from(outcome.error),
                    )
                }
        }
    }

    // ---- the draft ----------------------------------------------------------

    /** Record [draft] as the writer's work and re-state its verdict.
     *
     *  The draft is kept whatever the verdict says: an edit that turns out invalid
     *  moves an open editor to [CardEditPhase.INVALID] with its problems listed, and
     *  an edit beside a conflict or a failed save keeps the conflict or the failure
     *  phase — the verdict about the *card* is still true — while refreshing the
     *  errors and the structure verdict against the card the next PUT would replace.
     *  Nothing is sent, and no read is retired: typing is not an operation. */
    fun updateDraft(draft: CardContent) {
        val current = _state.value
        if (current.draft == null) return
        val editable = when (current.phase) {
            CardEditPhase.EDITING,
            CardEditPhase.INVALID,
            CardEditPhase.SAVED,
            CardEditPhase.CONFLICT,
            CardEditPhase.RELOADED,
            CardEditPhase.RELOAD_FAILED,
            CardEditPhase.FAILED,
            -> true

            CardEditPhase.IDLE,
            CardEditPhase.LOADING,
            CardEditPhase.LOADING_FAILED,
            CardEditPhase.SAVING,
            -> false
        }
        if (!editable) return

        publish { before ->
            val issues = editIssues(draft, comparisonOf(before))
            before.copy(
                phase = revalidatedPhase(before.phase, draft, issues),
                draft = draft,
                validationErrors = issues,
            )
        }
    }

    /** Keep the phase that names the writer's situation and move only an open
     *  editor between [CardEditPhase.EDITING] and [CardEditPhase.INVALID] as its
     *  draft passes or fails the edit checks. A [CardEditPhase.SAVED] editor is
     *  open again as soon as the draft differs from the saved content. */
    private fun revalidatedPhase(
        phase: CardEditPhase,
        draft: CardContent,
        issues: List<ValidationIssue>,
    ): CardEditPhase {
        val open = phase == CardEditPhase.EDITING ||
            phase == CardEditPhase.INVALID ||
            (phase == CardEditPhase.SAVED && draft != loadedContent)
        return when {
            !open -> phase
            issues.isEmpty() -> CardEditPhase.EDITING
            else -> CardEditPhase.INVALID
        }
    }

    // ---- save ---------------------------------------------------------------

    /** Put the complete recorded draft on the backend as a replacement of the card
     *  it read, with the exact revision it read as the precondition: one PUT, and on
     *  `412` one uncached re-read.
     *
     *  A no-op unless [canSubmit] holds, and the draft's verdict is recomputed here
     *  rather than trusted from the last publication, so the body that leaves is the
     *  body these checks accepted — including its size. An invalid draft lands in
     *  [CardEditPhase.INVALID] with its problems and sends nothing; the draft, the
     *  revision and any card on review all stay where they were. */
    fun save() {
        val current = _state.value
        val cardId = current.cardId ?: return
        val revision = current.submitRevision ?: return
        val draft = current.draft ?: return
        if (!canSubmit(current)) return
        if (!session.scope.isActive) return

        val issues = editIssues(draft, comparisonOf(current))
        if (issues.isNotEmpty()) {
            publish { before ->
                before.copy(
                    phase = CardEditPhase.INVALID,
                    validationErrors = issues,
                    failure = null,
                )
            }
            return
        }

        retireWork()
        publish { before ->
            before.copy(
                phase = CardEditPhase.SAVING,
                validationErrors = emptyList(),
                failure = null,
                saved = null,
            )
        }
        val id = beginOperation()
        val captured = session
        workJob = workScope.launch { runSave(id, captured, cardId, revision, draft) }
    }

    private suspend fun runSave(id: Int, captured: BackendSession, cardId: UUID, revision: Long, draft: CardContent) {
        val outcome: SaveOutcome = try {
            SaveOutcome.Stored(captured.client.saveCard(id = cardId, content = draft, revision = revision))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            if (failure == ClientFailure.Conflict) SaveOutcome.Stale else SaveOutcome.Refused(failure)
        } catch (refusal: SerializationException) {
            // The body these checks accepted could not be encoded: an answer this
            // contract cannot explain, which is no verdict on the draft.
            SaveOutcome.Refused(ClientFailure.InvalidResponse)
        }

        when (outcome) {
            is SaveOutcome.Stored -> onSaved(id, captured, outcome.fetched)
            SaveOutcome.Stale -> onStalePut(id, captured, cardId)

            is SaveOutcome.Refused ->
                land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.FAILED,
                        failure = FailureMapper.from(outcome.error),
                    )
                }
        }
    }

    /** Adopt the stored card and write it into this scope's cache.
     *
     *  The store write happens before the state lands and is deliberately *not*
     *  cancelled by a retirement: the save already reached the backend, so the
     *  snapshot it produced belongs to that save whether or not the writer is still
     *  looking at it. A cache write on its own appends no device-history row (ADR
     *  0001 item 10, "Reading adds nothing" — a correction is not a lookup), and a
     *  store that refuses it takes nothing back from the save: the stored card is
     *  adopted all the same and [MobileFailure.Storage] is reported *beside* it. */
    private suspend fun onSaved(id: Int, captured: BackendSession, fetched: FetchedCard) {
        val storageRefusal: Throwable? = try {
            withContext(NonCancellable) { captured.store.upsert(fetched.card) }
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (refusal: Exception) {
            refusal
        }

        val card = fetched.card
        val heldComparison = comparisonCard
        val heldContent = loadedContent
        comparisonCard = card
        loadedContent = card.content
        val landed = land(id, captured) { current ->
            current.copy(
                phase = CardEditPhase.SAVED,
                draft = card.content,
                submitRevision = card.revision,
                persistedForReview = null,
                validationErrors = validationFor(card.content, card),
                failure = if (storageRefusal == null) null else MobileFailure.Storage,
                saved = fetched,
            )
        }
        if (!landed) {
            comparisonCard = heldComparison
            loadedContent = heldContent
        }
    }

    /** The one automatic re-read a stale PUT earns: exactly one uncached GET, and
     *  no PUT of any kind.
     *
     *  A card found moves the revision to submit against and goes on review, and the
     *  retained draft is re-stated against it — so a structure that diverged is
     *  reported and unsubmittable in the same breath, and the writer sees both the
     *  current card and their own text. A failed re-read leaves the revision alone:
     *  the current revision is then *unknown*, and the only way to a number worth a
     *  `If-Match` is a read the writer asks for. */
    private suspend fun onStalePut(id: Int, captured: BackendSession, cardId: UUID) {
        // The conflict is announced when the PUT is refused and not when the re-read
        // answers: the writer's card moved the moment the backend said so. Whatever was
        // on review comes off it at that moment — it is no longer known to be current,
        // and Save stays disabled until a read says what is.
        rereadInFlight = true
        val announced = land(id, captured) { current ->
            current.copy(
                phase = CardEditPhase.CONFLICT,
                persistedForReview = null,
                failure = null,
                saved = null,
            )
        }
        if (!announced) return

        val outcome = read(captured, cardId)
        rereadInFlight = false
        when (outcome) {
            is ReadOutcome.Found -> {
                val card = outcome.fetched.card
                val heldComparison = comparisonCard
                comparisonCard = card
                val landed = land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.CONFLICT,
                        persistedForReview = card,
                        submitRevision = card.revision,
                        validationErrors = validationFor(current.draft, card),
                        failure = null,
                        saved = null,
                    )
                }
                if (!landed) comparisonCard = heldComparison
            }

            // Nothing to compare against and no revision to submit: the draft's
            // verdict stays the one it has against the card the draft was built from,
            // and the read's own failure is what the writer is told.
            is ReadOutcome.Missing ->
                land(id, captured) { current ->
                    current.copy(failure = FailureMapper.from(outcome.error))
                }
        }
    }

    // ---- deliberate reload for review ---------------------------------------

    /** Read the current card again **without touching the draft**, so the writer can
     *  compare their own text against what is stored before deciding anything. The
     *  revision read here becomes the one an explicit re-submit carries. A no-op
     *  unless [canReload] holds. */
    fun reloadCurrent() {
        val current = _state.value
        val cardId = current.cardId ?: return
        if (!canReload(current)) return
        if (!session.scope.isActive) return

        retireWork()
        publish { before -> before.copy(phase = CardEditPhase.LOADING, failure = null) }
        val id = beginOperation()
        val captured = session
        workJob = workScope.launch { runReload(id, captured, cardId) }
    }

    private suspend fun runReload(id: Int, captured: BackendSession, cardId: UUID) {
        when (val outcome = read(captured, cardId)) {
            is ReadOutcome.Found -> {
                val card = outcome.fetched.card
                val heldComparison = comparisonCard
                comparisonCard = card
                val landed = land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.RELOADED,
                        persistedForReview = card,
                        submitRevision = card.revision,
                        validationErrors = validationFor(current.draft, card),
                        failure = null,
                        saved = null,
                    )
                }
                if (!landed) comparisonCard = heldComparison
            }

            is ReadOutcome.Missing ->
                land(id, captured) { current ->
                    current.copy(
                        phase = CardEditPhase.RELOAD_FAILED,
                        failure = FailureMapper.from(outcome.error),
                    )
                }
        }
    }

    // ---- closing ------------------------------------------------------------

    /** Close the editor: retire and cancel whatever is in flight and drop the draft.
     *  No save is issued — closing is not a save — and a cancelled operation's answer
     *  lands nowhere, because its identity went with the cancellation. Closing also
     *  clears the dirty registration: an editor that is gone holds no unsaved work. */
    fun cancel() {
        retireWork()
        comparisonCard = null
        loadedContent = null
        publish { CardEditState() }
    }

    /** Cancel everything this editor started and stop it starting anything else,
     *  dropping the dirty registration on the way out.
     *
     *  This is the teardown [onCleared] runs, exposed so a caller that owns the view
     *  model's lifetime by hand — a JVM test, for instance — can end the work it
     *  started instead of leaving it parked. */
    override fun close() {
        retireWork()
        workScope.cancel()
        comparisonCard = null
        loadedContent = null
        if (reportedDirty) {
            reportedDirty = false
            reportDirtyState(editorId, false)
        }
    }

    override fun onCleared() {
        close()
    }

    // ---- validation ---------------------------------------------------------

    /** The draft's verdict against the card a save would replace: the shared edit
     *  checks — the draft's own issues, the verbatim source and the fixed list
     *  structure — then this type's whole-body cap. An empty list means the content
     *  may be PUT. */
    private fun editIssues(draft: CardContent, comparison: CardEnvelope?): List<ValidationIssue> {
        val issues = comparison?.let { CardContentValidator.validateEdit(draft, it.content) }.orEmpty()
        return issues + bodyCapIssue(draft)
    }

    /** The verdict on the size of the body this draft would produce, or nothing when
     *  it fits — or when it is not something the encoder can size, because a document
     *  the structural checks already refused is refused either way. */
    private fun bodyCapIssue(draft: CardContent): List<ValidationIssue> {
        val bodyBytes = runCatching { WireJson.encodeContent(draft).size }.getOrNull() ?: return emptyList()
        return if (bodyBytes > MAX_PUT_BODY_BYTES) {
            listOf(ValidationIssue(PATH_BODY, CODE_PAYLOAD_TOO_LARGE))
        } else {
            emptyList()
        }
    }

    /** The current verdict for [draft] against [comparison], and nothing at all when
     *  there is no draft to judge. */
    private fun validationFor(draft: CardContent?, comparison: CardEnvelope?): List<ValidationIssue> =
        draft?.let { editIssues(it, comparison) }.orEmpty()

    // ---- derived flags ------------------------------------------------------

    private fun canSubmit(candidate: CardEditState): Boolean {
        val draft = candidate.draft ?: return false
        val revision = candidate.submitRevision ?: return false
        if (candidate.validationErrors.isNotEmpty()) return false
        return when (candidate.phase) {
            CardEditPhase.EDITING, CardEditPhase.SAVED, CardEditPhase.FAILED ->
                structureMatches(draft, comparisonOf(candidate))

            // A conflict or a reload is only a way forward once its read answered:
            // the revision to submit against is known only from a card the client
            // actually read, so a failed re-read keeps Save disabled.
            CardEditPhase.CONFLICT, CardEditPhase.RELOADED ->
                candidate.persistedForReview != null && structureMatches(draft, comparisonOf(candidate))

            CardEditPhase.IDLE,
            CardEditPhase.LOADING,
            CardEditPhase.LOADING_FAILED,
            CardEditPhase.SAVING,
            CardEditPhase.INVALID,
            CardEditPhase.RELOAD_FAILED,
            -> false
        }
    }

    /** Whether a deliberate re-read of [candidate]'s card may be asked for: the editor
     *  holds a draft, the card it belongs to is known, and no operation is in flight.
     *  A failed *initial* read is not here — it has no draft, and its retry is
     *  [retryOpen]. */
    private fun canReload(candidate: CardEditState): Boolean {
        if (candidate.cardId == null || candidate.draft == null) return false
        if (rereadInFlight) return false
        return when (candidate.phase) {
            CardEditPhase.EDITING,
            CardEditPhase.INVALID,
            CardEditPhase.SAVED,
            CardEditPhase.CONFLICT,
            CardEditPhase.RELOADED,
            CardEditPhase.RELOAD_FAILED,
            CardEditPhase.FAILED,
            -> true

            CardEditPhase.IDLE,
            CardEditPhase.LOADING,
            CardEditPhase.LOADING_FAILED,
            CardEditPhase.SAVING,
            -> false
        }
    }

    /** Whether [draft]'s editable list counts match [comparison]'s, or true when
     *  nothing is known about the persisted card. */
    private fun structureMatches(draft: CardContent?, comparison: CardEnvelope?): Boolean {
        if (draft == null) return true
        if (comparison == null) return true
        return CardContentValidator.structureMatches(draft, comparison.content)
    }

    /** The card the next PUT would replace: the one on review after a conflict or a
     *  deliberate reload, and otherwise the card currently being edited. */
    private fun comparisonOf(candidate: CardEditState): CardEnvelope? =
        candidate.persistedForReview ?: comparisonCard

    // ---- operation identity -------------------------------------------------

    /** Retire the operation in flight, if any: its identity goes and its call is
     *  cancelled, so a superseded or cancelled read or save stops rather than running
     *  on to an answer nobody will read. */
    private fun retireWork() {
        activeOperationId = null
        workJob?.cancel()
        workJob = null
        rereadInFlight = false
    }

    /** Start one operation and return its identity. */
    private fun beginOperation(): Int {
        nextOperationId += 1
        activeOperationId = nextOperationId
        return nextOperationId
    }

    /** Whether [id] is still the operation this editor reports for, on a session that
     *  is still live. Checked inside the state update, so a retirement that lands
     *  while an answer is being handled is seen by the same compare-and-set that
     *  writes it: a retired operation either changes the editor or changes nothing. */
    private fun isLive(id: Int, captured: BackendSession): Boolean =
        activeOperationId == id && captured.scope.isActive

    private fun land(
        id: Int,
        captured: BackendSession,
        transform: (CardEditState) -> CardEditState,
    ): Boolean {
        var landed = false
        publish { current ->
            if (isLive(id, captured)) {
                landed = true
                transform(current)
            } else {
                current
            }
        }
        return landed
    }

    // ---- reads --------------------------------------------------------------

    /** What one uncached read of a card ended as. */
    private sealed interface ReadOutcome {

        /** The backend answered with the card it holds now. */
        data class Found(val fetched: FetchedCard) : ReadOutcome

        /** The read failed, so what the backend holds is unknown. */
        data class Missing(val error: ClientFailure) : ReadOutcome
    }

    /** One `GET /cards/{id}` through the typed client: the current card, never a
     *  cached one — this client configures no response cache at all, and the editor
     *  never answers its own reads from the device's store.
     *
     *  Cancellation is rethrown and never typed: a caller that went away is not a
     *  failure a writer should be told about, and it outranks anything the transport
     *  reported at the same moment. */
    private suspend fun read(captured: BackendSession, cardId: UUID): ReadOutcome =
        try {
            ReadOutcome.Found(captured.client.fetchCard(cardId))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            ReadOutcome.Missing(failure)
        } catch (refusal: SerializationException) {
            ReadOutcome.Missing(ClientFailure.InvalidResponse)
        }

    // ---- state plumbing -----------------------------------------------------

    /** Publish one whole editor state and report the dirty verdict it implies.
     *
     *  Every mutation of [_state] runs here, on the main dispatcher, which is what
     *  makes the identity checks above single-writer and the dirty reporting
     *  edge-triggered rather than a repetition on every publication. */
    private inline fun publish(transform: (CardEditState) -> CardEditState) {
        _state.update(transform)
        val dirty = isDirty
        if (dirty != reportedDirty) {
            reportedDirty = dirty
            reportDirtyState(editorId, dirty)
        }
    }
}
