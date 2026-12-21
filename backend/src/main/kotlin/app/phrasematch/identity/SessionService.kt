package app.phrasematch.identity

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Service

/**
 * GH-155: anonymous sessions — the MVP's server-recognized principals for
 * installations that have not signed in. Each anonymous installation gets a
 * server-recognized identifier that scopes its lookups and preferences, and
 * the identifier is never presented as a permanent account.
 *
 * The defaults this service settles on, recorded as the ticket's open
 * questions (owner decision 2026-12-20, "all defaults"):
 *
 * - TTL: [SESSION_TTL] from creation. No renewal: a client that wants a longer
 *   life creates a new session. No revocation before expiry — the MVP has no
 *   surface that would revoke one.
 * - An installation may have more than one live session; every creation
 *   issues a fresh [SessionPrincipal.principalId], so two creations are two
 *   distinct installation principals (the ticket's example).
 * - The credential is opaque to clients: 32 SecureRandom bytes, base64url
 *   without padding. Only a SHA-256 digest of it is stored ([SessionStore]
 *   receives the verifier), so the database never holds a bearer secret.
 *
 * Expiry is checked here against the injected [Clock], never against database
 * time, so the expiry behavior is deterministic under test; the clock bean is
 * [sessionClock] and a test may replace it with a primary one.
 */

/** A session at the moment of issue: what the caller receives, once. */
data class IssuedSession(val principalId: UUID, val credential: String, val expiresAt: Instant)

/** The resolved actor behind a current credential. */
data class SessionPrincipal(val principalId: UUID, val expiresAt: Instant)

/** One stored session as the persistence layer reads it back. */
data class StoredSession(val principalId: UUID, val expiresAt: Instant)

/**
 * The persistence seam [SessionService] works through; implemented by
 * `JooqSessionStore`. It sees verifiers and instants only — never a credential
 * — which is what keeps AC2's "the credential is absent from stored fields" a
 * property of the interface and not just of the current column set.
 */
interface SessionStore {
    fun insert(principalId: UUID, sessionRowId: UUID, credentialVerifier: String, createdAt: Instant, expiresAt: Instant)

    fun findByVerifier(credentialVerifier: String): StoredSession?
}

@Service
class SessionService(
    private val store: SessionStore,
    private val clock: Clock,
) {

    /**
     * Issues one anonymous session: a fresh installation principal, a fresh
     * opaque credential whose verifier is what gets stored, and an expiry
     * [SESSION_TTL] past the injected clock's current instant. The credential
     * is returned exactly once, here; after this call only the verifier
     * exists server-side.
     */
    fun createAnonymous(): IssuedSession {
        val credential = newCredential()
        val principalId = UUID.randomUUID()
        val sessionRowId = UUID.randomUUID()
        // PostgreSQL timestamptz keeps microseconds only (as CardStore.forPostgres
        // documents); truncate so the returned and post-restart-read expiry strings
        // always match.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val expiresAt = now.plus(SESSION_TTL)
        store.insert(principalId, sessionRowId, verifierOf(credential), now, expiresAt)
        return IssuedSession(principalId, credential, expiresAt)
    }

    /**
     * Resolves a presented credential to its principal, or `null` when the
     * credential is unknown or the session it named has expired — the caller's
     * 401 in both cases, deliberately indistinguishable: a refused credential
     * learns nothing about whether one once existed.
     */
    fun resolve(credential: String): SessionPrincipal? {
        if (credential.isEmpty()) return null
        val stored = store.findByVerifier(verifierOf(credential)) ?: return null
        if (!stored.expiresAt.isAfter(clock.instant())) return null
        return SessionPrincipal(stored.principalId, stored.expiresAt)
    }

    companion object {
        /** The default anonymous session lifetime: thirty days, expiry-only. */
        val SESSION_TTL: Duration = Duration.ofDays(30)

        /** The opaque credential's entropy: 32 bytes from [SecureRandom]. */
        private const val CREDENTIAL_BYTES = 32

        private val RANDOM = SecureRandom()

        /** The stored verifier of a credential: the SHA-256 hex digest of its UTF-8 bytes. */
        fun verifierOf(credential: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(credential.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * One new opaque credential (GH-159, `GoogleAccountExchange`): an
         * account session is issued with exactly the anonymous session's
         * credential format, and minting it stays here so the two session
         * kinds cannot drift apart.
         */
        internal fun newCredential(): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(ByteArray(CREDENTIAL_BYTES).also { RANDOM.nextBytes(it) })
    }
}

/**
 * The production clock: the system UTC clock. Tests replace it by registering
 * a `@Primary` `Clock` bean beside this one, which is the whole seam expiry
 * determinism needs.
 */
@Configuration
class SessionTimeConfiguration {

    @Bean
    fun sessionClock(): Clock = Clock.systemUTC()
}
