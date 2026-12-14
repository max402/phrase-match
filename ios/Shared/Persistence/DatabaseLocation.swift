import Foundation

/// Where the device's single SQLite file lives inside a container.
///
/// The answer is a pure function of the container URL, so a relaunch resolves
/// the same database and offline reading survives the app being terminated —
/// which is the whole point of the cache. Both the app and the future Share
/// extension resolve their shared container through here, so they cannot
/// disagree about which file holds the cache. The App Group that lets a second
/// process open that same container is GH-57.11's work, not this ticket's, and
/// the resolution here does not depend on it.
///
/// Only one file is used for every backend scope: a scope is a column value in
/// both tables (ADR 0001 item 8), not a file of its own, so switching backends
/// switches a scope rather than a database.
enum DatabaseLocation {
    /// The database file's name inside the container. SQLite keeps its own
    /// `-wal` and `-shm` siblings next to it while the file is in
    /// write-ahead-logging mode, so the name is passed to SQLite unchanged and
    /// never renamed per scope.
    static let databaseFileName = "phrasematch.sqlite"

    /// The database URL inside `containerURL`, which must be an absolute file
    /// URL — a container path, not an HTTP URL or a relative reference.
    ///
    /// The container itself need not exist yet: `SQLiteCardStore` creates the
    /// directory it needs when it first opens the file.
    static func databaseURL(containerURL: URL) throws -> URL {
        guard containerURL.isFileURL else {
            throw CardStoreFailure.location(
                "\(containerURL) is not a file URL; pass a container directory instead")
        }
        guard !containerURL.standardizedFileURL.path.isEmpty else {
            throw CardStoreFailure.location(
                "\(containerURL) names no directory to hold \(databaseFileName)")
        }
        return containerURL.standardizedFileURL.appending(path: databaseFileName)
    }
}
