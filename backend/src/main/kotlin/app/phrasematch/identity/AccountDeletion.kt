package app.phrasematch.identity

import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * GH-171: soft-deleting an account — the deletion request itself.
 *
 * The owner settled the shape on 2026-12-24 ("Q1 C"): a confirmed deletion is a
 * soft delete with a 30-day recovery window, and this ticket only records the
 * request and revokes the account's sessions. No data is removed or
 * anonymised; recovery and the purge after the window are separate tickets.
 *
 * A principal is an account exactly when `google_accounts` carries its id (the
 * V5 rule [GoogleAccountExchange] and `JooqSessionStore` already apply), and a
 * session of every kind is a row of `anonymous_sessions`. The route asks
 * [isAccount] first — a read-only check, so a non-account session is the 401
 * even when the confirm body is missing or wrong — and only then reads the
 * body. The deletion itself is one unit of work in the store: set
 * `google_accounts.deletion_requested_at` to the injected [Clock]'s instant —
 * truncated to the microseconds `timestamptz` keeps, as every other instant
 * here is — and delete every `anonymous_sessions` row of that principal. A
 * principal that is not an account matches no account row, so [requestDeletion]
 * answers `false` and the store writes and revokes nothing: the route answers
 * that refusal its 401, indistinguishable from the one an absent or unknown
 * credential gets.
 */

/**
 * The persistence seam [AccountDeletion] works through, implemented by
 * `JooqSessionStore` in the style of [SessionStore] and [GoogleAccountStore]:
 * it sees a principal id and an instant, and it is the one place the account
 * row and the session rows are written in the same transaction.
 */
interface AccountDeletionStore {
    /**
     * Whether `google_accounts` carries [principalId]: the read-only V5 rule
     * that a principal is an account. Writes nothing and revokes nothing, so
     * the route can refuse a non-account session with its 401 before it
     * reads the confirm body.
     */
    fun isAccount(principalId: UUID): Boolean

    /**
     * Records [requestedAt] as the deletion request of [principalId] and
     * revokes its sessions, in one transaction: when `google_accounts`
     * carries the principal's row it is updated, and every
     * `anonymous_sessions` row of that principal is deleted. A principal
     * `google_accounts` does not carry changes nothing and answers `false` —
     * an anonymous installation cannot be soft-deleted, and its live sessions
     * stay live.
     */
    fun requestDeletion(principalId: UUID, requestedAt: Instant): Boolean
}

/**
 * The deletion service: turns a resolved [SessionPrincipal] into the store's
 * one transaction, with the timestamp taken from the injected [Clock] and
 * truncated to microseconds here, so the stored instant is the same for every
 * caller and every retry of this request within one microsecond of each other.
 */
@Service
class AccountDeletion(
    private val store: AccountDeletionStore,
    private val clock: Clock,
) {

    /**
     * Whether [principal] is an account: `true` when `google_accounts`
     * carries its id. A read-only check, so the route can answer a
     * non-account session its 401 before it reads the confirm body.
     */
    fun isAccount(principal: SessionPrincipal): Boolean =
        store.isAccount(principal.principalId)

    /**
     * Requests the deletion of [principal]'s account: `true` when the
     * principal is an account and the request and the session revocation are
     * recorded, `false` when `google_accounts` carries no row for it — the
     * anonymous (non-account) case, with nothing written.
     */
    fun requestDeletion(principal: SessionPrincipal): Boolean =
        store.requestDeletion(principal.principalId, clock.instant().truncatedTo(ChronoUnit.MICROS))
}