package app.phrasematch.storage

import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.GenerationQuota
import app.phrasematch.lookup.QuotaDecision
import app.phrasematch.storage.jooq.tables.GenerationQuotaPolicies
import app.phrasematch.storage.jooq.tables.GenerationQuotaReservations
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * GH-154: the [GenerationQuota] on jOOQ against PostgreSQL, over the V9
 * `generation_quota_policies` and `generation_quota_reservations` tables, in
 * the same shape as [JooqLookupJobStore] — generated models (#147),
 * `DSL.using(dataSource)`, one unit of work per operation, finished values out.
 *
 * [reserve] is one transaction whose statements are one decision the database
 * makes rather than a race the caller has to survive:
 *
 * 1. The policy row is read for the limit and the window length. A missing
 *    policy is a storage failure, not a refusal: nothing about the owner was
 *    decided.
 * 2. The window is computed from the injected [clock] — an epoch-anchored
 *    whole number of `window_minutes` — and the transaction takes a
 *    PostgreSQL advisory lock keyed by that owner, that policy and that
 *    window. Every reservation of one owner's window, from every connection,
 *    serializes on that one lock, so the count and the insert below cannot be
 *    separated by a concurrent reservation of the same owner. The lock is
 *    transaction-scoped: PostgreSQL drops it when this transaction ends, and a
 *    crashed holder costs nothing.
 * 3. Under the lock, this job's reservation in this window is read first. A
 *    row there is the job's own — the primary key holds one per
 *    (owner, policy, window, job) — and the original [QuotaDecision.Reserved]
 *    answers with the instant it was charged. That read is what makes a
 *    reconnect or a retry free: the job never buys a second reservation.
 * 4. Only then is the window counted and the allowance decided: `limit` rows
 *    already held means [QuotaDecision.Exhausted] and no write, so a refused
 *    call consumes nothing; otherwise one reservation row is written, charged
 *    at the clock's instant, and [QuotaDecision.Reserved] answers with it.
 *
 * The clock is injected, never the database's: the window boundary, the
 * charged instant and the answers a test pins with a fixed clock are the same
 * values production writes. Instants are truncated to microseconds before
 * either use, matching [JooqLookupJobStore]'s lease handling, so a value on
 * the wire equals a value in the row.
 *
 * There is no release path here on purpose. The approved settlement rule for
 * this ticket is that a timed-out provider call keeps its charge — the
 * reservation is made at admission, before the provider call — while a refused
 * call never wrote a row to release. Releasing a charge belongs to a later
 * ticket if one ever decides it should exist.
 */
@Repository
class JooqGenerationQuota(
    dataSource: DataSource,
    private val clock: Clock,
) : GenerationQuota {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val policies = GenerationQuotaPolicies.GENERATION_QUOTA_POLICIES

    private val reservations = GenerationQuotaReservations.GENERATION_QUOTA_RESERVATIONS

    override fun reserve(owner: LookupOwnerId, jobId: UUID): QuotaDecision =
        translatingFailures("the generation quota was not reserved") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                val policy = tx
                    .select(policies.RESERVATION_LIMIT, policies.WINDOW_MINUTES)
                    .from(policies)
                    .where(policies.ID.eq(GenerationQuota.POLICY_ID))
                    .fetchOne()
                    ?: throw JooqDataAccessException(
                        "the quota policy \"${GenerationQuota.POLICY_ID}\" is not seeded in generation_quota_policies",
                    )

                // One clock reading decides the window and the charge, so a
                // reservation can never straddle two windows.
                val now = clock.instant()
                val window = PolicyWindow.of(now, policy[policies.WINDOW_MINUTES].toLong() * 60)

                // One owner's whole window, every connection: the count below
                // and the insert under it are one decision inside this lock.
                tx.execute(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                    "${owner.value}:${GenerationQuota.POLICY_ID}:${window.startedAt}",
                )

                // The job's own reservation in this window, if it holds one:
                // the retry answers with the original charge and writes nothing.
                val original = tx
                    .select(reservations.RESERVED_AT)
                    .from(reservations)
                    .where(windowCondition(owner, window).and(reservations.JOB_ID.eq(jobId)))
                    .fetchOne()
                if (original != null) {
                    return@transactionResult QuotaDecision.Reserved(
                        original.get(reservations.RESERVED_AT, Instant::class.java),
                    )
                }

                val limit = policy[policies.RESERVATION_LIMIT]
                val used = tx.fetchCount(reservations, windowCondition(owner, window))
                if (used >= limit) {
                    return@transactionResult QuotaDecision.Exhausted(limit, window.startedAt, window.endsAt)
                }

                val chargedAt = now.truncatedTo(ChronoUnit.MICROS)
                tx.insertInto(reservations)
                    .set(reservations.OWNER_ID, owner.value)
                    .set(reservations.POLICY_ID, GenerationQuota.POLICY_ID)
                    .set(reservations.WINDOW_STARTED_AT, window.startedAt.atOffset(ZoneOffset.UTC))
                    .set(reservations.JOB_ID, jobId)
                    .set(reservations.RESERVED_AT, chargedAt.atOffset(ZoneOffset.UTC))
                    .execute()

                QuotaDecision.Reserved(chargedAt)
            }
        }

    /** This owner, this policy, this window — the whole allowance count. */
    private fun windowCondition(owner: LookupOwnerId, window: PolicyWindow): Condition =
        reservations.OWNER_ID.eq(owner.value)
            .and(reservations.POLICY_ID.eq(GenerationQuota.POLICY_ID))
            .and(reservations.WINDOW_STARTED_AT.eq(window.startedAt.atOffset(ZoneOffset.UTC)))

    /**
     * jOOQ reports a failed statement as its own `DataAccessException` (after
     * its own rollback, inside a transaction), outside Spring's DAO hierarchy.
     * The verdict a route draws from a failed reservation — a retryable storage
     * failure — is decided on that hierarchy, so the failure is translated at
     * this boundary, the way [JooqLookupJobStore] translates it.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }

    /**
     * One epoch-anchored fixed window: the instant the window started and the
     * instant it ends, both computed from one clock reading so a reservation
     * can never straddle two windows. [windowSeconds] is the policy's
     * `window_minutes` in seconds.
     */
    private data class PolicyWindow(val startedAt: Instant, val endsAt: Instant) {

        companion object {
            fun of(now: Instant, windowSeconds: Long): PolicyWindow {
                val truncated = now.truncatedTo(ChronoUnit.MICROS)
                val anchored = Instant.ofEpochSecond(Math.floorDiv(truncated.epochSecond, windowSeconds) * windowSeconds)
                return PolicyWindow(anchored, anchored.plusSeconds(windowSeconds))
            }
        }
    }
}