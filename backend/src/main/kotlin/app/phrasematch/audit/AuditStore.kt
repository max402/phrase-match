package app.phrasematch.audit

import java.time.Instant
import java.util.UUID

/**
 * #164: the audit-write seam — the first audit writer of the moderation
 * surface (part of #3).
 *
 * The owner's "all defaults" answer on #164 fixes the retained audit field
 * set: actor, action, target, reason and timestamp. [AuditEntry] is exactly
 * that set and nothing else — no request identifiers, no provider payloads,
 * no free-form context — because the privacy rule the community surface
 * follows ("retain only necessary moderation/audit evidence") is what this
 * table answers.
 *
 * The entry is a stored fact, not a verdict: the moderation service decides
 * the action and supplies the actor the administrator boundary accepted, and
 * the store writes what it is given. [append] is a standalone write. The
 * moderation decision writes the same audit row on the transaction that
 * checks the proposal state and the published base revision and applies an
 * approved change, so a failed audit write rolls the publication and the
 * proposal status back with it, and a committed decision always has its
 * audit row.
 */

/**
 * One recorded moderation action: the [AuditStore.append] value.
 *
 * [actorPrincipalId] is the accepted administrator's principal — what an
 * administrative action is audited against, the `AdminPrincipal` the
 * authorization boundary issued. [action] is one of the verdict vocabulary
 * constants below, [targetKind] and [targetId] name what was acted on,
 * [reason] is the moderator's stated reason or `null` when the decision
 * carried none, and [createdAt] is the stored instant the caller truncated
 * to the microseconds `timestamptz` keeps, the rule every stored instant
 * here follows.
 */
data class AuditEntry(
    val actorPrincipalId: UUID,
    val action: String,
    val targetKind: String,
    val targetId: Long,
    val reason: String?,
    val createdAt: Instant,
) {
    companion object {
        /** The approval verdict, as the audit and the proposal status spell it. */
        const val ACTION_APPROVE = "approve"

        /** The rejection verdict, as the audit and the proposal status spell it. */
        const val ACTION_REJECT = "reject"

        /** The one target kind #164's audit writer records: a change proposal. */
        const val TARGET_KIND_PROPOSAL = "proposal"
    }
}

/**
 * The persistence seam that records audit entries, implemented by
 * `JooqAuditStore`. It stores entries and answers nothing — the audit is
 * write-only here: the queue and the decision verdicts read the proposal
 * store, not the audit trail.
 */
interface AuditStore {
    /**
     * Records [entry] as its own unit of work. The moderation decision
     * writes the same row on its transaction DSL; a failed insert there
     * fails that transaction, which is the rollback the ticket's
     * audit-failure case proves.
     */
    fun append(entry: AuditEntry): Unit
}
