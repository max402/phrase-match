package dev.phrasematch.android.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Device-history and server-history statements, all scoped by the backend
 *  column; the two tables are independent (issue #132). */
@Dao
interface HistoryDao {

    /** Append one submission row. The caller supplies every field except
     *  `insertion_order`, whose zero lets Room omit the column so SQLite
     *  assigns the next row position. */
    @Insert
    suspend fun insert(entity: DeviceHistoryEntity)

    /** One scope's submissions oldest first: ordered by the row counter, not
     *  by `completed_at`, so the list shows the order the submissions
     *  happened in whatever times were stamped on them (ADR 0001 item 10). */
    @Query(
        """
        SELECT * FROM device_history
            WHERE backend = :backend
            ORDER BY insertion_order ASC
        """
    )
    fun observeByBackend(backend: String): Flow<List<DeviceHistoryEntity>>

    /**
     * Merge one server-history page: every row is written under its own
     * (backend, id) primary key, so a repeated page — the same delivery, or
     * an overlapping pagination window — updates the rows it already holds
     * instead of appending duplicates. Idempotent per (backend, id) by the
     * key itself; the caller runs it inside one transaction.
     */
    @Upsert
    suspend fun upsertServerHistory(entities: List<ServerHistoryEntity>)

    /**
     * One scope's cached server rows, newest first. The wire history id is a
     * decimal string of unbounded length, so the order is derived from the
     * text numerically — by significant length first, then by lexicographic
     * value — which orders ids past the 64-bit range correctly without
     * parsing them: `LENGTH(id) DESC, id DESC`. Within equal lengths the
     * lexicographic comparison **is** the numeric one. The stored ids stay
     * the exact wire strings; nothing here rewrites them.
     */
    @Query(
        """
        SELECT * FROM server_history
            WHERE backend = :backend
            ORDER BY LENGTH(id) DESC, id DESC
        """
    )
    fun observeServerHistory(backend: String): Flow<List<ServerHistoryEntity>>

    /** Drop this scope's device history and only this scope's (GH-258, the
     *  account deletion's local wipe). Returns the number of rows removed. */
    @Query(
        """
        DELETE FROM device_history
            WHERE backend = :backend
        """
    )
    suspend fun deleteAllInScope(backend: String): Int

    /** Drop this scope's cached server history and only this scope's (GH-258,
     *  the account deletion's local wipe). Returns the number of rows
     *  removed. */
    @Query(
        """
        DELETE FROM server_history
            WHERE backend = :backend
        """
    )
    suspend fun deleteAllServerHistory(backend: String): Int
}
