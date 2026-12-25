package app.phrasematch.storage

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.AppendEventResult
import app.phrasematch.lookup.JobClaim
import app.phrasematch.lookup.LookupJob
import app.phrasematch.lookup.LookupJobEventData
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStatus
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.SubmitJobResult
import app.phrasematch.storage.jooq.tables.LookupJobEvents
import app.phrasematch.storage.jooq.tables.LookupJobs
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * GH-153: the [LookupJobStore] on jOOQ against PostgreSQL, over the V8
 * `lookup_jobs` and `lookup_job_events` tables, in the same shape as
 * [JooqSessionStore] and [JooqPrincipalDataStore] — generated models (#147),
 * `DSL.using(dataSource)`, one unit of work per operation, finished values out.
 *
 * Every operation is a transaction, and each one is a single decision the
 * database makes rather than a race the caller has to survive:
 *
 * - [submit] inserts under the UNIQUE (owner, key) pair with `ON CONFLICT DO
 *   NOTHING`, so exactly one concurrent transaction reports an inserted row and
 *   writes the `accepted` event. The other reports zero rows — which on
 *   PostgreSQL only happens after the winning insert committed — and reads that
 *   job back to answer replay-or-conflict. The row and its first event are one
 *   transaction, so a submit that failed anywhere after admission leaves no
 *   job *and* no event, which is what keeps the spent key reusable after a
 *   rolled-back admission (§3: a refusal before admission leaves the key unused).
 * - [claimNext] picks the oldest budgeted `queued` row `FOR UPDATE SKIP LOCKED`
 *   and updates that locked row in the same transaction, so two workers racing
 *   for one pending job cannot both claim it: one locks it, the other skips it
 *   and finds nothing. The `status = 'queued'` guard on the update is a second
 *   lock on the row the transaction already holds, never the decision itself.
 * - [append] decides ownership inside the transaction it writes in: the job row
 *   is read `FOR UPDATE` under the caller's claim token and unexpired lease, so
 *   the check and the number assigned from the same locked row cannot be
 *   separated by a sweep or a newer claim. A lapsed or superseded claim writes
 *   nothing at all, which is §7's whole point: a worker whose lease died during
 *   a slow provider call cannot append to — or finalize — a job another worker
 *   took.
 * - [readEvents] is one ordered index read of the event primary key, exclusive
 *   of the cursor.
 *
 * Clocks: `created_at`, `updated_at` and `recorded_at` are filled by the
 * database's own `CURRENT_TIMESTAMP`, which PostgreSQL holds constant for the
 * whole transaction, so a claim's expiry, an append's guard and the stamp that
 * event carries are all judged against one clock — never against a worker's
 * wall clock. The one instant that arrives from a caller is [claimNext]'s
 * `now`, truncated to the microsecond `timestamptz` keeps before it is both
 * stored and returned (the [forPostgres] decision), so the expiry a worker holds
 * equals the expiry on the row.
 *
 * Status is written in exactly one direction here: [claimNext] moves a row
 * `queued → running`. Nothing in this store writes `completed` or `failed`:
 * §5's terminal frames are committed inside the worker's wider persistence
 * transaction, with the card and the history entry, and that transaction is the
 * worker ticket's to open. Likewise the lease *renewal* §7 asks a live worker
 * for, and the sweep that re-queues an expired one, are worker work; the schema
 * and the fencing checks below are what makes them decidable.
 */
@Repository
class JooqLookupJobStore(dataSource: DataSource) : LookupJobStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val jobs = LookupJobs.LOOKUP_JOBS

    private val events = LookupJobEvents.LOOKUP_JOB_EVENTS

    /**
     * The database's own clock, typed exactly like the `timestamptz` columns it
     * fills, so it can be written and compared without a session-timezone
     * conversion anywhere in between.
     */
    private val databaseNow: Field<OffsetDateTime> =
        DSL.field("CURRENT_TIMESTAMP", SQLDataType.TIMESTAMPWITHTIMEZONE)

    /** §5's terminal event names: the log's one terminal frame is one of these. */
    private val terminalEventTypes = LookupJobEventKind.entries.filter { it.terminal }.map { it.wireValue }

    override fun submit(owner: LookupOwnerId, key: String, request: LookupRequest): SubmitJobResult {
        val keyLength = PhraseNormalization.codePointLength(key)
        require(keyLength in 1..LookupJobStore.MAX_KEY_CODE_POINTS) {
            "idempotency key must be 1-${LookupJobStore.MAX_KEY_CODE_POINTS} characters, got $keyLength"
        }
        val normalizedPhrase = PhraseNormalization.normalize(request.phrase)
        require(normalizedPhrase.isNotEmpty()) {
            "the request's phrase normalizes to nothing, so it has no canonical lookup key"
        }
        val digest = LookupJobStore.requestDigest(request)
        val jobId = UUID.randomUUID()

        return translatingFailures("the lookup job was not submitted") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                val admitted = tx.insertInto(jobs)
                    .set(jobs.ID, jobId)
                    .set(jobs.OWNER_ID, owner.value)
                    .set(jobs.IDEMPOTENCY_KEY, key)
                    .set(jobs.PHRASE, request.phrase)
                    .set(jobs.NORMALIZED_PHRASE, normalizedPhrase)
                    .set(jobs.SOURCE_LANGUAGE, request.sourceLanguage.wireValue)
                    .set(jobs.TARGET_LANGUAGES, request.targetLanguages.map { it.wireValue }.toTypedArray())
                    .set(jobs.REQUEST_DIGEST, digest)
                    .set(jobs.STATUS, LookupJobStatus.QUEUED.wireValue)
                    .set(jobs.ATTEMPT, 0)
                    .set(jobs.CREATED_AT, databaseNow)
                    .set(jobs.UPDATED_AT, databaseNow)
                    .onConflict(jobs.OWNER_ID, jobs.IDEMPOTENCY_KEY)
                    .doNothing()
                    .execute()

                if (admitted == 1) {
                    // §5's first event of an admitted job, in the admission
                    // transaction itself: this job now has a log whatever else
                    // this transaction's statements did.
                    writeEvent(
                        tx,
                        LookupJobEventData(
                            LookupJobEventKind.ACCEPTED,
                            acceptedPayload(jobId),
                        ),
                        jobId,
                        sequenceAfter(tx, jobId),
                    )
                    val admittedJob = checkNotNull(readJob(tx, jobs.ID.eq(jobId))) {
                        "the job this transaction inserted is not readable after the insert"
                    }.job
                    SubmitJobResult.Created(admittedJob)
                } else {
                    // Zero rows from `ON CONFLICT DO NOTHING` is PostgreSQL's
                    // answer for "the pair already exists in a committed row",
                    // so the job the key is bound to is readable here.
                    val bound = checkNotNull(readJob(tx, jobs.OWNER_ID.eq(owner.value).and(jobs.IDEMPOTENCY_KEY.eq(key)))) {
                        "the idempotency key was bound to no job of this owner after the insert was skipped"
                    }
                    if (bound.requestDigest == digest) {
                        SubmitJobResult.Replay(bound.job)
                    } else {
                        // §8's idempotency_conflict: the job keeps everything it
                        // had, and nothing below runs because no write follows.
                        SubmitJobResult.IdempotencyConflict(bound.job)
                    }
                }
            }
        }
    }

    override fun claimNext(now: Instant): JobClaim? {
        // Microseconds before either use: the expiry is written and returned from
        // this one value, so the lease a worker holds is the lease on the row.
        val leaseExpiresAt = now.truncatedTo(ChronoUnit.MICROS).plusSeconds(LookupJobStore.LEASE_SECONDS)
        val claimToken = UUID.randomUUID()

        val claim: JobClaim? = translatingFailures("no lookup job was claimed") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The queue order (§7: oldest first) and the claim budget in the
                // selection itself, and SKIP LOCKED so a job another worker is
                // claiming is passed over rather than waited for: one pending row
                // yields one claim, and the racing worker answers "nothing to do".
                val candidate = tx.select(jobs.ID, jobs.ATTEMPT)
                    .from(jobs)
                    .where(jobs.STATUS.eq(LookupJobStatus.QUEUED.wireValue))
                    .and(jobs.ATTEMPT.lt(LookupJobStore.MAX_ATTEMPTS))
                    .orderBy(jobs.CREATED_AT, jobs.ID)
                    .limit(1)
                    .forUpdate()
                    .skipLocked()
                    .fetchOne()
                    ?: return@transactionResult null

                val claimedAttempt = tx.update(jobs)
                    .set(jobs.STATUS, LookupJobStatus.RUNNING.wireValue)
                    .set(jobs.ATTEMPT, jobs.ATTEMPT.plus(1))
                    .set(jobs.LEASE_TOKEN, claimToken)
                    .set(jobs.LEASE_EXPIRES_AT, leaseExpiresAt.atOffset(ZoneOffset.UTC))
                    .set(jobs.UPDATED_AT, databaseNow)
                    .where(jobs.ID.eq(candidate[jobs.ID]))
                    .and(jobs.STATUS.eq(LookupJobStatus.QUEUED.wireValue))
                    .returning(jobs.ATTEMPT)
                    .fetchOne()
                    ?: error("the job this transaction locked was no longer queued when it was claimed")

                JobClaim(
                    jobId = candidate[jobs.ID],
                    claimToken = claimToken,
                    attempt = claimedAttempt[jobs.ATTEMPT],
                    leaseExpiresAt = leaseExpiresAt,
                )
            }
        }
        return claim
    }

    override fun append(claim: JobClaim, event: LookupJobEventData): AppendEventResult =
        translatingFailures("no lookup job event was appended") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // §7's fence, taken as a row lock: the check and the number read
                // from the same locked row are decided together, so ownership
                // cannot move between them. A row that carries another token, or
                // a lease whose expiry the database's clock is already past,
                // matches nothing here — and no write follows.
                val held = tx.select(jobs.ID)
                    .from(jobs)
                    .where(jobs.ID.eq(claim.jobId))
                    .and(jobs.LEASE_TOKEN.eq(claim.claimToken))
                    .and(jobs.LEASE_EXPIRES_AT.gt(databaseNow))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult AppendEventResult.ClaimLost

                // §5 puts nothing after a job's one terminal event.
                val terminalAlreadyWritten = tx.selectOne()
                    .from(events)
                    .where(events.JOB_ID.eq(claim.jobId).and(events.EVENT_TYPE.`in`(terminalEventTypes)))
                    .fetchOne() != null
                if (terminalAlreadyWritten) {
                    return@transactionResult AppendEventResult.AlreadyTerminal
                }

                val written = writeEvent(tx, event, held[jobs.ID], sequenceAfter(tx, held[jobs.ID]))
                AppendEventResult.Appended(written)
            }
        }

    override fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent> {
        require(after >= 0L) { "the event cursor must not be negative, got $after" }

        return translatingFailures("the lookup job event log was not read") {
            dsl.select(events.JOB_ID, events.SEQ, events.EVENT_TYPE, events.PAYLOAD, events.RECORDED_AT)
                .from(events)
                // The cursor is exclusive of the event the caller already has, and
                // the job predicate comes before it so a cursor copied from
                // another job can only ever narrow this job's own log.
                .where(events.JOB_ID.eq(jobId).and(events.SEQ.gt(after)))
                .orderBy(events.SEQ)
                .fetch()
                .map { row ->
                    LookupJobEvent(
                        jobId = row[events.JOB_ID],
                        sequence = row[events.SEQ],
                        kind = eventKindOf(row[events.EVENT_TYPE]),
                        payload = row[events.PAYLOAD],
                        recordedAt = row.get(events.RECORDED_AT, Instant::class.java),
                    )
                }
        }
    }

    /**
     * One event row, stamped by the database and read back in the statement that
     * wrote it, so the number and the time the caller is told match the row.
     * [sequence] comes from [sequenceAfter], which the caller computed while
     * holding the job row this event belongs to.
     */
    private fun writeEvent(
        tx: DSLContext,
        event: LookupJobEventData,
        jobId: UUID,
        sequence: Long,
    ): LookupJobEvent {
        val stored = tx.insertInto(events)
            .set(events.JOB_ID, jobId)
            .set(events.SEQ, sequence)
            .set(events.EVENT_TYPE, event.kind.wireValue)
            .set(events.PAYLOAD, event.payload)
            .set(events.RECORDED_AT, databaseNow)
            .returning(events.RECORDED_AT)
            .fetchOne()
            ?: error("the event this transaction inserted is not readable after the insert")

        return LookupJobEvent(
            jobId = jobId,
            sequence = sequence,
            kind = event.kind,
            payload = event.payload,
            recordedAt = stored[events.RECORDED_AT].toInstant(),
        )
    }

    /**
     * The number after [jobId]'s highest one, or 1 when its log is empty: §5's
     * no-gaps numbering. Callers hold the job row's lock, so no concurrent
     * append can be between this read and the insert that uses it.
     */
    private fun sequenceAfter(tx: DSLContext, jobId: UUID): Long =
        tx.select(DSL.coalesce(DSL.max(events.SEQ), DSL.value(0L)))
            .from(events)
            .where(events.JOB_ID.eq(jobId))
            .fetchOne()!!
            .value1() + 1L

    /** §5's `accepted` payload, `{"jobId":"…"}` — the job's own id, nothing else. */
    private fun acceptedPayload(jobId: UUID): String =
        DomainJson.mapper.writeValueAsString(mapOf("jobId" to jobId.toString()))

    /** The stored job under [condition] — every owner and key read passes through here. */
    private fun readJob(tx: DSLContext, condition: Condition): StoredJob? =
        tx.select(
            jobs.ID,
            jobs.OWNER_ID,
            jobs.IDEMPOTENCY_KEY,
            jobs.STATUS,
            jobs.ATTEMPT,
            jobs.CREATED_AT,
            jobs.UPDATED_AT,
            jobs.REQUEST_DIGEST,
        )
            .from(jobs)
            .where(condition)
            .fetchOne()
            ?.let { row ->
                StoredJob(
                    job = LookupJob(
                        id = row[jobs.ID],
                        owner = LookupOwnerId(row[jobs.OWNER_ID]),
                        idempotencyKey = row[jobs.IDEMPOTENCY_KEY],
                        status = jobStatusOf(row[jobs.STATUS]),
                        attempt = row[jobs.ATTEMPT],
                        createdAt = row.get(jobs.CREATED_AT, Instant::class.java),
                        updatedAt = row.get(jobs.UPDATED_AT, Instant::class.java),
                    ),
                    requestDigest = row[jobs.REQUEST_DIGEST],
                )
            }

    private fun jobStatusOf(stored: String): LookupJobStatus =
        LookupJobStatus.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored job carries unknown status \"$stored\"")

    private fun eventKindOf(stored: String): LookupJobEventKind =
        LookupJobEventKind.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored event carries unknown type \"$stored\"")

    /**
     * jOOQ reports a failed statement as its own `DataAccessException` (after its
     * own rollback, inside a transaction), outside Spring's DAO hierarchy. The
     * job routes' storage verdict — 503 `storage_failure` (§8) — is decided on
     * that hierarchy, so the failure is translated at this boundary rather than
     * leaking a jOOQ type into the HTTP layer.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }

    /** A stored job plus the one field [submit] compares and never reports. */
    private data class StoredJob(val job: LookupJob, val requestDigest: String)
}
