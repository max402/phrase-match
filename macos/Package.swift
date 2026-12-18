// swift-tools-version:6.0
import Foundation
import PackageDescription

// Tools version 6.0 puts every target in Swift 6 language mode by default.

// Workaround for a Swift Build flake with Command Line Tools: the build
// engine intermittently omits `-plugin-path` for the toolchain's swift-testing
// macro plugin (nested under `usr/lib/swift/host/plugins/testing`), so
// `swift test` fails with "plugin for module 'TestingMacros' not found".
// Pass the plugin path explicitly instead.

// Normalize a developer directory the way the `xcode-select` shims do: an
// Xcode application bundle root is expanded to its Developer contents
// directory.
func normalizeDeveloperDirectory(_ path: String) -> String {
    path.hasSuffix(".app") ? path + "/Contents/Developer" : path
}

// Resolve the developer directory selected for this build, in the same order
// as `xcode-select`: the `DEVELOPER_DIR` environment variable first, then the
// system-wide selection record. Manifests run sandboxed, so an
// `xcrun --find`-style query is unavailable; read the records `xcode-select`
// writes instead. Returns nil when no selection is recorded (for example when
// the default search mechanism applies), in which case no `-plugin-path` flag
// is passed and SwiftPM uses its built-in toolchain lookup.
func selectedDeveloperDirectory(fileManager: FileManager = .default) -> String? {
    if let developerDir = ProcessInfo.processInfo.environment["DEVELOPER_DIR"], !developerDir.isEmpty {
        return normalizeDeveloperDirectory(developerDir)
    }
    // Records written by `xcode-select --switch`: a symlink to the selected
    // developer directory (classic location) and file-based records holding
    // the path (newer xcode-select releases).
    let records = [
        "/var/db/xcode_select_link",
        "/var/select/developer_dir",
        "/usr/share/xcode-select/xcode_dir_path",
    ]
    for record in records {
        var target: String?
        if let link = try? fileManager.destinationOfSymbolicLink(atPath: record) {
            target = link
        } else if let contents = try? String(contentsOfFile: record, encoding: .utf8) {
            target = contents.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard let target, !target.isEmpty else { continue }
        return normalizeDeveloperDirectory(target)
    }
    return nil
}

func testingPluginSearchPath() -> [SwiftSetting] {
    guard let developerDir = selectedDeveloperDirectory() else { return [] }
    let candidates = [
        developerDir + "/usr/lib/swift/host/plugins/testing",
        developerDir + "/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/host/plugins/testing",
    ]
    for path in candidates where FileManager.default.fileExists(atPath: path + "/libTestingMacros.dylib") {
        return [.unsafeFlags(["-plugin-path", path])]
    }
    // The selected toolchain has no swift-testing macro plugin; omit the flag.
    return []
}

// The app target's placeholder panel uses AppKit (`NSTextField`) instead of
// SwiftUI so the package builds with Command Line Tools alone: CLT ships no
// `libSwiftUIMacros.dylib`, so SwiftUI property-wrapper macros (`@State` and
// friends) need a full Xcode toolchain. SwiftUI stays importable for later
// views; if a macro-needing view lands, the plan must record the full-Xcode
// prerequisite (Maxim's approval) before restoring a plugin-path flag.

let package = Package(
    name: "PhraseMatch",
    // iOS 17 beside macOS 14: the iOS app (`ios/`) links the `PhraseMatchCore`
    // product from this same package through a local package reference, so the
    // wire models, SSE parser and client are built for Apple silicon
    // simulators from this one manifest instead of being copied. The
    // `PhraseMatchApp` executable stays macOS-only; a platform entry here only
    // widens which platforms each product may be built for.
    platforms: [
        .macOS(.v14),
        .iOS(.v17)
    ],
    products: [
        .library(name: "PhraseMatchCore", targets: ["PhraseMatchCore"]),
        .executable(name: "PhraseMatchApp", targets: ["PhraseMatchApp"]),
    ],
    targets: [
        .target(name: "PhraseMatchCore"),
        .executableTarget(
            name: "PhraseMatchApp",
            dependencies: ["PhraseMatchCore"]
        ),
        .testTarget(
            name: "PhraseMatchCoreTests",
            dependencies: ["PhraseMatchCore"],
            swiftSettings: testingPluginSearchPath()
        ),
        // App-level tests: the hotkey registration and its failure paths
        // live in PhraseMatchApp, so they are covered by their own target
        // instead of widening PhraseMatchCoreTests' dependencies (T-010).
        // PhraseMatchCore is a direct dependency because the offscreen
        // panel layout tests (T-012 review round 2) use
        // `@testable import PhraseMatchCore` to build `LookupStream`s from
        // a fake client.
        .testTarget(
            name: "PhraseMatchAppTests",
            dependencies: ["PhraseMatchApp", "PhraseMatchCore"],
            swiftSettings: testingPluginSearchPath()
        ),
    ]
)