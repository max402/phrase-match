package app.phrasematch.lookup

import app.phrasematch.identity.LookupOwnerId
import java.time.Instant
import java.util.UUID

/**
 * GH-154: the durable generation allowance — the persistence seam
 * [app.phrasematch.storage.JooqGenerationQuota] implements, over the V9
 * `generation_quota_policies` and `generation_quota_reservations` tables.
 *
 * PoC admission is process-local, so one job can spend its allowance again on
 * every reconnect. This ledger makes the allowance durable and decides it in
 * one place: a reservation belongs to one owner, one policy and one job at a
 * time, and the job id is what makes a reconnect safe. A job reserves once —
 * even across a window roll — so re-reserving the same job returns the
 * original reservation instead of a second one, which is the whole point of
 * the user story: one job uses at most one reservation.
 *
 * The quota dimensions and the settlement rule are the owner's "all defaults"
 * answer to this ticket's open questions, implemented as the written Default A:
 *
 * - **Dimensions and windows.** An allowance is scoped by principal plus UTC
 *   day. The window is a whole number of minutes long, anchored at the Unix
 *   epoch, and computed from the clock the store injects — 1440 minutes is
 *   exactly UTC midnight to midnight, so the same instant is in the same day
 *   on every connection, and the next UTC day starts the allowance fresh.
 * - **Limits for anonymous and signed-in development users.** The seeded
 *   development policy [POLICY_ID] carries two limits per UTC day: an
 *   anonymous owner gets 20 generation jobs, and a signed-in development user
 *   — a principal `google_accounts` carries — gets 100. Policies are rows, so
 *   a test policy — or any future per-principal policy — is data, not code.
 * - **Rejected and timed-out calls.** A call that times out keeps its charge:
 *   the reservation is made at admission, before the provider call, and a
 *   timed-out call has already reached the provider, so nothing in this
 *   ticket releases it. A refused call ([QuotaDecision.Exhausted]) writes no
 *   row and consumes no allowance.
 *
 * Charging stored reads is out of scope: stored lookups never reach this seam
 * in mvp-job-generation. Live provider billing and HTTP rate limits are out of
 * scope too — this is the allowance ledger, not the meter.
 */
interface GenerationQuota {

    companion object {
        /**
         * The id of the one development policy V9 seeds under Default A: UTC-day
         * windows, 20 generation jobs per UTC day for anonymous owners and 100
         * for signed-in development users. [reserve] always spends this policy;
         * a test that needs a different limit or window replaces the seeded
         * row's values.
         */
        const val POLICY_ID: String = "mvp-generation"
    }

    /**
     * Reserves one unit of [owner]'s allowance for [jobId] inside the owner's
     * current policy window, atomically: the limit check and the reservation
     * are one decision on one connection, and one owner's window is serialized
     * against that owner's own concurrent reservations. The limit is the
     * signed-in limit when `google_accounts` carries the owner, otherwise the
     * anonymous limit.
     *
     * - The job holds no reservation under this policy and the allowance is
     *   not full: a new reservation is written and [QuotaDecision.Reserved]
     *   answers with the instant it was charged.
     * - The job already holds a reservation under this policy — a reconnect or
     *   a retry, even after the window rolled: the original
     *   [QuotaDecision.Reserved] answers with the instant the original
     *   reservation was charged, and nothing is written.
     * - The job holds no reservation and the window is full:
     *   [QuotaDecision.Exhausted] answers with the policy's limit and the
     *   window's bounds, and nothing is written — a refused call consumes no
     *   allowance.
     */
    fun reserve(owner: LookupOwnerId, jobId: UUID): QuotaDecision
}

/**
 * The typed outcome of one reservation attempt. There is no third verdict: a
 * storage failure surfaces as the store's translated data-access failure, not
 * as a decision a caller could mistake for a refusal.
 */
sealed interface QuotaDecision {

    /**
     * The allowance holds one reservation for the job. [reservedAt] is the
     * instant the reservation was charged — the original one when this call is
     * a retry of a job that already holds its reservation, so a caller can tell
     * a fresh charge from a returned one by comparing instants.
     */
    data class Reserved(val reservedAt: Instant) : QuotaDecision

    /**
     * The window is full: [limit] reservations are already held by this owner
     * in the window that started at [windowStartedAt] and ends at
     * [windowEndsAt]. Nothing was written, so the refusal itself consumes no
     * allowance, and the next window opens a fresh allowance at
     * [windowEndsAt].
     */
    data class Exhausted(
        val limit: Int,
        val windowStartedAt: Instant,
        val windowEndsAt: Instant,
    ) : QuotaDecision
}
