package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.AccountDeletion
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import org.springframework.dao.DataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * GH-171: the account deletion route — `DELETE /api/v1/account`, the account's
 * own surface, behind the same [ApiRequestGuard] as the rest of the API tree.
 *
 * The caller must hold a current **account** session: the `Authorization:
 * Bearer <credential>` convention of [IdentityController], resolved through
 * [SessionService.resolve], and the resolved principal must be an account — a
 * principal `google_accounts` carries, checked read-only through
 * [AccountDeletion.isAccount] before the body is read. No credential, an
 * unknown one, an expired one, or a session that resolves to an anonymous
 * (non-account) principal all answer the same 401 `unauthorized` envelope,
 * so a refused caller cannot tell which failure it hit — including when that
 * non-account caller sent a missing or wrong confirm body.
 *
 * The body is the confirmation: one JSON document `{"confirm": "DELETE"}` and
 * nothing else ([DomainJson]'s strict rules refuse the rest). For an account
 * session, a missing body or any other `confirm` value is 400
 * `invalid_request`, answered before any row is touched — an unconfirmed or
 * mis-spelled deletion changes nothing.
 *
 * A confirmed delete is [AccountDeletion]'s one transaction: the account's
 * `deletion_requested_at` is set from the server clock and every session row
 * of the account is deleted, after which the route answers 204 with no body.
 * No data is removed: the account row, its history, and its preferences stay
 * for the 30-day recovery window (docs/plan/mvp-account-deletion.md), and
 * recovery and the purge after the window are separate tickets.
 *
 * - 204 — the deletion is recorded and the account's sessions revoked.
 * - 401 `unauthorized` — no credential, an unknown or expired one, or a
 *   session whose principal is not an account.
 * - 400 `invalid_request` — the caller holds an account session, and the
 *   body is not one valid `{"confirm": "DELETE"}` document.
 * - 503 `storage_failure` — the account lookup or the transaction failed;
 *   nothing was committed and the request can be retried.
 *
 * [ApiErrorHandler] is scoped to the card and history controllers, so this
 * route answers its own failures, the way [IdentityController] and
 * [PrincipalDataController] do.
 */
@RestController
@RequestMapping("/api/v1")
class AccountDeletionController(
    private val sessions: SessionService,
    private val deletion: AccountDeletion,
) {

    /**
     * Soft-deletes the caller's account: 204 with the deletion recorded and
     * every session of the account revoked, or the refusal envelope above
     * with nothing changed.
     */
    @DeleteMapping("/account")
    fun deleteAccount(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        val principal = bearerPrincipal(authorization) ?: return unauthorized()

        val account = try {
            deletion.isAccount(principal)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        if (!account) {
            // The credential resolved, but its principal is an anonymous
            // installation, not an account: the same 401 as an unknown
            // credential, answered before the body is read so a missing or
            // wrong confirm cannot turn this refusal into a 400. Nothing is
            // written and nothing is revoked.
            return unauthorized()
        }

        val submitted = try {
            DomainJson.mapper.readValue(body, AccountDeletionRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"confirm\": \"DELETE\"} document: ${clipMessage(failure.message)}",
            )
        }
        if (submitted.confirm != CONFIRM_VALUE) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "confirm must be exactly \"$CONFIRM_VALUE\", got: ${clipMessage(submitted.confirm)}",
            )
        }

        val deleted = try {
            deletion.requestDeletion(principal)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        if (!deleted) {
            // The credential resolved, but its principal is an anonymous
            // installation, not an account: the same 401 as an unknown
            // credential, with nothing written and nothing revoked.
            return unauthorized()
        }
        return ResponseEntity.noContent().build()
    }

    /**
     * The caller's resolved session, or `null` for every refusal — the same
     * single 401 convention [IdentityController] pins: the `Bearer` scheme is
     * required and an unknown or expired credential is indistinguishable from
     * an absent one.
     */
    private fun bearerPrincipal(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    private fun unauthorized() = apiErrorEnvelope(
        ApiErrorCode.UNAUTHORIZED,
        "this route needs an account session credential in the Authorization: Bearer header",
    )

    /** The storage verdict, worded as [ApiErrorHandler] words it for the other routes. */
    private fun storageFailure() = apiErrorEnvelope(
        ApiErrorCode.STORAGE_FAILURE,
        "the storage layer failed; the request can be retried",
    )

    /** The route's request body: the confirmation word, nothing else. */
    private data class AccountDeletionRequest(val confirm: String)

    private companion object {
        private const val BEARER_PREFIX = "Bearer "

        /** The one confirmation value this route accepts, spelled exactly. */
        const val CONFIRM_VALUE = "DELETE"
    }
}