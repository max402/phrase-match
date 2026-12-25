package dev.phrasematch.android.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Cached-card statements, all scoped by the backend column. */
@Dao
interface CardDao {

    @Query(
        """
        SELECT * FROM cards
            WHERE backend = :backend AND card_id = :cardId
        """
    )
    suspend fun findByCardId(backend: String, cardId: String): CardEntity?

    @Query(
        """
        SELECT * FROM cards
            WHERE backend = :backend AND normalized_phrase = :normalizedPhrase
        """
    )
    suspend fun findByNormalizedPhrase(backend: String, normalizedPhrase: String): CardEntity?

    @Query(
        """
        SELECT * FROM cards
            WHERE backend = :backend AND card_id = :cardId
        """
    )
    fun observeByCardId(backend: String, cardId: String): Flow<CardEntity?>

    /**
     * The revision guard of ADR 0001 item 9, expressed as the statement's own
     * `WHERE`: it touches the row for this backend plus this card id only,
     * and only when the stored revision is not newer than the arriving one.
     * An older arrival changes no row; the caller then checks whether the row
     * exists to tell "stale arrival" (skip) from "no snapshot yet" (insert).
     *
     * `normalized_phrase` is deliberately absent from the update list: the
     * contract forbids re-keying a card, so a snapshot keeps the phrase it
     * was cached under. Returns the number of rows changed.
     */
    @Query(
        """
        UPDATE cards
            SET revision = :revision, card_json = :cardJson
            WHERE backend = :backend AND card_id = :cardId AND revision <= :revision
        """
    )
    suspend fun replaceIfNotStale(backend: String, cardId: String, revision: Long, cardJson: String): Int

    /** Insert one snapshot. Either uniqueness — this backend plus this card
     *  id, or this backend plus this normalized phrase — makes the insert a
     *  constraint failure that aborts the enclosing transaction. */
    @Insert
    suspend fun insert(entity: CardEntity)

    /** Drop the snapshot holding a phrase in this scope, so that a card with
     *  a new id (a recreated backend database) can take the phrase over. */
    @Query(
        """
        DELETE FROM cards
            WHERE backend = :backend AND normalized_phrase = :normalizedPhrase
        """
    )
    suspend fun deleteByNormalizedPhrase(backend: String, normalizedPhrase: String)

    /** The id alone, so a caller can ask "does this scope already hold a row
     *  for this card?" without decoding the snapshot. */
    @Query(
        """
        SELECT card_id FROM cards
            WHERE backend = :backend AND card_id = :cardId
        """
    )
    suspend fun findCardId(backend: String, cardId: String): String?

    /** Drop every snapshot in this scope and only this scope (GH-258, the
     *  account deletion's local wipe). Returns the number of rows removed. */
    @Query(
        """
        DELETE FROM cards
            WHERE backend = :backend
        """
    )
    suspend fun deleteAllInScope(backend: String): Int
}
