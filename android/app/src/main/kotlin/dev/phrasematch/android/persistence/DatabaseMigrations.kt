package dev.phrasematch.android.persistence

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Every schema migration the app registers, in order, the one place
 * `PhraseMatchDatabase.open` takes them from. Room's
 * `fallbackToDestructiveMigration` is never used anywhere in the app: an
 * unregistered version change fails to open loudly instead of wiping the
 * cache, the device history and the cached server history.
 *
 * [MIGRATION_1_2] (issue #132) adds the `server_history` table — the server
 * rows cached independently of the device's own submissions — and nothing
 * else: the version-1 `cards` and `device_history` tables keep their rows
 * untouched. Its DDL is the `server_history` entry of the committed schema
 * JSONs, and Room validates the migrated file against the exported version-2
 * schema when it opens, so a divergence fails loudly at open time.
 *
 * The exported schema JSONs (versions 1 and 2) are committed under
 * `android/app/schemas/` so reviewers can see schema changes; Room rejects a
 * mismatched or unmigrated database when it is opened.
 */
object DatabaseMigrations {

    /** Version 1 to version 2: add the server-history cache table. The
     *  table's primary key is (backend, id) exactly as the entity declares,
     *  so a repeated page merge stays idempotent from the first version a
     *  device ran this migration on. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(database: SupportSQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `server_history` (
                    `backend` TEXT NOT NULL,
                    `id` TEXT NOT NULL,
                    `card_id` TEXT NOT NULL,
                    `phrase` TEXT NOT NULL,
                    `source_language` TEXT NOT NULL,
                    `looked_up_at` TEXT NOT NULL,
                    PRIMARY KEY(`backend`, `id`)
                )
                """.trimIndent(),
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2)
}