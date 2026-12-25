package app.phrasematch.community

import app.phrasematch.identity.SessionPrincipal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * #162: the reporting service — a signed-in writer reports objectionable
 * content so a moderator can review it (part of #3; listing and deciding
 * reports are #165's).
 *
 * The policy this service settles on, recorded as the owner's 2026-12-20
 * "all defaults" answers restated in the ticket:
 *
 * - The reportable targets are comments and senses — a `sense_comments`
 *   row or a `senses` row, named by [ReportTarget] — and the reasons are
 *   the owner's three words: [ReportReason.SPAM], [ReportReason.ABUSE] and
 *   [ReportReason.OTHER]. Blocking is not a feature of the MVP: a report
 *   never hides or alters what it reports.
 * - Reporting is signed-in only: the gate is #160's account gate, reused
 *   and not reinvented — a report from an absent or anonymous (non-account)
 *   session is [NotAnAccountException], the route's 401. Accepted terms
 *   are *not* required, so no [TermsRequiredException] is raised here; the
 *   gate runs before any target is read, so a refused report stores
 *   nothing.
 * - An id no stored comment or sense carries is [UnknownTargetException] —
 *   the route's 404 — with nothing written.
 * - A repeat report is idempotent: the same account reporting the same
 *   target again stores nothing and answers the stored row's [Report.id],
 *   whatever the second reason is. The route answers a new report 201 and
 *   the stored repeat 200, both with `{reportId, status}`; the status of
 *   every row this ticket writes is [Report.STATUS_PENDING].
 *
 * Every stored instant is taken from the injected [Clock] and truncated to
 * the microseconds `timestamptz` keeps, the same rule [CommunityService]
 * and `SessionService` follow, so a read-back never differs from the stored
 * value.
 *
 * The persistence seam is [ReportingStore], implemented by
 * `JooqCommunityStore` in the style of [ProposalStore]: the store answers
 * stored facts — the target's existence, the stored row a repeat answers,
 * and the insert — and the verdicts above are this service's, raised
 * before any write.
 */

/** What kind of content a report targets: the owner's two reportable kinds. */
enum class ReportTargetType(val wireValue: String) {
    /** A `sense_comments` row — one comment on one sense's thread. */
    COMMENT("comment"),

    /** A `senses` row — one stored sense. */
    SENSE("sense"),
}

/**
 * The reported content: its kind and the stored row's id as the target
 * kind's route spells it — a comment by `sense_comments`'s decimal cursor
 * id, a sense by its dashed UUID. The two target tables do not share an id
 * shape, so the id is the opaque wire text the store reads against the
 * target's own table. The route resolves this value from the request
 * body's `targetType` and `targetId` before it calls in.
 */
data class ReportTarget(val type: ReportTargetType, val id: String)

/** Why a report objects: the owner's three reasons, and nothing else. */
enum class ReportReason(val wireValue: String) {
    SPAM("spam"),
    ABUSE("abuse"),
    OTHER("other"),
}

/**
 * One stored report. [id] is the store's increasing numeric identity — the
 * reportId the route answers; [status] is `pending` for every row this
 * ticket writes; [createdAt] is the stored instant, truncated to
 * microseconds.
 */
data class Report(
    val id: Long,
    val reporterPrincipalId: UUID,
    val target: ReportTarget,
    val reason: ReportReason,
    val status: String,
    val createdAt: Instant,
) {
    companion object {
        /** The one status #162 writes: a report awaiting moderator review. */
        const val STATUS_PENDING = "pending"
    }
}

/**
 * The stored fact one report is answered with: [Created] is the row the
 * store filed — the route's 201; [Existing] is the stored row a repeat of
 * the same account and target already holds, which the repeat stores
 * nothing beside — the route's 200.
 */
sealed interface ReportResult {
    /** A new pending row was stored: the route's 201. */
    data class Created(val report: Report) : ReportResult

    /** The stored row the repeat report answered: the route's 200. */
    data class Existing(val report: Report) : ReportResult
}

/** A target id no stored comment or sense carries: the route's 404. */
class UnknownTargetException : RuntimeException("no stored target is filed under the id")

/**
 * The persistence seam [ReportingService] works through, implemented by
 * `JooqCommunityStore`. It answers stored facts and values only — the
 * account gate is [CommunityStore]'s read, and the verdicts are the
 * service's. `null` answers the fact the 404 is made from: no stored
 * comment or sense is filed under the target id, and nothing is written.
 */
interface ReportingStore {
    /**
     * Files one report of [target] by [reporterPrincipalId] with [reason],
     * stamped [createdAt], or answers the stored fact:
     * [ReportResult.Created] with the filed row, or
     * [ReportResult.Existing] with the stored row the same account's
     * earlier report of the same target already holds — the repeat stores
     * nothing beside it, whatever the reason. `null` when no stored
     * comment or sense is filed under [target]'s id: nothing is written.
     */
    fun submit(
        reporterPrincipalId: UUID,
        target: ReportTarget,
        reason: ReportReason,
        createdAt: Instant,
    ): ReportResult?
}

/**
 * The reporting policy: #160's account gate, the owner's target and reason
 * vocabulary, and the verdicts the report route turns into its envelopes.
 * The gate runs before any target is read, so a refused report stores
 * nothing.
 */
@Service
class ReportingService(
    private val reports: ReportingStore,
    private val community: CommunityStore,
    private val clock: Clock,
) {

    /**
     * Files [actor]'s report of [target] with [reason] and answers the
     * stored fact: [ReportResult.Created] for a new pending row,
     * [ReportResult.Existing] for the stored row a repeat of the same
     * account and target answers. A non-account principal is
     * [NotAnAccountException]; an id no stored comment or sense carries is
     * [UnknownTargetException], with nothing written.
     */
    fun report(actor: SessionPrincipal, target: ReportTarget, reason: ReportReason): ReportResult {
        requireAccount(actor)
        return reports.submit(actor.principalId, target, reason, now())
            ?: throw UnknownTargetException()
    }

    /**
     * The write gate: [actor] must be an account `google_accounts` carries.
     * The report route calls this before it reads a body, so a non-account
     * session answers 401 even when that body is unreadable.
     */
    fun requireAccount(actor: SessionPrincipal) {
        if (!community.isAccount(actor.principalId)) throw NotAnAccountException()
    }

    /** The stored instant: the clock's, truncated to the microseconds timestamptz keeps. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}