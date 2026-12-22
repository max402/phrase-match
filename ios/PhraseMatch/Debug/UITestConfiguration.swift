#if DEBUG
import Foundation

/// What a launched app does with the UI-test launch arguments: which fixture to replay, which
/// storage namespace to keep this launch's data in, and whether it should behave as an offline
/// device (Debug only).
///
/// The three arguments a UI test passes are
///
/// ```text
/// -PMUITest YES -PMFixture generated -PMStorageNamespace <unique-id> [-PMOffline YES]
/// ```
///
/// and they say three different things, which is why they are three flags:
/// - the fixture names the bytes the transport replays, so a test states the scenario it needs —
///   `generated` is `wire/generated.sse`, `error` is `wire/error.sse`;
/// - the namespace isolates this launch's database and settings, so the cards one test saves are
///   not the cards the next one finds, and a test that saves never has to undo anything for the
///   test that runs after it. Two launches naming the same namespace see each other's data, which
///   is what a save-and-reopen test wants;
/// - the offline flag is a *scenario*, not a switch for the transport: it makes every request fail
///   as `PhraseMatchClientError.offline`, so a UI test reaches the offline states without the
///   simulator's network being turned off.
///
/// Like `SettingsStore`'s launch override, these arguments are read once, at launch, and a repeated
/// flag resolves to its last occurrence. They apply to a launch rather than to the app's stored
/// settings, so nothing here survives the process. All three of the required flags must be present
/// with non-empty values: a launch that states half a fixture run gets the ordinary app, because
/// a transport the test never asked for would answer requests the test was not prepared for.
///
/// A UI test can combine these with the existing `-dev.phrasematch.ios.settings.v1 <json>` override
/// to point a fixture run at some other backend address; the fixture transport answers whatever the
/// settings name, since it is that session's only transport.
struct UITestConfiguration {
    /// The contract fixture this launch replays, without the `wire/` prefix or the `.sse` suffix:
    /// `generated` is `contract/fixtures/wire/generated.sse`.
    let fixtureName: String

    /// The namespace this launch keeps its own database and settings under.
    let storageNamespace: String

    /// Whether every request this launch makes must fail as a device with no connection at all.
    let offline: Bool

    /// The flag that asks for a fixture run, and the value that means yes.
    static let testFlag = "-PMUITest"
    static let fixtureFlag = "-PMFixture"
    static let storageNamespaceFlag = "-PMStorageNamespace"
    static let offlineFlag = "-PMOffline"
    static let affirmativeValue = "YES"

    /// This launch's fixture settings, or nil when the arguments do not ask for a fixture run.
    static func current(arguments: [String] = ProcessInfo.processInfo.arguments) -> UITestConfiguration? {
        guard value(for: testFlag, in: arguments) == affirmativeValue else { return nil }
        guard let fixtureName = value(for: fixtureFlag, in: arguments), !fixtureName.isEmpty else {
            return nil
        }
        guard let namespace = value(for: storageNamespaceFlag, in: arguments), !namespace.isEmpty else {
            return nil
        }
        return UITestConfiguration(fixtureName: fixtureName,
                                   storageNamespace: namespace,
                                   offline: value(for: offlineFlag, in: arguments) == affirmativeValue)
    }

    /// The app's storage moved under this launch's namespace: a defaults suite of its own and a
    /// directory of its own inside the container.
    ///
    /// Both halves move together, the way `DatabaseLocation.resolveStorage` moves settings and
    /// cards together for one reason — a namespaced database beside the shared settings file would
    /// leave two launches agreeing on nothing. The suite starts empty, so a fixture launch starts
    /// from `AppSettings.initial`, which on the Debug simulator is the loopback development backend
    /// the fixture transport answers. And `isSharedAcrossProcesses` is false because a namespaced
    /// container is this launch's own, whatever the container under it is.
    func storage(over base: StorageLocations) -> StorageLocations {
        StorageLocations(defaults: UserDefaults(suiteName: "PMUITest.\(storageNamespace)") ?? base.defaults,
                         containerURL: base.containerURL
                             .appending(path: "PMUITest-\(storageNamespace)", directoryHint: .isDirectory),
                         isSharedAcrossProcesses: false)
    }

    /// Install this launch's fixture and build the session its client should run on.
    ///
    /// - Throws: ``FixtureTransportInstallError`` when this build's bundle does not carry the named
    ///   fixture, or when the card inside it cannot be read. The error is the caller's to handle
    ///   rather than an answer here: a fixture run whose fixture is unreadable must not fall through
    ///   to the ordinary transport and storage, because it would then be driving a real backend while
    ///   a test believed it was replaying bytes.
    func installFixtureSession() throws -> URLSession {
        try FixtureURLProtocol.install(fixture: fixtureName, offline: offline)
        return URLSession(configuration: BackendSession.fixtureSessionConfiguration())
    }

    /// The value after the last occurrence of `flag`, or nil when it has none. The pair must sit
    /// next to each other; a flag with nothing after it names no value.
    private static func value(for flag: String, in arguments: [String]) -> String? {
        guard let found = arguments.lastIndex(of: flag), found + 1 < arguments.count else { return nil }
        return arguments[found + 1]
    }
}
#endif
