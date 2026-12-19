import Foundation

/// Reads and writes the device's settings in `UserDefaults`.
///
/// The store owns the versioned key and the encoding, and nothing else: it validates no
/// endpoint — that is `ClientConfiguration`'s job, reached through `BackendSession` — and
/// it decides no session. Keeping validation out of the writer is what lets `AppModel.apply`
/// promise that a refused address changes nothing: the value reaches the defaults only
/// after the endpoint has been accepted.
struct SettingsStore {
    private let defaults: UserDefaults
    private let initialSettings: AppSettings
    private let launchOverride: AppSettings?

    /// A store over `defaults`, using this build's own answer for what a fresh install
    /// starts from: a Debug simulator build defaults to the loopback development backend,
    /// every other install defaults to no backend.
    init(defaults: UserDefaults) {
        self.init(defaults: defaults, isDebugSimulator: Self.isDebugSimulatorBuild)
    }

    /// Test-facing initialiser: the Debug-simulator flag is injected, so the default a
    /// physical device gets is testable on the simulator that runs the tests, and the
    /// launch arguments are injected, so the state a launched process starts from is
    /// testable without launching one.
    ///
    /// - Parameter arguments: the process's own argument list, which is what carries the
    ///   Debug-only override `load` prefers over anything stored.
    init(defaults: UserDefaults,
         isDebugSimulator: Bool,
         arguments: [String] = ProcessInfo.processInfo.arguments) {
        self.defaults = defaults
        self.initialSettings = AppSettings.initial(isDebugSimulator: isDebugSimulator)
        #if DEBUG
        self.launchOverride = Self.launchArgumentOverride(in: arguments)
        #else
        self.launchOverride = nil
        #endif
    }

    /// Whether this build is a Debug build running in the simulator.
    ///
    /// The two conditions belong together: the loopback default is a development
    /// convenience, and only the simulator can serve plain http on loopback for the app
    /// under development. A Release build — the shape a TestFlight or App Store build takes
    /// — gets the same nil default as a device.
    static var isDebugSimulatorBuild: Bool {
        #if DEBUG && targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    /// The settings this launch should start from: the launch-argument override when the
    /// process was launched with one, otherwise the stored settings, otherwise the initial
    /// settings for this build.
    ///
    /// Three stored states are deliberately kept apart:
    ///
    /// - no value under `AppSettings.defaultsKey` is a fresh install, and gets
    ///   `AppSettings.initial`;
    /// - a stored value with no address is an **explicitly cleared** backend, and stays nil
    ///   across a restart instead of falling back to the loopback default;
    /// - a value that cannot be decoded is treated as a fresh install rather than raised,
    ///   because `load` runs during launch, where a defaults file a future version no longer
    ///   understands must not stop the app. The next `save` rewrites it in the current shape.
    func load() -> AppSettings {
        if let launchOverride {
            return launchOverride
        }
        guard let stored = defaults.object(forKey: AppSettings.defaultsKey) else {
            return initialSettings
        }
        // The stored form is the JSON `save` writes. A plain string is accepted as the same
        // JSON text because that is the shape a settings value takes when it is written under
        // this key from outside the app — a `defaults`-style command, or an older build that
        // stored the value as text.
        let data: Data? = switch stored {
        case let value as Data: value
        case let value as String: value.data(using: .utf8)
        default: nil
        }
        guard let data, let settings = Self.decode(data) else {
            return initialSettings
        }
        return settings
    }

    /// The settings value this process was launched with, if its arguments name the versioned
    /// key: `-dev.phrasematch.ios.settings.v1 <json>`. Debug builds only.
    ///
    /// This is how the UI tests state the settings a launch starts from — a cleared backend,
    /// or the loopback development backend — without writing app defaults, and without an App
    /// Group container or a developer team. A developer pointing the simulator at a LAN backend
    /// can use the same pair instead of typing the address.
    ///
    /// The pair is read from the raw argument list rather than from the defaults search list.
    /// The defaults route cannot carry this value: Foundation's argument-domain parser keeps a
    /// plain word or a number it is handed, but drops a value that looks to it like a property
    /// list, and a JSON settings value is one, so `UserDefaults` answers nil for exactly the
    /// shape this seam is meant to transport. Reading the pair here is what makes the value
    /// arrive unchanged.
    ///
    /// A repeated flag resolves to its last occurrence, the way a repeated command-line
    /// assignment does. A flag with no value after it, or a value that is not a settings value,
    /// is no override: the store falls back to what is stored, because a launch that states
    /// something unreadable has not stated a backend.
    static func launchArgumentOverride(in arguments: [String]) -> AppSettings? {
        let flag = "-\(AppSettings.defaultsKey)"
        guard let found = arguments.lastIndex(of: flag), found + 1 < arguments.count else {
            return nil
        }
        return Self.decode(Data(arguments[found + 1].utf8))
    }

    /// A settings value from JSON bytes, or nil when the bytes are not one.
    private static func decode(_ data: Data) -> AppSettings? {
        try? JSONDecoder().decode(AppSettings.self, from: data)
    }

    /// Persist the whole settings value under the versioned key.
    ///
    /// A nil `baseURL` is written as a stored object that simply carries no address, so
    /// "no backend configured" survives as the user's own choice. A launch-argument override
    /// is read once, at init, so saving during that launch writes the value the user just
    /// chose and nothing else changes. The only way this throws
    /// is an encoder failure on a value that is two fields wide; `AppModel.apply` treats
    /// that as "nothing changed", which it is, because the write comes last.
    func save(_ settings: AppSettings) throws {
        defaults.set(try JSONEncoder().encode(settings), forKey: AppSettings.defaultsKey)
    }
}
