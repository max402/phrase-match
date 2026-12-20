package app.phrasematch.storage

import app.phrasematch.identity.SessionStore
import app.phrasematch.identity.StoredSession
import app.phrasematch.storage.jooq.tables.AnonymousSessions
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.SQLDialect
import org.jooq.impl.DSL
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
 */
@Repository
class JooqSessionStore(dataSource: DataSource) : SessionStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val sessions = AnonymousSessions.ANONYMOUS_SESSIONS

    override fun insert(
        principalId: UUID,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        dsl.insertInto(sessions)
            .set(sessions.ID, sessionRowId)
            .set(sessions.PRINCIPAL_ID, principalId)
            .set(sessions.CREDENTIAL_VERIFIER, credentialVerifier)
            .set(sessions.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
            .set(sessions.EXPIRES_AT, expiresAt.atOffset(ZoneOffset.UTC))
            .execute()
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
}
