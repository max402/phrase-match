package app.phrasematch.storage

import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.GenerationQuota
import app.phrasematch.lookup.QuotaDecision
import app.phrasematch.storage.jooq.tables.GenerationQuotaPolicies
import app.phrasematch.storage.jooq.tables.GenerationQuotaReservations
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Condition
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
 * Under the owner's Default A the allowance dimension is principal plus UTC
 * day: the seeded development policy carries `window_minutes = 1440` — exactly
 * UTC midnight to midnight from the Unix epoch — an anonymous limit of 20
 * generation jobs per UTC day, and a signed-in limit of 100. This store picks
 * between the two by whether `google_accounts` carries the owner. One job
 * reserves once under the policy, even across midnight.
 *
 * [reserve] is one transaction whose statements are one decision the database
 * makes rather than a race the caller has to survive:
 *
 * 1. The policy row is read for both limits and the window length. A missing
 *    policy is a storage failure, not a refusal: nothing about the owner was
 *    decided.
 * 2. The window is computed from the injected [clock] — an epoch-anchored
 *    whole number of `window_minutes`, a UTC day under the seeded policy — and
 *    the transaction takes a PostgreSQL advisory lock keyed by that owner and
 *    that policy (GH-348: not by the window, so two attempts of one job on
 *    either side of a window boundary take the same lock). Every reservation of
 *    one owner under this policy, from every connection, serializes on that one
 *    lock, so the count and the insert below cannot be separated by a
 *    concurrent reservation of the same owner. The lock is transaction-scoped:
 *    PostgreSQL drops it when this transaction ends, and a crashed holder
 *    costs nothing.
 * 3. Under the lock, this job's reservation under this policy is read first,
 *    with no window filter: the primary key holds one reservation per
 *    (owner, policy, job), so a row there is the job's own — a lookup started
 *    before UTC midnight and retried after it is a reconnect, not a new job —
 *    and the original [QuotaDecision.Reserved] answers with the instant it was
 *    charged. That read is what makes a reconnect or a retry free: the job
 *    never buys a second reservation.
 * 4. Only then is the allowance decided. The limit is the signed-in limit when
 *    `google_accounts` carries [LookupOwnerId.value] — the same read-only
 *    check [JooqSessionStore.isAccount] makes — otherwise the anonymous limit.
 *    `limit` rows already held in the current window means
 *    [QuotaDecision.Exhausted] and no write, so a refused call consumes
 *    nothing; otherwise one reservation row is written, charged at the clock's
 *    instant and counted to its window, and [QuotaDecision.Reserved] answers
 *    with it.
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

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    override fun reserve(owner: LookupOwnerId, jobId: UUID): QuotaDecision =
        translatingFailures("the generation quota was not reserved") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                val policy = tx
                    .select(policies.ANONYMOUS_LIMIT, policies.SIGNED_IN_LIMIT, policies.WINDOW_MINUTES)
                    .from(policies)
                    .where(policies.ID.eq(GenerationQuota.POLICY_ID))
                    .fetchOne()
                    ?: throw JooqDataAccessException(
                        "the quota policy \"${GenerationQuota.POLICY_ID}\" is not seeded in generation_quota_policies",
                    )

                // One clock reading decides the window and the charge, so a
                // reservation can never straddle two windows. 1440 minutes from
                // the epoch is UTC midnight to midnight (Default A).
                val now = clock.instant()
                val window = PolicyWindow.of(now, policy[policies.WINDOW_MINUTES].toLong() * 60)

                // GH-348: one owner's whole allowance under this policy, every
                // connection — the lock is keyed by owner and policy, not by
                // the window, so two attempts of one job on either side of a
                // window boundary take the same lock. The count below and the
                // insert under it are one decision inside this lock.
                tx.execute(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                    "${owner.value}:${GenerationQuota.POLICY_ID}",
                )

                // The job's own reservation under this policy, whatever window
                // it was charged to: one job reserves once, so a retry — even
                // after the window rolled — answers with the original charge
                // and writes nothing.
                val original = tx
                    .select(reservations.RESERVED_AT)
                    .from(reservations)
                    .where(
                        reservations.OWNER_ID.eq(owner.value)
                            .and(reservations.POLICY_ID.eq(GenerationQuota.POLICY_ID))
                            .and(reservations.JOB_ID.eq(jobId)),
                    )
                    .fetchOne()
                if (original != null) {
                    return@transactionResult QuotaDecision.Reserved(
                        original.get(reservations.RESERVED_AT, Instant::class.java),
                    )
                }

                // Default A: a principal `google_accounts` carries is a signed-in
                // development user and spends the signed-in limit; everyone else
                // is held to the anonymous limit. Read-only, like
                // [JooqSessionStore.isAccount].
                val signedIn = tx.fetchExists(tx.selectOne().from(accounts).where(accounts.PRINCIPAL_ID.eq(owner.value)))
                val limit = if (signedIn) {
                    policy[policies.SIGNED_IN_LIMIT]
                } else {
                    policy[policies.ANONYMOUS_LIMIT]
                }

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
     * `window_minutes` in seconds; 1440 minutes (86400) anchors the window to
     * UTC midnight, the UTC day of Default A.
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
