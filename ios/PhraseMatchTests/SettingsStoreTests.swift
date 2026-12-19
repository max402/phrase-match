import Foundation
import Testing

@testable import PhraseMatch

/// The settings value: what a fresh install starts from, what a restart finds, and what one
/// versioned key holds.
///
/// Every test runs over its own named defaults suite, so no test reads another's value and
/// nothing here writes the app's own settings. Reading "after a restart" means a *different*
/// `UserDefaults` object over the same suite name — the shape a relaunched app has, since a
/// new process resolves the same persisted preferences rather than the same in-memory object.
@Suite("SettingsStore")
struct SettingsStoreTests {
    /// AC1: the fresh-install answer this build gives on the simulator it is tested on.
    ///
    /// A Debug simulator build is the shape `./ios/scripts/test.sh` builds, so the default a
    /// developer gets when they launch the app for the first time is asserted against the real
    /// compile-time conditions here rather than against an injected flag.
    /// The cross-check that the default is an address this build's policy accepts needs the
    /// session layer, which is main-actor-isolated.
    @MainActor
    @Test("A fresh Debug simulator install defaults to the loopback backend")
    func freshDebugSimulatorDefaultsToLoopbackBackend() throws {
        let store = SettingsStore(defaults: TestDefaults("loopback-default").defaults)

        let settings = store.load()
        #expect(settings.baseURL == "http://127.0.0.1:8080")
        #expect(settings.baseURL == AppSettings.defaultSimulatorEndpoint)
        #expect(settings.targets == .both)
        // The default has to be an address this build's own policy accepts, or the default
        // itself would put a refused endpoint on the user's screen.
        #expect(try BackendSession.backendKey(for: settings.baseURL) == "http://127.0.0.1:8080")
    }

    /// AC1's other half, and the state a physical device starts in: no backend, so the app
    /// shows the Settings action instead of a loopback address that its transport would refuse.
    @Test("A device or other install defaults to no backend and both languages")
    func deviceDefaultsToNoBackend() throws {
        let settings = SettingsStore(defaults: TestDefaults("device-default").defaults,
                                     isDebugSimulator: false).load()

        #expect(settings.baseURL == nil)
        #expect(settings.targets == .both)
        #expect(settings == AppSettings.initial(isDebugSimulator: false))
        // A Release build — the shape a distributed app takes — gets the same nil default,
        // whatever runtime it happens to be tested on.
        #expect(AppSettings.initial(isDebugSimulator: true).baseURL == "http://127.0.0.1:8080")
    }

    /// AC3: the value written before a restart is the value found after it.
    @Test("Settings persist across a restart")
    func settingsPersistAcrossARestart() throws {
        let suite = TestDefaults("restart")
        let saved = AppSettings(baseURL: "https://PILOT.example.org/pilot-a", targets: .german)

        try SettingsStore(defaults: suite.defaults).save(saved)

        #expect(SettingsStore(defaults: suite.defaults).load() == saved)
    }

    /// AC3 for every visibility choice, including the default one: the language pick is part
    /// of the same value and has to come back with the address.
    @Test("Each visibility choice persists across a restart",
          arguments: [TargetVisibility.both, .german, .english])
    func eachVisibilityPersistsAcrossARestart(_ visibility: TargetVisibility) throws {
        let suite = TestDefaults("visibility-\(visibility.rawValue)")
        let saved = AppSettings(baseURL: "https://pilot.example.org", targets: visibility)

        try SettingsStore(defaults: suite.defaults).save(saved)

        let loaded = SettingsStore(defaults: suite.defaults).load()
        #expect(loaded == saved)
        #expect(loaded.targets == visibility)
    }

    /// AC3's sharp edge: an address the user *cleared* is a saved choice, not the absence of
    /// one. Falling back to the loopback default here would put a backend back on the screen
    /// that the user had just retired.
    @Test("An explicitly cleared endpoint stays cleared across a restart")
    func clearedEndpointStaysCleared() throws {
        let suite = TestDefaults("cleared")
        try SettingsStore(defaults: suite.defaults)
            .save(AppSettings(baseURL: "https://pilot.example.org", targets: .english))

        try SettingsStore(defaults: suite.defaults)
            .save(AppSettings(baseURL: nil, targets: .both))

        let loaded = SettingsStore(defaults: suite.defaults).load()
        #expect(loaded.baseURL == nil)
        #expect(loaded == AppSettings(baseURL: nil, targets: .both))
        // The distinction a restart must keep: no stored value at all is a fresh install,
        // which does get a default.
        #expect(SettingsStore(defaults: TestDefaults("cleared-fresh").defaults).load().baseURL
                == AppSettings.defaultSimulatorEndpoint)
    }

    /// The whole value lives under one key, and the key says which shape it holds.
    ///
    /// Pinning the key string is the point: renaming it is a deliberate migration, not a
    /// side effect of editing a constant, and a reader of the defaults gets to see the version.
    @Test("The complete settings value lives under one versioned key")
    func completeValueLivesUnderOneVersionedKey() throws {
        #expect(AppSettings.defaultsKey == "dev.phrasematch.ios.settings.v1")

        let suite = TestDefaults("versioned-key")
        let saved = AppSettings(baseURL: "https://pilot.example.org/Tunnel/A", targets: .english)
        try SettingsStore(defaults: suite.defaults).save(saved)

        let stored = try #require(suite.defaults.data(forKey: AppSettings.defaultsKey),
                                 "nothing was stored under \(AppSettings.defaultsKey)")
        #expect(try JSONDecoder().decode(AppSettings.self, from: stored) == saved)
        // One key only: the address and the language choice are not written separately.
        #expect(suite.defaults.object(forKey: "dev.phrasematch.ios.baseURL.v1") == nil)
    }

    /// A stored value this build cannot decode is a fresh install, not a launch failure.
    ///
    /// `load` runs inside `AppModel.init`, where throwing would mean the app cannot start at
    /// all. The next `save` writes the value in the current shape.
    @Test("An undecodable stored value falls back to the initial settings")
    func undecodableStoredValueFallsBackToInitial() throws {
        let corrupt = TestDefaults("corrupt")
        corrupt.defaults.set(Data("not json at all".utf8), forKey: AppSettings.defaultsKey)
        #expect(SettingsStore(defaults: corrupt.defaults).load()
                == AppSettings.initial(isDebugSimulator: true))
        #expect(SettingsStore(defaults: corrupt.defaults, isDebugSimulator: false).load()
                == AppSettings.initial(isDebugSimulator: false))

        let wrongType = TestDefaults("wrong-type")
        wrongType.defaults.set(42, forKey: AppSettings.defaultsKey)
        #expect(SettingsStore(defaults: wrongType.defaults).load()
                == AppSettings.initial(isDebugSimulator: true))
    }

    /// The same value written under the key by something other than `save`.
    ///
    /// A `defaults`-style command, or an older build that stored the value as text, leaves a
    /// string where `save` would have left JSON bytes. Reading it as the same JSON keeps that
    /// path open instead of throwing the value away as corrupt.
    @Test("A string under the key is read as the same JSON")
    func stringUnderTheKeyIsReadAsJSON() throws {
        let suite = TestDefaults("string-value")
        suite.defaults.set(#"{"baseURL":"https://pilot.example.org","targets":"german"}"#,
                           forKey: AppSettings.defaultsKey)

        #expect(SettingsStore(defaults: suite.defaults).load()
                == AppSettings(baseURL: "https://pilot.example.org", targets: .german))
    }

    /// The launch-argument seam the UI tests drive the launched app through: the pair
    /// `-<versioned key> <json>` states the settings one launch starts from.
    ///
    /// The value arrives unchanged here, which is the whole reason the pair is read from the
    /// argument list rather than from the defaults search list: Foundation's argument-domain
    /// parser keeps plain words and numbers and drops a value that looks to it like a property
    /// list, and a JSON settings value is one. A probe on this machine's own Foundation shows
    /// the difference — `-word hello` and `-num 42` come back as a string and a number, while
    /// `-json {"targets":"both"}` comes back as nothing at all.
    @Test("Launch arguments state the settings one launch starts from")
    func launchArgumentsStateTheStartingPointForOneLaunch() throws {
        let suite = TestDefaults("launch-override")
        // Something is stored, and a Debug simulator would default to loopback; the argument
        // has to beat both.
        try SettingsStore(defaults: suite.defaults, isDebugSimulator: false)
            .save(AppSettings(baseURL: "https://stored.example.org", targets: .german))

        let configured = SettingsStore(defaults: suite.defaults,
                                       isDebugSimulator: true,
                                       arguments: ["PhraseMatch",
                                                   "-\(AppSettings.defaultsKey)",
                                                   #"{"baseURL":"https://pilot.example.org","targets":"english"}"#,
                                                   "-unrelated", "thing"])
            .load()
        #expect(configured == AppSettings(baseURL: "https://pilot.example.org", targets: .english))

        // The cleared spelling — a value with no address — is the unconfigured state, which is
        // what a device with nothing configured is in.
        let cleared = SettingsStore(defaults: suite.defaults,
                                    isDebugSimulator: true,
                                    arguments: ["-\(AppSettings.defaultsKey)",
                                                #"{"targets":"both"}"#])
            .load()
        #expect(cleared == AppSettings(baseURL: nil, targets: .both))

        // The flag is the versioned key itself, so the launch-argument name and the stored key
        // cannot drift apart.
        #expect(AppSettings.defaultsKey == "dev.phrasematch.ios.settings.v1")
    }

    /// The override applies to that one launch only.
    ///
    /// Nothing on disk moves: the stored value is still what the next launch without arguments
    /// finds, which is what keeps a UI test's forced starting point from leaking into the test
    /// after it.
    @Test("A launch-argument override leaves the stored value alone")
    func launchArgumentOverrideLeavesTheStoredValueAlone() throws {
        let suite = TestDefaults("launch-scope")
        let saved = AppSettings(baseURL: "https://stored.example.org", targets: .german)
        try SettingsStore(defaults: suite.defaults, isDebugSimulator: false).save(saved)

        let overridden = SettingsStore(defaults: suite.defaults,
                                       isDebugSimulator: false,
                                       arguments: ["-\(AppSettings.defaultsKey)",
                                                   #"{"baseURL":"https://pilot.example.org","targets":"both"}"#])
            .load()
        #expect(overridden.baseURL == "https://pilot.example.org")

        #expect(SettingsStore(defaults: suite.defaults, isDebugSimulator: false).load() == saved)
        #expect(suite.defaults.object(forKey: AppSettings.defaultsKey) is Data)
    }

    /// An unreadable launch argument is no override at all.
    ///
    /// A launch that states something this build cannot read has not stated a backend, so the
    /// store falls back to what is stored — the same rule `load` already applies to a corrupt
    /// stored value. Nothing here can put a half-parsed endpoint on the user's screen.
    @Test("An unreadable launch argument is no override")
    func unreadableLaunchArgumentIsNoOverride() throws {
        let stored = AppSettings(baseURL: "https://stored.example.org", targets: .german)
        let suite = TestDefaults("launch-unreadable")
        try SettingsStore(defaults: suite.defaults, isDebugSimulator: false).save(stored)

        func loaded(_ arguments: [String]) -> AppSettings {
            SettingsStore(defaults: suite.defaults, isDebugSimulator: false,
                          arguments: arguments).load()
        }
        let flag = "-\(AppSettings.defaultsKey)"

        #expect(SettingsStore.launchArgumentOverride(in: ["PhraseMatch"]) == nil)
        #expect(SettingsStore.launchArgumentOverride(in: [flag]) == nil,
                "a flag with no value after it states nothing")
        #expect(SettingsStore.launchArgumentOverride(in: [flag, "not json"]) == nil)
        #expect(SettingsStore.launchArgumentOverride(in: [flag, #"{"targets":"spanish"}"#]) == nil,
                "a visibility this build does not have is not a settings value")
        #expect(SettingsStore.launchArgumentOverride(in: ["-some.other.key", #"{"targets":"both"}"#]) == nil)
        #expect(SettingsStore.launchArgumentOverride(in: [flag, #"{"targets":"both"}"#])
                == AppSettings(baseURL: nil, targets: .both))

        for arguments in [["-some.other.key", "value"], [flag, "not json"], [flag]] {
            #expect(loaded(arguments) == stored, "\(arguments) must fall back to the stored value")
        }
    }

    /// A repeated flag resolves to its last occurrence, the way a repeated command-line
    /// assignment does, so a caller cannot be surprised by an earlier pair it meant to replace.
    @Test("The last launch-argument pair wins")
    func lastLaunchArgumentPairWins() throws {
        let flag = "-\(AppSettings.defaultsKey)"
        let settings = SettingsStore.launchArgumentOverride(in: [
            flag, #"{"baseURL":"https://first.example.org","targets":"german"}"#,
            flag, #"{"baseURL":"https://second.example.org","targets":"english"}"#,
        ])

        #expect(settings == AppSettings(baseURL: "https://second.example.org", targets: .english))
    }
}

/// A defaults suite belonging to one test, with a name no other test uses.
///
/// `defaults` hands out a new `UserDefaults` object over that one suite each time it is read,
/// which is the shape a relaunch has: a fresh process resolves the same persisted preferences
/// through its own defaults object rather than the previous process's.
private struct TestDefaults {
    let name: String

    init(_ label: String) {
        name = "dev.phrasematch.unittest.settings.\(label).\(UUID().uuidString)"
    }

    var defaults: UserDefaults { UserDefaults(suiteName: name)! }
}
