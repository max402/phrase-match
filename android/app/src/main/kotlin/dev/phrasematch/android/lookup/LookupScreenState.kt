package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.CardEnvelope

// Everything the lookup screen shows at one moment, in one immutable value.
//
// The screen has two independent sources, and no single state can express both.
// [LookupState] is the *delivery* half — the states of one submitted lookup,
// named exactly as `contract/fixtures/mobile/lookup-scenarios.json` names them —
// and knows nothing about the device's own memory of the phrase. A submission is
// more than a request, though: it first reads the phrase's snapshot in the active
// backend scope (ADR 0001 item 11), and that snapshot is what the user reads while
// the refresh runs, after a refresh fails, and when the network is not there at
// all. So this value carries both halves, plus what to say about what went wrong
// and whether a live refresh of what is on screen is still running.
//
// - [lookup] is the delivery state exactly as the client produced it.
// - [cachedCard] is this scope's read-only snapshot for the phrase: content the
//   device stored, never a live delivery, and reading it sent nothing and wrote
//   nothing (item 10, "Reading adds nothing"). It survives a failed refresh and a
//   cancellation precisely because item 11 separates the two halves, and a
//   snapshot on screen is never a reason to send anything.
// - [failure] is what to tell the user, in the form [MobileFailure] gives. It is
//   null whenever nothing went wrong — including while a snapshot sits beside an
//   in-flight or completed refresh — and it is the *separate* channel a storage
//   warning travels on, so a card that arrived and could not be saved stays
//   visible as a success with its own warning beside it.
// - [isRefreshing] says whether a live refresh of what is on screen is still
//   running: it is what turns [cachedCard] from "the answer" into "what this
//   device already had, with the backend still working on it". It is false for a
//   submission that never reached a network, because for that one nothing is
//   being refreshed.
//
// One `data class` on purpose: a snapshot arriving while a lookup is in flight and
// a failure arriving beside a snapshot are each one change to render, and a test
// can assert a whole screen instead of picking its fields apart.

/** One complete screen state. */
data class LookupScreenState(
    /** The text in the input field, which is what [LookupViewModel.setPhrase]
     *  puts there and nothing else changes. */
    val phrase: String = "",

    /** The delivery state of the lookup the user submitted. */
    val lookup: LookupState = LookupState.Idle,

    /** This scope's read-only cached snapshot for the phrase, when the device has
     *  one. */
    val cachedCard: CardEnvelope? = null,

    /** What to tell the user about what went wrong, when something did. */
    val failure: MobileFailure? = null,

    /** Whether a live refresh of what is on screen is still running. */
    val isRefreshing: Boolean = false,
)
