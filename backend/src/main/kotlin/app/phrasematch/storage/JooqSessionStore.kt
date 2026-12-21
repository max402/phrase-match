package app.phrasematch.storage

import app.phrasematch.identity.GoogleAccountStore
import app.phrasematch.identity.SessionStore
import app.phrasematch.identity.StoredSession
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.storage.jooq.tables.AnonymousSessions
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import app.phrasematch.storage.jooq.tables.LookupHistory
import app.phrasematch.storage.jooq.tables.PrincipalPreferences
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * GH-155: the [SessionStore] on jOOQ against PostgreSQL (#147's generated
 * models), stored in the V3 `anonymous_sessions` table.
 *
 * The store writes and reads verifiers and instants and nothing else: the
 * credential itself never crosses this boundary, so the column set is the
 * proof of AC2 — there is no field a plaintext credential could land in. The
 * DSL context is built from the application's own [DataSource]; there is no
 * second connection source and no transaction here, because each operation is
 * a single statement and the service's expiry check reads a value the same
 * statement returned.
 *
 * GH-159 adds [GoogleAccountStore] to the same class because the sign-in
 * exchange needs the session rows and their principal in the same unit of work
 * as the account and the transferred rows: [linkInstallation] is the one place
 * in this store that opens a transaction, and it is the only way an account
 * principal ever appears.
 */
@Repository
class JooqSessionStore(dataSource: DataSource) : SessionStore, GoogleAccountStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val sessions = AnonymousSessions.ANONYMOUS_SESSIONS

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    private val history = LookupHistory.LOOKUP_HISTORY

    private val preferences = PrincipalPreferences.PRINCIPAL_PREFERENCES

    override fun insert(
        principalId: UUID,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        insertSession(dsl, principalId, sessionRowId, credentialVerifier, createdAt, expiresAt)
    }

    override fun findByVerifier(credentialVerifier: String): StoredSession? =
        dsl.select(sessions.PRINCIPAL_ID, sessions.EXPIRES_AT)
            .from(sessions)
            .where(sessions.CREDENTIAL_VERIFIER.eq(credentialVerifier))
            .fetchOne()
            ?.let { row ->
                StoredSession(
                    principalId = row[sessions.PRINCIPAL_ID],
                    expiresAt = row.get(sessions.EXPIRES_AT, Instant::class.java),
                )
            }

    /**
     * The whole GH-159 exchange in one jOOQ-managed transaction on one
     * connection: every statement below runs against the transaction's own
     * [DSL] context, so a failure anywhere rolls back the account row, the
     * transferred rows, the deleted installation sessions, and the new session
     * row together. The instants arrive already truncated to the microsecond
     * `timestamptz` keeps ([GoogleAccountExchange] truncates them, as
     * [SessionService] does) and are written as UTC offsets.
     *
     * The statements, in the order the exchange's policy states them:
     *
     * 1. Insert the account for the verified subject, `ON CONFLICT DO NOTHING`
     *    on the subject's unique index. Against a concurrent first sign-in of
     *    the same subject the conflict target makes this wait for that
     *    transaction and then skip, so the read in step 2 always finds the one
     *    account row and two installations can never create two accounts for
     *    one subject.
     * 2. Refresh the display profile from the newest verified claims. Only
     *    `email` and `display_name` move: `principal_id` and `created_at` are
     *    the account's stable part, and the profile is whatever the token in
     *    hand says.
     * 3. Move every `lookup_history` row this installation owns to the account.
     *    The legacy unscoped rows carry a NULL owner and match neither
     *    predicate, which is exactly #156's decision that they transfer to
     *    nobody.
     * 4. Preferences: the installation's row moves when the account has none,
     *    and is deleted when the account already has one. The `principal_id`
     *    swap is checked by the table's primary key — the account row and the
     *    installation row cannot both exist after this statement — so the
     *    account's stored settings win over a second installation's, and no
     *    row is left owned by a principal that has signed in.
     * 5. Delete this principal's session rows. Every one of them, live or
     *    already expired: deleting rather than back-dating `expires_at` avoids
     *    a row that would violate the V3 expiry CHECK when the exchange runs in
     *    the same microsecond the session was created, and it matches #155's
     *    rule that a refused credential says nothing about whether a session
     *    once existed. Deleting by principal — not by session row id — is what
     *    rotates an installation that holds more than one live session, and it
     *    reaches only this principal's rows: another installation's sessions,
     *    and another account's, are untouched.
     * 6. Insert the new session row naming the account principal, through
     *    [insertSession] — the same statement the anonymous [insert] uses — so
     *    the two session kinds share one column set and one write.
     */
    override fun linkInstallation(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ): UUID =
        try {
            exchangeInOneTransaction(installationPrincipalId, identity, sessionRowId, credentialVerifier, createdAt, expiresAt)
        } catch (failure: JooqDataAccessException) {
            // jOOQ reports a failed statement as its own `DataAccessException`,
            // after its own rollback, and outside Spring's DAO hierarchy. The
            // route's storage verdict — 503 `storage_failure` — is decided on
            // that hierarchy, so the failure is translated at this boundary
            // rather than leaking a jOOQ type into the HTTP layer.
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException("the sign-in exchange failed", "", sql)
        }

    /** The exchange's statements, all on the transaction's own DSL context. */
    private fun exchangeInOneTransaction(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ): UUID =
        dsl.transactionResult { configuration ->
            val tx = DSL.using(configuration)

            tx.insertInto(accounts)
                .set(accounts.PRINCIPAL_ID, UUID.randomUUID())
                .set(accounts.PROVIDER_SUBJECT, identity.subject)
                .set(accounts.EMAIL, identity.email)
                .set(accounts.DISPLAY_NAME, identity.displayName)
                .set(accounts.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                .onConflict(accounts.PROVIDER_SUBJECT)
                .doNothing()
                .execute()

            val accountPrincipalId = tx.select(accounts.PRINCIPAL_ID)
                .from(accounts)
                .where(accounts.PROVIDER_SUBJECT.eq(identity.subject))
                .fetchOne(accounts.PRINCIPAL_ID)
                ?: error("no account row for verified subject \"${identity.subject}\" after the exchange's insert")

            tx.update(accounts)
                .set(accounts.EMAIL, identity.email)
                .set(accounts.DISPLAY_NAME, identity.displayName)
                .where(accounts.PRINCIPAL_ID.eq(accountPrincipalId))
                .execute()

            tx.update(history)
                .set(history.PRINCIPAL_ID, accountPrincipalId)
                .where(history.PRINCIPAL_ID.eq(installationPrincipalId))
                .execute()

            val accountHasPreferences = tx.selectOne()
                .from(preferences)
                .where(preferences.PRINCIPAL_ID.eq(accountPrincipalId))
                .fetchAny() != null
            if (accountHasPreferences) {
                tx.deleteFrom(preferences)
                    .where(preferences.PRINCIPAL_ID.eq(installationPrincipalId))
                    .execute()
            } else {
                tx.update(preferences)
                    .set(preferences.PRINCIPAL_ID, accountPrincipalId)
                    .where(preferences.PRINCIPAL_ID.eq(installationPrincipalId))
                    .execute()
            }

            tx.deleteFrom(sessions)
                .where(sessions.PRINCIPAL_ID.eq(installationPrincipalId))
                .execute()

            insertSession(tx, accountPrincipalId, sessionRowId, credentialVerifier, createdAt, expiresAt)

            accountPrincipalId
        }

    /**
     * The one session-row statement, shared by the anonymous [insert] and step
     * 6 of [linkInstallation] so the two session kinds cannot drift apart in
     * their columns. [context] is the caller's: the store's own DSL for an
     * anonymous session, the transaction's DSL inside [linkInstallation].
     */
    private fun insertSession(
        context: DSLContext,
        principalId: UUID,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        context.insertInto(sessions)
            .set(sessions.ID, sessionRowId)
            .set(sessions.PRINCIPAL_ID, principalId)
            .set(sessions.CREDENTIAL_VERIFIER, credentialVerifier)
            .set(sessions.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
            .set(sessions.EXPIRES_AT, expiresAt.atOffset(ZoneOffset.UTC))
            .execute()
    }
}
