package dev.phrasematch.android.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Device-history statements, all scoped by the backend column. */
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
}
