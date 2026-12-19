import Foundation

/// Where the device's single SQLite file lives inside a container, and which
/// container a Phrase Match process uses.
///
/// The answer is a pure function of the container URL, so a relaunch resolves
/// the same database and offline reading survives the app being terminated —
/// which is the whole point of the cache. Both the app and the future Share
/// extension resolve their shared container through here, so they cannot
/// disagree about which file holds the cache. `resolveStorage` answers which
/// container that is — the App Group container when the group is available, app-private
/// storage when it is not — and its result says whether the answer really is shared
/// between processes, so a process that fell back to private storage never reports sharing
/// it does not have. Registering and provisioning that group for a paid team stays
/// GH-57.11's deployment work; nothing in this resolution waits for it.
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

    /// The App Group the iOS app and the iOS Share extension share their settings and their
    /// card cache through: `PhraseMatch.entitlements` grants exactly this one.
    ///
    /// One constant for both processes, because the two only share storage while they ask
    /// for the same group by the same string.
    static let appGroupIdentifier = "group.dev.phrasematch.ios"

    /// Resolve where one Phrase Match process keeps its settings and its database.
    ///
    /// The group container decides both halves together: settings and cards move into the
    /// shared container as a pair, because a shared database next to a private settings file
    /// would leave the app and the extension agreeing on the cards and disagreeing on which
    /// backend those cards belong to. When the container is unavailable — an App Store
    /// build whose group has not been provisioned yet, a Mac running the unit tests, or a
    /// checkout without any entitlement — the process runs on its own defaults and its own
    /// container and reports `isSharedAcrossProcesses == false`, which is the honest answer:
    /// the app works on its own, and the extension would get a database of its own.
    ///
    /// - Parameters:
    ///   - groupIdentifier: the group to ask for. Its defaults suite is used only when the
    ///     container for it exists, because the suite and the container live in the same
    ///     place and must not be chosen separately.
    ///   - containerURL: the group container to use, injected so a test can pass the same
    ///     container to two "processes" on a simulator with no developer team, and pass nil
    ///     to exercise the fallback. Omit it to look up the container for `groupIdentifier`.
    static func resolveStorage(
        groupIdentifier: String = appGroupIdentifier
    ) -> StorageLocations {
        resolveStorage(
            groupIdentifier: groupIdentifier,
            containerURL: FileManager.default.containerURL(
                forSecurityApplicationGroupIdentifier: groupIdentifier)
        )
    }

    static func resolveStorage(
        groupIdentifier: String = appGroupIdentifier,
        containerURL: URL?
    ) -> StorageLocations {
        if let containerURL, let defaults = UserDefaults(suiteName: groupIdentifier) {
            return StorageLocations(defaults: defaults,
                                    containerURL: containerURL,
                                    isSharedAcrossProcesses: true)
        }
        return StorageLocations(defaults: .standard,
                                containerURL: privateContainerURL(),
                                isSharedAcrossProcesses: false)
    }

    /// The directory a process stores its own database in when there is no group container:
    /// the sandbox's Application Support, which is where a cache belongs — not Documents,
    /// which is the user's, and not the caches directory, which the system may empty. The
    /// sandbox root is the last resort only because the domain mask has nothing else to name.
    /// `SQLiteCardStore` creates the directory when it first opens the file.
    private static func privateContainerURL() -> URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory())
    }
}

/// One process's resolved storage: which defaults suite holds its settings, which container
/// holds its database, and whether either is shared with the other Phrase Match process.
struct StorageLocations {
    /// Where the settings value is read and written.
    let defaults: UserDefaults

    /// The container directory that holds `DatabaseLocation.databaseFileName`.
    let containerURL: URL

    /// Whether `containerURL` is the App Group container, which is the only container the
    /// app and the Share extension can both open. False means this process is on its own
    /// private storage: it works, but its cache is not the extension's cache, and no screen
    /// or doc may say otherwise.
    let isSharedAcrossProcesses: Bool
}
