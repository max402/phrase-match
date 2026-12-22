package dev.phrasematch.android.persistence

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * One cached card snapshot inside one backend scope (schema version 1).
 *
 * The primary key is the backend column plus the id the backend gave the
 * card, so two scopes in one file hold independent rows for the same card
 * (ADR 0001 item 8) and the revision guard compares an arriving card only
 * against the row for its own id (item 9). The unique index on backend plus
 * normalized phrase is the second, phrase-shaped door into the same row:
 * the shared normalization rule pins one backend card per normalized phrase
 * (the device and the backend run the identical rule, verified by
 * `contract/fixtures/mobile/normalization.json`), so a phrase names at most
 * one snapshot per scope — and a second card that would take a phrase a
 * first card already answers is a contract violation the index refuses,
 * inside the completion transaction.
 *
 * `normalized_phrase` is written on insert and never updated: the contract
 * forbids re-keying a card (ADR 0001 item 12 keeps the source structure
 * fixed), so the key a snapshot was cached under is the key it keeps.
 *
 * `card_json` is the exact `WireJson` envelope text for the card. Wire
 * timestamps are strings the client never rewrites, so caching the encoded
 * envelope preserves revision, `updatedAt` and every text field through a
 * reopen exactly as the lookup saw them.
 */
@Entity(
    tableName = "cards",
    primaryKeys = ["backend", "card_id"],
    indices = [
        Index(
            name = "cards_backend_normalized_phrase",
            unique = true,
            value = ["backend", "normalized_phrase"],
        ),
    ],
)
data class CardEntity(
    @ColumnInfo(name = "backend") val backend: String,
    @ColumnInfo(name = "card_id") val cardId: String,
    @ColumnInfo(name = "normalized_phrase") val normalizedPhrase: String,
    val revision: Long,
    @ColumnInfo(name = "card_json") val cardJson: String,
)
