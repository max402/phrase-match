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
 * one place: a reservation belongs to one owner, one policy window and one job
 * at a time, and the job id is what makes a reconnect safe. Re-reserving the
 * same job in the same window returns the original reservation instead of a
 * second one, which is the whole point of the user story — one job uses at most
 * one reservation.
 *
 * The quota dimensions and the settlement rule are the owner's "all defaults"
 * answer to this ticket's open questions, implemented as the written defaults:
 *
 * - **Dimensions and windows.** An allowance is scoped by owner, by policy and
 *   by a fixed window. The window is a whole number of minutes long, anchored
 *   at the Unix epoch, and computed from the clock the store injects — the same
 *   instant is in the same window on every connection, and crossing a window
 *   boundary starts the next window's allowance fresh.
 * - **Limits for anonymous and signed-in development users.** One seeded
 *   development policy, [POLICY_ID], carries one limit for every owner: the
 *   ledger tells owners apart by [LookupOwnerId] alone and draws no
 *   anonymous/account distinction of its own. Policies are rows, so a test
 *   policy — or any future per-principal policy — is data, not code.
 * - **Rejected and timed-out calls.** A refused call ([QuotaDecision.Exhausted])
 *   consumes nothing: no provider call follows it and it writes no row. A call
 *   that times out keeps its charge: the reservation is made at admission,
 *   before the provider call, and a timed-out call has already reached the
 *   provider, so nothing in this ticket releases it.
 *
 * Charging stored reads is out of scope: stored lookups never reach this seam
 * in mvp-job-generation. Live provider billing and HTTP rate limits are out of
 * scope too — this is the allowance ledger, not the meter.
 */
interface GenerationQuota {

    companion object {
        /**
         * The id of the one development policy V9 seeds: the same limit for
         * anonymous and signed-in owners, ten reservations per fixed hour.
         * [reserve] always spends this policy; a test that needs a different
         * limit or window replaces the seeded row's values.
         */
        const val POLICY_ID: String = "mvp-generation"
    }

    /**
     * Reserves one unit of [owner]'s allowance for [jobId] inside the owner's
     * current policy window, atomically: the limit check and the reservation
     * are one decision on one connection, and one owner's window is serialized
     * against that owner's own concurrent reservations.
     *
     * - The job holds no reservation in this window and the allowance is not
     *   full: a new reservation is written and [QuotaDecision.Reserved] answers
     *   with the instant it was charged.
     * - The job already holds a reservation in this window — a reconnect or a
     *   retry: the original [QuotaDecision.Reserved] answers with the instant
     *   the original reservation was charged, and nothing is written.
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