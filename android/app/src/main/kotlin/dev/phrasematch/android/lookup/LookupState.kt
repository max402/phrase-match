package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.PreviewEvent

// The delivery half of the lookup screen (ADR 0001 item 3): the states of one
// submitted lookup, `idle → submitting → (provisional) → complete | failed`,
// named exactly as `contract/fixtures/mobile/lookup-scenarios.json` names them.
// Only wire content appears here — a preview or a completed card the backend
// delivered, or a [MobileFailure] — and never device-side content: the cached
// snapshot the same submission reads lives in [LookupScreenState.cachedCard],
// because the two are separate sources and ADR 0001 item 11 keeps them apart.
//
// No user-facing text lives here either. A state says *what situation the screen
// is in*; the words that explain it belong to the display layer, so one set of
// strings cannot drift from one platform's wording to the other's and so a test
// can compare states without comparing prose.

/** The delivery state of the lookup the user submitted. */
sealed interface LookupState {

    /** Nothing is being looked up and nothing has been left on screen: the
     *  starting state, and where an in-flight or provisional lookup ends when
     *  the user cancels it (ADR 0001 item 5). */
    data object Idle : LookupState

    /** A submission is in flight. `accepted` keeps this state — it confirms the
     *  backend has the request, which is not content (poc-plan §6) — and a
     *  submission that never reached a backend at all passes through it only
     *  while its local work is still running. */
    data object Submitting : LookupState

    /** A `preview` frame arrived: temporary content, replaced by the completed
     *  card or cleared by a terminal failure (ADR 0001 item 4). */
    data class Provisional(val preview: PreviewEvent) : LookupState

    /** The persisted card the backend delivered. Terminal for this lookup. */
    data class Complete(val result: CompleteEvent) : LookupState

    /** A terminal failure of this lookup: the backend's own refusal, or a
     *  failure this device classified itself. Terminal for this lookup, and
     *  never a reason to send anything again by itself (item 2). */
    data class Failed(val failure: MobileFailure) : LookupState
}

/** The name the shared behavioural vectors use for one [LookupState], which is
 *  also the token [LookupViewModel] logs a transition to. A machine-readable
 *  name, not prose: it is compared against
 *  `contract/fixtures/mobile/lookup-scenarios.json`, never shown to a user. */
internal val LookupState.scenarioName: String
    get() = when (this) {
        is LookupState.Idle -> "idle"
        is LookupState.Submitting -> "submitting"
        is LookupState.Provisional -> "provisional"
        is LookupState.Complete -> "complete"
        is LookupState.Failed -> "failed"
    }
