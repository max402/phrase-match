import Foundation
import SQLite3

/// The local database's schema, one step at a time.
///
/// The version a file carries is SQLite's own `PRAGMA user_version`, which is
/// transactional: bumping it and creating the tables it describes commit
/// together, so an interrupted or half-applied step leaves the file exactly as
/// the next launch will expect it to be — either the step ran and its version
/// is recorded, or neither happened and the step runs again. There is no side
/// table to keep in sync.
///
/// Steps run in version order and only the missing ones run, so an up-to-date
/// file runs no DDL at all and a file left by an earlier build is brought
/// forward in place. A file *newer* than this build knows is refused rather
/// than silently downgraded.
enum DatabaseMigration {
    /// A table the store's own statements read, and the columns they read from
    /// it. Declaring them lets `apply` prove the schema really has them — by
    /// preparing the select over those columns, which is exactly the check
    /// SQLite makes when the store prepares its statements — before the step
    /// that was supposed to create them commits.
    struct TableContract: Sendable {
        let table: String
        let columns: [String]
    }

    /// One schema step. `statements` run in order, then `tables` are verified,
    /// then `version` is recorded, all inside the step's transaction.
    struct Step: Sendable {
        let version: Int
        let statements: [String]
        let tables: [TableContract]
    }

    /// Version 1 is the base store ADR 0001 describes for one device:
    ///
    /// - `cards` holds the cache. Its primary key is the backend scope plus the
    ///   id the backend gave the card — the partition ADR 0001 item 8 requires,
    ///   so two backends' cards for the same phrase coexist as two rows — and a
    ///   unique index on scope plus normalized phrase makes the phrase lookup
    ///   address exactly one snapshot. `revision` is what the guard in
    ///   `SQLiteCardStore` compares instead of decoding `card_json`.
    /// - `device_history` holds one row per lookup this device saw complete
    ///   (ADR 0001 item 10). `phrase` keeps the submitted bytes, and
    ///   `sequence` is what keeps submissions in the order they happened: two
    ///   submissions of the same instant, or two rows sharing a card id, stay
    ///   in submission order because the sequence, not the timestamp, orders
    ///   them. `completed_at_reference_seconds` is a `REAL` count of seconds
    ///   since Foundation's reference date (2001-01-01T00:00:00Z), which is the
    ///   number a `Date` already holds: SQLite stores an 8-byte float unchanged,
    ///   so a completion stamped partway through a second comes back from the
    ///   file as the instant that was written, and the name says which epoch the
    ///   value is measured from.
    static let steps: [Step] = [
        Step(
            version: 1,
            statements: [
                """
                CREATE TABLE IF NOT EXISTS cards (
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    card_json TEXT NOT NULL,
                    PRIMARY KEY (backend_key, card_id),
                    UNIQUE (backend_key, normalized_phrase)
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS device_history (
                    id TEXT NOT NULL,
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    phrase TEXT NOT NULL,
                    completed_at_reference_seconds REAL NOT NULL,
                    sequence INTEGER NOT NULL,
                    PRIMARY KEY (backend_key, id)
                );
                """,
                """
                CREATE INDEX IF NOT EXISTS device_history_order
                    ON device_history (backend_key, sequence);
                """,
            ],
            tables: [
                TableContract(table: "cards",
                              columns: ["backend_key", "card_id", "normalized_phrase",
                                        "revision", "card_json"]),
                TableContract(table: "device_history",
                              columns: ["id", "backend_key", "card_id", "phrase",
                                        "completed_at_reference_seconds", "sequence"]),
            ]
        ),
    ]

    /// The highest version this build can bring a file to.
    static var latestVersion: Int { steps.map(\.version).max() ?? 0 }

    /// Brings `database` to `latestVersion`, running only the steps it is
    /// missing. Each step is one transaction, so a failure anywhere in it —
    /// including the schema check at the end — leaves `user_version` where it
    /// was and stores no table of its own.
    static func apply(to database: SQLiteConnection) throws {
        let installed = try database.userVersion
        guard installed <= latestVersion else {
            throw CardStoreFailure.sql(
                operation: "PRAGMA user_version",
                result: SQLITE_ERROR,  // SQLite had no opinion here; this build refused the file.
                message: "the database is at schema version \(installed), above the "
                    + "\(latestVersion) this build knows; open it with the build that wrote it")
        }

        for step in steps.sorted(by: { $0.version < $1.version }) where step.version > installed {
            try database.transaction {
                for statement in step.statements { try database.run(statement) }
                for table in step.tables {
                    try database.validate(table: table.table, columns: table.columns)
                }
                try database.setUserVersion(step.version)
            }
        }
    }
}
