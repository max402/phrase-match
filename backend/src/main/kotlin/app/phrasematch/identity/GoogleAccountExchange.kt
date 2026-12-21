package app.phrasematch.identity

import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * GH-159: exchanging a verified Google identity for an account session —
 * sign-in, in one call.
 *
 * The installation-to-account policy this ticket settles on, recorded as the
 * answers to its open questions (owner decision 2026-12-20, "all defaults" —
 * the simplest reading, restated in the public issue):
 *
 * - **Linking.** The link is the verified provider subject alone. One subject
 *   has one account: a repeat sign-in — same subject, different display name,
 *   different installation, or both — returns that account's principal id, and
 *   a different subject never lands on another subject's account. There is no
 *   account merge, no administrator enrollment, and no way to move an account
 *   to a different subject, because nothing here can tell whether two subjects
 *   are the same person.
 * - **History.** Every `lookup_history` row the installation owns moves to the
 *   account, so signing in keeps the writer's lookups. The legacy unscoped
 *   rows (V4's NULL `principal_id`, the local PoC path's) transfer to nobody:
 *   #156 settled that they stay on the v1 path, and an exchange does not
 *   re-open it.
 * - **Preferences.** An account without a stored preferences row takes the
 *   installation's row — the first sign-in is when a new account gets its
 *   settings. An account that already has a row keeps its own and the
 *   installation's row is dropped: two installations signing into one account
 *   cannot both be the account's settings, and last-write-wins would let a
 *   second device silently overwrite the first.
 * - **Sessions.** The exchange rotates the installation's session: the row the
 *   caller authenticated with belongs to the installation principal and stops
 *   resolving, along with any other live session for that principal, and the
 *   new row — same credential lifetime, [SessionService.SESSION_TTL], the same
 *   expiry check and the same table — names the account principal. The
 *   installation's principal is not repurposed as the account's, so a caller
 *   cannot keep an installation identity and an account identity alive at once,
 *   and a row written after sign-in cannot silently belong to the anonymous
 *   principal. This is the only place a session ends before its expiry.
 *   Another installation's sessions, and another account's, are untouched.
 * - **Failure.** A token the verifier refuses is answered before any row is
 *   written, and everything the exchange does is one transaction: a refusal
 *   leaves no account and no session, and a failure halfway through the
 *   migration leaves the account, the transferred rows, the expired
 *   installation sessions, and the new session row all unwritten.
 *
 * `POST /api/v2/sessions/google` is the only route here; the anonymous-session
 * routes, their credential format, and their 401 convention stay as #155 left
 * them, and the account session this issues resolves through them.
 */
@Service
class GoogleAccountExchange(
    private val sessions: SessionService,
    private val verifier: GoogleTokenVerifier,
    private val store: GoogleAccountStore,
    private val clock: Clock,
) {

    /**
     * Verifies [idToken] and issues a session for the account its verified
     * subject belongs to, applying the policy above to [installation] in one
     * transaction. Verification runs first: a refused token is the caller's
     * [GoogleTokenRejectedException] with nothing written, and the raw token
     * itself is never stored — only the claims it verified to, as
     * [VerifiedGoogleIdentity].
     *
     * The returned [IssuedSession.principalId] is the account principal, which
     * is stable for that subject; the credential is new on every call and is
     * returned exactly once, here.
     */
    fun exchangeGoogle(installation: SessionPrincipal, idToken: String): IssuedSession {
        val identity = verifier.verify(idToken)

        val credential = SessionService.newCredential()
        val sessionRowId = UUID.randomUUID()
        // Microsecond truncation, as SessionService does for anonymous
        // sessions: timestamptz keeps microseconds, and a caller that compares
        // its issued expiry with the one it reads back after a restart gets the
        // same string either way.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val expiresAt = now.plus(SessionService.SESSION_TTL)

        val accountPrincipalId = store.linkInstallation(
            installationPrincipalId = installation.principalId,
            identity = identity,
            sessionRowId = sessionRowId,
            credentialVerifier = SessionService.verifierOf(credential),
            createdAt = now,
            expiresAt = expiresAt,
        )
        return IssuedSession(accountPrincipalId, credential, expiresAt)
    }
}

/**
 * The persistence seam [GoogleAccountExchange] works through, implemented by
 * `JooqSessionStore` in the style of [SessionStore]: it sees verified values,
 * verifiers and instants, never a Google token and never a credential.
 *
 * One call is the whole exchange and it runs in one database transaction: find
 * or create the account for [identity]'s subject, refresh its display profile,
 * transfer [installationPrincipalId]'s history and preferences rows to it, end
 * that installation's live sessions, and insert the new session row naming the
 * account principal. It returns the account principal id, which is the same
 * for every call whose verified subject is the same.
 */
interface GoogleAccountStore {
    fun linkInstallation(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ): UUID
}
