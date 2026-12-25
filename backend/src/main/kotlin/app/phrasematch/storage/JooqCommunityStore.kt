package app.phrasematch.storage

import app.phrasematch.community.Comment
import app.phrasematch.community.CommentPage
import app.phrasematch.community.CommunityStore
import app.phrasematch.community.LikeState
import app.phrasematch.community.Report
import app.phrasematch.community.ReportReason
import app.phrasematch.community.ReportResult
import app.phrasematch.community.ReportTarget
import app.phrasematch.community.ReportTargetType
import app.phrasematch.community.ReportingStore
import app.phrasematch.storage.jooq.tables.DirectedAssertions
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import app.phrasematch.storage.jooq.tables.Reports
import app.phrasematch.storage.jooq.tables.SenseComments
import app.phrasematch.storage.jooq.tables.Senses
import app.phrasematch.storage.jooq.tables.TermsAcceptances
import app.phrasematch.storage.jooq.tables.VariantLikes
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #160: the community tables on jOOQ against PostgreSQL, using the same
 * generated models (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqSessionStore] and [JooqKnowledgeStore], and translating jOOQ's own
 * `DataAccessException` into Spring's hierarchy at this boundary exactly as
 * both of them do — the route's 503 `storage_failure` verdict is decided on
 * Spring's hierarchy, so a jOOQ failure that never crosses it would leak.
 *
 * This is the [CommunityStore] implementation: stored facts and values only.
 * The account and terms checks are the read-only `google_accounts` and
 * `terms_acceptances` probes; a like, comment, or thread read whose subject
 * id no row carries answers `null` rather than raising, so the 401, 403, 404
 * verdicts stay the community service's. The like's write and its count, and
 * the comment's existence check and insert, each run in one jOOQ-managed
 * transaction, the way [JooqKnowledgeStore.importSeed] keeps one import whole.
 *
 * Instants arrive already truncated to the microseconds `timestamptz` keeps
 * ([CommunityService] truncates them, as `SessionService` does) and are
 * written as UTC offsets; the comment's cursor id is the table's generated
 * identity, read back from the insert that assigned it.
 *
 * #162 adds the [ReportingStore] seam to this class, implemented in the
 * same style: one report is one jOOQ-managed transaction that checks the
 * target's existence — a `sense_comments` row for a comment, a `senses`
 * row for a sense — answers `null` for an id no row carries (the 404
 * verdict), and inserts under the unique constraint the repeat conflicts
 * on. The insert and its conflict are one statement, so two overlapping
 * identical reports cannot both store a row: the loser skips its insert
 * and reads the winner's stored row back inside the same transaction. The
 * verdicts (404, 200, 201) stay the reporting service's. The stored
 * `target_id` is the canonical spelling of the parsed id — the decimal of
 * a comment cursor, the dashed lowercase UUID of a sense — so every
 * spelling of one target ("07" and "7", an uppercase and a lowercase
 * UUID) conflicts on the same row rather than storing its own.
 */
@Repository
class JooqCommunityStore(dataSource: DataSource) : CommunityStore, ReportingStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    private val acceptances = TermsAcceptances.TERMS_ACCEPTANCES

    private val likes = VariantLikes.VARIANT_LIKES

    private val assertions = DirectedAssertions.DIRECTED_ASSERTIONS

    private val senses = Senses.SENSES

    private val comments = SenseComments.SENSE_COMMENTS

    private val reports = Reports.REPORTS

    override fun isAccount(principalId: UUID): Boolean =
        translatingFailures("the account check failed") {
            dsl.fetchCount(accounts.where(accounts.PRINCIPAL_ID.eq(principalId))) > 0
        }

    override fun hasAcceptedTerms(principalId: UUID): Boolean =
        translatingFailures("the terms check failed") {
            dsl.fetchCount(acceptances.where(acceptances.PRINCIPAL_ID.eq(principalId))) > 0
        }

    override fun acceptTerms(principalId: UUID, termsId: String, acceptedAt: Instant) {
        translatingFailures("the terms acceptance was not stored") {
            dsl.insertInto(acceptances)
                .set(acceptances.PRINCIPAL_ID, principalId)
                .set(acceptances.TERMS_ID, termsId)
                .set(acceptances.ACCEPTED_AT, acceptedAt.atOffset(ZoneOffset.UTC))
                // The primary key is the repeat: an acceptance the principal
                // already holds conflicts here and is skipped, not doubled.
                .onConflictDoNothing()
                .execute()
        }
    }

    override fun setLike(principalId: UUID, variantId: UUID, liked: Boolean, now: Instant): LikeState? =
        translatingFailures("the like was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The like hangs on #151's directed edge: a `directed_assertions`
                // row of kind `variant`. An id no such row carries stores nothing.
                val variantStored = tx.fetchCount(
                    assertions.where(assertions.ID.eq(variantId).and(assertions.KIND.eq("variant")))
                ) > 0
                if (!variantStored) return@transactionResult null

                if (liked) {
                    tx.insertInto(likes)
                        .set(likes.PRINCIPAL_ID, principalId)
                        .set(likes.VARIANT_ID, variantId)
                        .set(likes.CREATED_AT, now.atOffset(ZoneOffset.UTC))
                        // At most one like per account and directed variant:
                        // a repeated like conflicts on the primary key and is
                        // skipped, not doubled.
                        .onConflictDoNothing()
                        .execute()
                } else {
                    tx.deleteFrom(likes)
                        .where(likes.PRINCIPAL_ID.eq(principalId).and(likes.VARIANT_ID.eq(variantId)))
                        .execute()
                }

                // The count is the variant's whole like set — every account's
                // rows on this edge, which is why liking A->B leaves B->A's
                // count at zero: the reverse direction is its own edge row.
                val count = tx.fetchCount(likes.where(likes.VARIANT_ID.eq(variantId))).toLong()
                LikeState(liked = liked, count = count)
            }
        }

    override fun addComment(principalId: UUID, senseId: UUID, body: String, now: Instant): Comment? =
        translatingFailures("the comment was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                val senseStored = tx.fetchCount(senses.where(senses.ID.eq(senseId))) > 0
                if (!senseStored) return@transactionResult null

                // The cursor id is the table's generated identity, read back
                // from the insert that assigned it, and the stored instant is
                // the one written — the thread serves what the row holds.
                val row = tx.insertInto(comments)
                    .set(comments.SENSE_ID, senseId)
                    .set(comments.AUTHOR_PRINCIPAL_ID, principalId)
                    .set(comments.BODY, body)
                    .set(comments.CREATED_AT, now.atOffset(ZoneOffset.UTC))
                    .returningResult(comments.ID, comments.CREATED_AT)
                    .fetchOne()
                    ?: error("the comment insert returned no row")

                Comment(
                    id = row.get(comments.ID),
                    senseId = senseId,
                    authorPrincipalId = principalId,
                    body = body,
                    createdAt = row.get(comments.CREATED_AT, Instant::class.java),
                )
            }
        }

    override fun readThread(senseId: UUID, before: Long?): CommentPage? =
        translatingFailures("the comment thread could not be read") {
            val senseStored = dsl.fetchCount(senses.where(senses.ID.eq(senseId))) > 0
            if (!senseStored) return@translatingFailures null

            // Newest first under the exclusive cursor; one row past the page
            // size tells whether a next page exists, so nextBefore is null
            // exactly at the end of the thread.
            val cursor = if (before == null) DSL.trueCondition() else comments.ID.lt(before)
            val rows = dsl.select(
                comments.ID,
                comments.SENSE_ID,
                comments.AUTHOR_PRINCIPAL_ID,
                comments.BODY,
                comments.CREATED_AT,
            )
                .from(comments)
                .where(comments.SENSE_ID.eq(senseId).and(cursor))
                .orderBy(comments.ID.desc())
                .limit(CommentPage.PAGE_SIZE + 1)
                .fetch { record ->
                    Comment(
                        id = record.get(comments.ID),
                        senseId = record.get(comments.SENSE_ID),
                        authorPrincipalId = record.get(comments.AUTHOR_PRINCIPAL_ID),
                        body = record.get(comments.BODY),
                        createdAt = record.get(comments.CREATED_AT, Instant::class.java),
                    )
                }

            val items = rows.take(CommentPage.PAGE_SIZE)
            CommentPage(
                items = items,
                nextBefore = if (rows.size > CommentPage.PAGE_SIZE) items.last().id else null,
            )
        }

    override fun submit(
        reporterPrincipalId: UUID,
        target: ReportTarget,
        reason: ReportReason,
        createdAt: Instant,
    ): ReportResult? =
        translatingFailures("the report was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The target's row is the ticket's 404 fact source: an id
                // no stored comment or sense carries stores nothing. The two
                // target tables do not share an id shape — a comment is
                // named by its decimal cursor, a sense by its dashed UUID —
                // so each kind reads the text against its own table, and
                // text that kind cannot spell matches nothing.
                //
                // The unique constraint compares `target_id` as text, so
                // the row stores one canonical spelling of the id — the
                // parsed value, never the request text: an uppercase and a
                // lowercase UUID name one sense, and "7", "07" and "+7" one
                // comment — and every spelling of one target then conflicts
                // on the same row instead of storing its own.
                val canonicalTargetId = when (target.type) {
                    ReportTargetType.COMMENT -> target.id.toLongOrNull()?.toString()
                    ReportTargetType.SENSE -> runCatching { UUID.fromString(target.id) }.getOrNull()?.toString()
                }
                if (canonicalTargetId == null) return@transactionResult null

                val targetStored = when (target.type) {
                    ReportTargetType.COMMENT -> tx.fetchCount(comments.where(comments.ID.eq(canonicalTargetId.toLong()))) > 0
                    ReportTargetType.SENSE -> tx.fetchCount(senses.where(senses.ID.eq(UUID.fromString(canonicalTargetId)))) > 0
                }
                if (!targetStored) return@transactionResult null

                // A repeat report is the unique constraint's conflict: the
                // insert skips it rather than storing a second row, and the
                // stored row — this account's earlier report of the same
                // target, whatever its reason — is read back inside the same
                // transaction, so two overlapping identical reports answer
                // the same stored row and store one row between them.
                val inserted = tx
                    .insertInto(reports)
                    .set(reports.REPORTER_PRINCIPAL_ID, reporterPrincipalId)
                    .set(reports.TARGET_TYPE, target.type.wireValue)
                    .set(reports.TARGET_ID, canonicalTargetId)
                    .set(reports.REASON, reason.wireValue)
                    .set(reports.STATUS, Report.STATUS_PENDING)
                    .set(reports.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                    .onConflictDoNothing()
                    .execute() > 0

                val row = tx
                    .selectFrom(reports)
                    .where(
                        reports.REPORTER_PRINCIPAL_ID.eq(reporterPrincipalId)
                            .and(reports.TARGET_TYPE.eq(target.type.wireValue))
                            .and(reports.TARGET_ID.eq(canonicalTargetId)),
                    )
                    .fetchOne()
                    ?: error("the report select returned no row after the insert")

                if (inserted) ReportResult.Created(readReport(row)) else ReportResult.Existing(readReport(row))
            }
        }

    /** One stored row as the [Report] value, the stored instant as it is. */
    private fun readReport(row: Record): Report =
        Report(
            id = row.get(reports.ID),
            reporterPrincipalId = row.get(reports.REPORTER_PRINCIPAL_ID),
            target = ReportTarget(
                type = ReportTargetType.entries.single { it.wireValue == row.get(reports.TARGET_TYPE) },
                id = row.get(reports.TARGET_ID),
            ),
            reason = ReportReason.entries.single { it.wireValue == row.get(reports.REASON) },
            status = row.get(reports.STATUS),
            createdAt = row.get(reports.CREATED_AT, Instant::class.java),
        )

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's storage verdict —
     * 503 `storage_failure` — would never see it. The failure is translated
     * at this boundary, the same translation [JooqSessionStore] and
     * [JooqKnowledgeStore] make.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }
}
