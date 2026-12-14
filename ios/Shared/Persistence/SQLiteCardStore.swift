import Foundation
import PhraseMatchCore
import SQLite3

/// The local card cache and device history for one backend scope, in SQLite.
///
/// The store is an actor because SQLite serializes its own writers and this is
/// the one place the device's saved cards and submissions live: the lookup
/// screen, the history list and later the Share extension all read through it,
/// and actor isolation is what makes "one local transaction per completion"
/// (ADR 0001) a property of the code rather than a habit of the caller.
///
/// The file is a plain SQLite database, opened with the system library: no
/// third-party persistence layer crosses the iOS dependency boundary set by
/// ADR 0001, and every statement is written out here with bound parameters.
///
/// A scope is a column value, never a file name, so two `SQLiteCardStore`
/// instances over one file with different `backendKey` values are two
/// independent views of the same database — that is how switching the backend
/// base URL switches cache and history without touching the file.
actor SQLiteCardStore: CardStore {
    /// SQLite settings a store connection always asks for, read back from the
    /// store's own connection so a test can pin them instead of trusting the
    /// pragmas in the source.
    struct StorageSettings: Sendable {
        let busyTimeoutMilliseconds: Int
        let journalMode: String
    }

    private let database: SQLiteConnection
    private let backendKey: String

    // Statements are prepared once when the store opens and reused for the
    // store's whole life; each run resets the cursor first and releases it on
    // the way out, so a reused statement never carries a previous run's
    // bindings or a read snapshot into the next write.
    private let selectCardByID: SQLiteStatement
    private let selectCardByPhrase: SQLiteStatement
    private let writeCardRow: SQLiteStatement
    private let appendDeviceRow: SQLiteStatement
    private let selectDeviceHistory: SQLiteStatement

    /// Opens (creating the file when it is not there yet) the database at
    /// `databaseURL` and looks every row up under `backendKey`.
    ///
    /// `backendKey` is used exactly as it arrives: turning a base URL into the
    /// canonical scope key is the endpoint configuration's job — #120 extracts
    /// that normalization from the shared client — and re-normalizing it here
    /// would let two spellings of one backend reach one store by different
    /// routes and disagree about what a scope is.
    ///
    /// A directory that does not exist yet is created, so the very first launch
    /// into a fresh container works; a database at a schema version newer than
    /// this build knows is refused, and so is a schema this build cannot read
    /// — in that case the version bump rolls back with it and the file is left
    /// for a build that can handle it.
    init(databaseURL: URL, backendKey: String) throws {
        let database = try SQLiteConnection.open(fileURL: databaseURL)
        try DatabaseMigration.apply(to: database)

        // The store's statements are prepared immediately after the migration,
        // so a schema the two of them disagree about fails at open rather than
        // at the first lookup the user is waiting for.
        self.database = database
        self.backendKey = backendKey
        self.selectCardByID = try database.prepare(
            """
            SELECT card_json FROM cards
                WHERE backend_key = ?1 AND card_id = ?2;
            """)
        self.selectCardByPhrase = try database.prepare(
            """
            SELECT card_json FROM cards
                WHERE backend_key = ?1 AND normalized_phrase = ?2;
            """)
        self.writeCardRow = try database.prepare(
            """
            INSERT INTO cards (backend_key, card_id, normalized_phrase, revision, card_json)
                VALUES (?1, ?2, ?3, ?4, ?5)
                ON CONFLICT (backend_key, normalized_phrase) DO UPDATE SET
                    card_id = excluded.card_id,
                    revision = excluded.revision,
                    card_json = excluded.card_json
                WHERE excluded.revision >= cards.revision;
            """)
        self.appendDeviceRow = try database.prepare(
            """
            INSERT INTO device_history
                (backend_key, id, card_id, phrase, completed_at_reference_seconds,
                 sequence)
                SELECT ?1, ?2, ?3, ?4, ?5, COALESCE(MAX(sequence), 0) + 1
                    FROM device_history WHERE backend_key = ?1;
            """)
        self.selectDeviceHistory = try database.prepare(
            """
            SELECT id, card_id, phrase, completed_at_reference_seconds
                FROM device_history WHERE backend_key = ?1 ORDER BY sequence ASC;
            """)
    }

    /// The settings this store's connection is actually running with.
    var storageSettings: StorageSettings {
        get throws {
            StorageSettings(busyTimeoutMilliseconds: try database.busyTimeoutMilliseconds,
                            journalMode: try database.journalMode)
        }
    }

    // MARK: - Reading

    func card(id: UUID) throws -> CardEnvelope? {
        try readCard(using: selectCardByID, secondColumnValue: id.uuidString)
    }

    /// The stored snapshot is addressed by the phrase's normalized form, so
    /// every spelling that normalizes alike finds it and a lookup never re-reads
    /// a card the device already has.
    func card(phrase: String) throws -> CardEnvelope? {
        try readCard(using: selectCardByPhrase, secondColumnValue: PhraseKey.normalize(phrase))
    }

    func deviceHistory() throws -> [DeviceHistoryEntry] {
        try selectDeviceHistory.reset()
        defer { try? selectDeviceHistory.reset() }
        try selectDeviceHistory.bind(backendKey, at: 1)

        var entries: [DeviceHistoryEntry] = []
        while try selectDeviceHistory.step() {
            let entryID = try Self.decodedUUID(selectDeviceHistory.text(at: 0), column: "id")
            let cardID = try Self.decodedUUID(selectDeviceHistory.text(at: 1), column: "card_id")
            let phrase = try selectDeviceHistory.text(at: 2)
            let completedAt =
                Date(timeIntervalSinceReferenceDate: try selectDeviceHistory.double(at: 3))
            entries.append(DeviceHistoryEntry(id: entryID, cardID: cardID,
                                              phrase: phrase, completedAt: completedAt))
        }
        return entries
    }

    // MARK: - Writing

    func upsert(_ card: CardEnvelope) throws {
        try inTransaction { try self.writeSnapshot(card) }
    }

    /// Appends the submission and stores the snapshot in one transaction —
    /// ADR 0001's "one local transaction per completion" — with the guarded
    /// snapshot written last. The order matters twice over: the snapshot is the
    /// guarded, skippable half of a completion, so an arriving revision that
    /// loses to the stored one commits the row and nothing else (ADR 0001
    /// item 9), and a snapshot write that fails outright — a card id that
    /// already sits in this scope under another phrase — takes the row it just
    /// appended back with it, so a completion never leaves one half stored.
    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) throws {
        try inTransaction {
            try self.appendSubmission(cardID: card.id, submittedPhrase: submittedPhrase,
                                      completedAt: completedAt)
            try self.writeSnapshot(card)
        }
    }

    // MARK: - Statement plumbing

    private func readCard(using statement: SQLiteStatement,
                          secondColumnValue: String) throws -> CardEnvelope? {
        try statement.reset()
        defer { try? statement.reset() }
        try statement.bind(backendKey, at: 1)
        try statement.bind(secondColumnValue, at: 2)
        guard try statement.step() else { return nil }
        return try Self.decodeCard(statement.text(at: 0))
    }

    private func writeSnapshot(_ card: CardEnvelope) throws {
        try writeCardRow.reset()
        defer { try? writeCardRow.reset() }
        try writeCardRow.bind(backendKey, at: 1)
        try writeCardRow.bind(card.id.uuidString, at: 2)
        try writeCardRow.bind(PhraseKey.normalize(card.content.source.phrase), at: 3)
        try writeCardRow.bind(Int64(clamping: card.revision), at: 4)
        try writeCardRow.bind(Self.encodeCard(card), at: 5)
        // The guard lives in the statement's own `WHERE`, so an older revision
        // is a step that changes no row rather than a decision made here in
        // Swift from a value read a moment earlier.
        try writeCardRow.execute()
    }

    private func appendSubmission(cardID: UUID, submittedPhrase: String,
                                  completedAt: Date) throws {
        try appendDeviceRow.reset()
        defer { try? appendDeviceRow.reset() }
        // ?1 is the scope twice over: the row's own column and the partition
        // the next sequence number is counted within, so two backends in one
        // file never share a position.
        try appendDeviceRow.bind(backendKey, at: 1)
        try appendDeviceRow.bind(UUID().uuidString, at: 2)
        try appendDeviceRow.bind(cardID.uuidString, at: 3)
        try appendDeviceRow.bind(submittedPhrase, at: 4)
        // The column is a `REAL` count of seconds since Foundation's reference
        // date, which is the number a `Date` already is, so the instant the
        // lookup finished is stored and read back unchanged — device-history
        // entries are stamped mid-second, not on a millisecond boundary.
        try appendDeviceRow.bind(completedAt.timeIntervalSinceReferenceDate, at: 5)
        try appendDeviceRow.execute()
    }

    private func inTransaction(_ body: () throws -> Void) throws {
        try database.run("BEGIN IMMEDIATE")
        do {
            try body()
            try database.run("COMMIT")
        } catch {
            // The failure the caller caused is the one worth reporting; a
            // rollback that itself fails leaves the transaction open, and the
            // next statement's own error says so.
            try? database.run("ROLLBACK")
            throw error
        }
    }

    // MARK: - Values in columns

    /// A card is cached as the exact envelope the backend sent, so a snapshot
    /// reopened after a relaunch compares equal to the card the lookup displayed.
    ///
    /// `card_json` is this store's own column rather than a message on the wire,
    /// so it is written and read by a matched plain `JSONEncoder` and
    /// `JSONDecoder`, which keep a `Date` as the number of seconds since
    /// Foundation's reference date that a `Date` already holds. The contract's
    /// `WireCoding` is the right tool for HTTP bodies and the wrong one here: its
    /// canonical timestamp form stops at milliseconds, so re-encoding a card
    /// through it would quietly cut anything finer away before caching. A lookup
    /// backend stamps a generated card with its system clock and persists
    /// microseconds, so an arriving `updatedAt` is routinely finer than the wire
    /// encoder would keep.
    private static func encodeCard(_ card: CardEnvelope) throws -> String {
        // Per call rather than shared: `JSONEncoder` is a mutable class, and this
        // store encodes once per cached card, so a process-long instance would be
        // state to police for no gain.
        let data = try JSONEncoder().encode(card)
        return String(decoding: data, as: UTF8.self)
    }

    private static func decodeCard(_ cardJSON: String) throws -> CardEnvelope {
        do {
            // The encoder's matched partner: the same default `Date` coding, so
            // whatever precision went into the column comes back out of it.
            return try JSONDecoder().decode(CardEnvelope.self, from: Data(cardJSON.utf8))
        } catch {
            throw CardStoreFailure.sql(
                operation: "decode a cached card",
                result: SQLITE_ERROR,  // SQLite stored it; this build cannot read it back.
                message: "the cached card_json is not an envelope this build can decode: \(error)")
        }
    }

    private static func decodedUUID(_ text: String, column: String) throws -> UUID {
        guard let uuid = UUID(uuidString: text) else {
            throw CardStoreFailure.sql(
                operation: "read device_history.\(column)",
                result: SQLITE_ERROR,  // SQLite stored it; this build cannot read it back.
                message: "\(text) is not a UUID")
        }
        return uuid
    }
}

// MARK: - SQLite handles

/// One open SQLite file, plus the statements prepared against it.
///
/// Not `Sendable`: the store's actor isolation serializes every use, which is
/// what lets a plain class hold a non-thread-safe C handle. Closing is the
/// connection's own job — the statements it prepared are finalized first, and
/// `sqlite3_close_v2` is used so that a statement outliving this object by one
/// release step closes the handle when it goes away instead of leaking it.
final class SQLiteConnection {
    /// How long a writer waits for a lock another connection holds before it
    /// gives up. Bounded on purpose: a lookup screen must not hang behind a
    /// stalled reader, and two seconds is longer than any write this store
    /// makes and short enough to feel like a failure to the person waiting.
    static let busyTimeoutMilliseconds: Int = 2_000

    private let handle: OpaquePointer
    let fileURL: URL
    private var prepared: [SQLiteStatement] = []

    /// Opens `fileURL`, creating the file and any missing parent directory.
    ///
    /// WAL is set before anything else, because SQLite refuses a journal-mode
    /// change from inside a transaction and because it is what lets the history
    /// list keep reading while a completion is committing. The busy timeout is
    /// per-connection, so it is applied here rather than expected to be
    /// inherited from the file.
    static func open(fileURL: URL) throws -> SQLiteConnection {
        let directory = fileURL.deletingLastPathComponent()
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory,
                                                    withIntermediateDirectories: true)
        }

        var handle: OpaquePointer?
        let result = fileURL.path.withCString { path in
            sqlite3_open_v2(path, &handle,
                            SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX,
                            nil)
        }
        guard result == SQLITE_OK, let opened = handle else {
            // SQLite may hand back a handle even when the open failed, and its
            // error text is only reachable through that handle, so read the
            // message before releasing it.
            let message = handle.flatMap { sqlite3_errmsg($0).map { String(cString: $0) } }
                ?? "sqlite3_open_v2 returned no handle"
            if let handle { sqlite3_close_v2(handle) }
            throw CardStoreFailure.sql(operation: "open \(fileURL.path)", result: result,
                                       message: message)
        }

        let connection = SQLiteConnection(handle: opened, fileURL: fileURL)
        try connection.run("PRAGMA journal_mode=WAL;")
        try connection.run("PRAGMA busy_timeout = \(SQLiteConnection.busyTimeoutMilliseconds);")
        return connection
    }

    private init(handle: OpaquePointer, fileURL: URL) {
        self.handle = handle
        self.fileURL = fileURL
    }

    deinit {
        for statement in prepared { statement.finalize() }
        sqlite3_close_v2(handle)
    }

    /// Runs one statement to completion and releases it, for DDL, pragmas and
    /// transaction control: nothing that runs once stays prepared. A pragma
    /// that answers a row (`journal_mode`, `user_version`) is stepped over.
    func run(_ sql: String) throws {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        try stepUntilDone(statement, operation: naming(sql))
    }

    /// The first column of the first row of a one-shot query, or nil when it
    /// returns no rows.
    func selectInt64(_ sql: String) throws -> Int64? {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { return nil }
        return sqlite3_column_int64(statement, 0)
    }

    func selectText(_ sql: String) throws -> String? {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { return nil }
        guard let text = sqlite3_column_text(statement, 0) else { return nil }
        return String(cString: text)
    }

    /// Prepares a statement the caller keeps for repeated execution. It is
    /// finalized when this connection goes away, before the handle closes.
    func prepare(_ sql: String) throws -> SQLiteStatement {
        let raw = try prepareTemporary(sql)
        let statement = SQLiteStatement(database: handle, handle: raw, sql: sql)
        prepared.append(statement)
        return statement
    }

    /// Runs `body` between `BEGIN IMMEDIATE` and `COMMIT`, and rolls the whole
    /// thing back if `body` — or the commit — fails. `IMMEDIATE` takes the write
    /// lock at the start so a completion either gets the lock now or waits for
    /// the busy timeout, instead of failing partway when another writer commits
    /// first.
    func transaction(_ body: () throws -> Void) throws {
        try run("BEGIN IMMEDIATE")
        do {
            try body()
            try run("COMMIT")
        } catch {
            try? run("ROLLBACK")
            throw error
        }
    }

    var userVersion: Int {
        get throws { Int(try selectInt64("PRAGMA user_version;") ?? 0) }
    }

    func setUserVersion(_ version: Int) throws {
        // SQLite interpolates nothing here: the version is an Int this file
        // wrote, so the statement is safe to build by interpolation.
        try run("PRAGMA user_version = \(version);")
    }

    var busyTimeoutMilliseconds: Int {
        get throws { Int(try selectInt64("PRAGMA busy_timeout;") ?? 0) }
    }

    var journalMode: String {
        get throws { try selectText("PRAGMA journal_mode;") ?? "" }
    }

    /// Proves the table and every column a later statement reads really exist,
    /// by preparing the select over them: exactly what SQLite checks when the
    /// store prepares its own statements, run here while the schema step can
    /// still be rolled back.
    func validate(table: String, columns: [String]) throws {
        try run("SELECT \(columns.joined(separator: ", ")) FROM \(table) WHERE 0;")
    }

    private func prepareTemporary(_ sql: String) throws -> OpaquePointer {
        var raw: OpaquePointer?
        let result = sql.withCString { text in
            sqlite3_prepare_v2(handle, text, -1, &raw, nil)
        }
        guard result == SQLITE_OK, let raw else {
            // A rejected statement can still leave a half-built one behind, and
            // only finalizing it releases the memory SQLite attached to it.
            if let raw { sqlite3_finalize(raw) }
            throw CardStoreFailure.sql(operation: naming("prepare \(sql)"), result: result,
                                       message: lastMessage)
        }
        return raw
    }

    private func stepUntilDone(_ statement: OpaquePointer, operation: String) throws {
        var result = sqlite3_step(statement)
        while result == SQLITE_ROW { result = sqlite3_step(statement) }
        guard result == SQLITE_DONE else {
            throw CardStoreFailure.sql(operation: operation, result: result, message: lastMessage)
        }
    }

    /// SQLite's own words about the last failure on this connection, which are
    /// the only diagnosis worth handing a caller: they name the constraint, the
    /// table and the columns.
    private var lastMessage: String {
        sqlite3_errmsg(handle).map { String(cString: $0) } ?? ""
    }

    /// Names the file a statement ran on, so a caller that resolved the wrong
    /// container sees which file it actually reached.
    private func naming(_ statement: String) -> String {
        "\(statement) on \(fileURL.lastPathComponent)"
    }
}

/// A prepared statement bound to the connection that prepared it.
///
/// Not `Sendable`, for the same reason the connection is not: the store's
/// actor isolation owns it. `finalize` is idempotent, so the connection's
/// closing sweep and this object's own deallocation cannot finalize twice.
final class SQLiteStatement {
    private var handle: OpaquePointer?
    private let database: OpaquePointer
    let sql: String

    /// SQLite copies a bound text value when it is given the transient
    /// destructor, so the Swift string may go away as soon as the bind returns.
    /// `SQLITE_TRANSIENT` is a cast in a C macro and Swift cannot import that,
    /// so the same destructor is spelled directly.
    private static let transientDestructor: sqlite3_destructor_type =
        unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    init(database: OpaquePointer, handle: OpaquePointer, sql: String) {
        self.database = database
        self.handle = handle
        self.sql = sql
    }

    deinit { finalize() }

    /// Releases the cursor and any bindings a previous run left behind, so the
    /// next run starts from the beginning. A select left partway through keeps
    /// SQLite's read snapshot open, which is why every caller releases it —
    /// including the ones that fail.
    func reset() throws {
        guard let handle else { return }
        let result = sqlite3_reset(handle)
        guard result == SQLITE_OK else {
            throw CardStoreFailure.sql(operation: "reset \(sql)", result: result,
                                       message: message)
        }
    }

    /// Steps once. True when a row is now readable, false when the statement is
    /// exhausted.
    func step() throws -> Bool {
        let result = sqlite3_step(try requiredHandle())
        switch result {
        case SQLITE_ROW: return true
        case SQLITE_DONE: return false
        default:
            throw CardStoreFailure.sql(operation: "step \(sql)", result: result, message: message)
        }
    }

    /// Runs a statement that returns no rows — an INSERT, UPDATE or DDL — to
    /// completion.
    func execute() throws {
        let returnedARow = try step()
        guard !returnedARow else {
            throw CardStoreFailure.sql(
                operation: "run \(sql)", result: SQLITE_ROW,
                message: "expected a write statement and got a row")
        }
    }

    func bind(_ text: String, at index: Int32) throws {
        // The handle is read outside the `withCString` closure, which cannot
        // throw: the pointer it hands over is only valid inside, and the
        // transient destructor makes SQLite copy the text before the closure
        // returns, so nothing here outlives the call.
        let handle = try requiredHandle()
        let result = text.withCString { value in
            sqlite3_bind_text(handle, index, value, -1, Self.transientDestructor)
        }
        try checkBind(result, index: index)
    }

    func bind(_ value: Int64, at index: Int32) throws {
        try checkBind(sqlite3_bind_int64(requiredHandle(), index, value), index: index)
    }

    /// Binds the 8-byte float a `REAL` column holds, exactly as this process
    /// carries it.
    func bind(_ value: Double, at index: Int32) throws {
        try checkBind(sqlite3_bind_double(requiredHandle(), index, value), index: index)
    }

    /// The text in a column of the current row.
    func text(at column: Int32) throws -> String {
        guard let text = sqlite3_column_text(try requiredHandle(), column) else {
            throw CardStoreFailure.sql(
                operation: "read column \(column) of \(sql)", result: SQLITE_ERROR,
                message: "column \(column) is not text this build can read")
        }
        return String(cString: text)
    }

    /// The integer in a column of the current row.
    func int64(at column: Int32) throws -> Int64 {
        sqlite3_column_int64(try requiredHandle(), column)
    }

    /// The 8-byte float in a column of the current row, exactly as SQLite holds
    /// it — the representation a `REAL` timestamp column is written with.
    func double(at column: Int32) throws -> Double {
        sqlite3_column_double(try requiredHandle(), column)
    }

    /// Finalizes this statement, releasing it from the connection that prepared
    /// it. Idempotent.
    func finalize() {
        guard let handle else { return }
        self.handle = nil
        sqlite3_finalize(handle)
    }

    private func requiredHandle() throws -> OpaquePointer {
        guard let handle else {
            throw CardStoreFailure.sql(operation: "use \(sql)", result: SQLITE_MISUSE,
                                       message: "the statement was already finalized")
        }
        return handle
    }

    private func checkBind(_ result: Int32, index: Int32) throws {
        guard result == SQLITE_OK else {
            throw CardStoreFailure.sql(
                operation: "bind parameter \(index) of \(sql)", result: result, message: message)
        }
    }

    private var message: String {
        sqlite3_errmsg(database).map { String(cString: $0) } ?? ""
    }
}
