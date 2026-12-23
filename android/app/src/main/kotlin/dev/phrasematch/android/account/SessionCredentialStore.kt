package dev.phrasematch.android.account

import kotlinx.serialization.Serializable

/** One backend's stored session, exactly as the app keeps it on disk.
 *
 *  This is the persisted shape of the credential the backend's
 *  IdentityController issued: the principal it belongs to, the credential
 *  itself, the canonical UTC instant it expires at (kept as the exact string
 *  it travels as — timestamps are never parsed into instant types here), and
 *  whether the principal is a user account rather than a device installation.
 *
 *  A [StoredSession] belongs to exactly one backend, identified by
 *  `BackendEndpoint.backendKey`; the store keeps one session per key and
 *  never mixes sessions across backends. */
@Serializable
data class StoredSession(
    val principalId: String,
    val credential: String,
    val expiresAt: String,
    val isAccount: Boolean,
)

/** The platform-secure store of [StoredSession] sessions, one per backend.
 *
 *  Implementations persist the credential so the app can authenticate again
 *  after a restart, protected such that the credential cannot be read from
 *  app files or backups. [DataStoreSettingsStore]-shaped settings never hold
 *  credentials; only this store does. */
interface SessionCredentialStore {

    /** The session stored for [backendKey], or null when no session is
     *  stored for it or the stored one cannot be read. */
    suspend fun read(backendKey: String): StoredSession?

    /** Stores [session] as the session for [backendKey], replacing whatever
     *  was stored for that key before. */
    suspend fun write(backendKey: String, session: StoredSession)

    /** Removes the session stored for [backendKey], if any. */
    suspend fun clear(backendKey: String)
}