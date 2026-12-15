package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.LookupStreamErrorCode

/**
 * What one [LookupService.lookup] call decided, independent of whether the
 * transport survived to deliver it. The event stream is for the client; this
 * result is for the code that owns capacity, logging, and what to do next.
 *
 * The two success cases are distinct types on purpose: a [StoredHit] came
 * from the database and never reached the provider, a [GeneratedHit] paid a
 * generation and committed its card. They behave differently downstream —
 * a stored hit held no generation slot and needs none returned — and §6
 * measures the two cohorts separately.
 *
 * Every case reports [terminalEventEmitted]: whether the terminal event
 * (`complete` or `lookup_error`) was delivered to the sink. It can be
 * `false` while the data outcome stands — the card committed and then the
 * stream broke, which §4 allows: "if the server continues after disconnect
 * and commits, the completed lookup is visible in history".
 */
sealed interface LookupResult {
    val terminalEventEmitted: Boolean

    /**
     * The stored card answered and the provider was not called. In the
     * default mode the hit's history row is recorded in the same step that
     * read the card; a [LookupMode.REVIEWED_ONLY] read (#34) serves the
     * stored completion from its probe alone and records no history.
     */
    data class StoredHit(val card: Card, override val terminalEventEmitted: Boolean) : LookupResult

    /** A generation validated, committed with its history row, and its card completed. */
    data class GeneratedHit(val card: Card, override val terminalEventEmitted: Boolean) : LookupResult

    /**
     * The lookup ended in a typed stream failure: [code] names it (§4), and
     * nothing was persisted by it — a contention, capacity, provider, output,
     * or storage failure leaves no partial card and no partial history.
     */
    data class Rejected(val code: LookupStreamErrorCode, override val terminalEventEmitted: Boolean) : LookupResult

    /**
     * The sink broke before any persistence decision, so the lookup stopped
     * with nothing written and no terminal event delivered — §4's
     * "a failed send aborts the request before persistence, there is no
     * history entry". The generation slot the lookup held was released like
     * on every other exit.
     */
    data object Interrupted : LookupResult {
        override val terminalEventEmitted: Boolean = false
    }
}
