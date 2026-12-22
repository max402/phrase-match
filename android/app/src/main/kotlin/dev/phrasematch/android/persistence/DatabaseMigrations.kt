package dev.phrasematch.android.persistence

import androidx.room.migration.Migration

/**
 * Every schema migration the app registers, in order, the one place
 * `PhraseMatchDatabase.open` takes them from. Room's
 * `fallbackToDestructiveMigration` is never used anywhere in the app: with
 * an empty list here a file at a future version fails to open loudly (see
 * the instrumentation test pinning that), which is the intended behavior
 * until a migration exists for it.
 *
 * Version 1 — the card cache and the device history — is the baseline this
 * build ships, so the list is currently empty. The server-history ticket
 * adds `MIGRATION_1_2` (its new `server_history` table plus nothing else)
 * to this array; the exported schema JSONs make any unregistered drift a
 * build failure, not a silent one.
 */
object DatabaseMigrations {

    val ALL: Array<Migration> = arrayOf()
}
