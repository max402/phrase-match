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

// The same Swift Build flake also hits the SwiftUI property-wrapper macros
// (`@State` and friends): Command Line Tools ship no `libSwiftUIMacros.dylib`,
// so building the AppKit/SwiftUI app target fails with "plugin for module
// 'SwiftUIMacros' not found". When an Xcode installation is present, its
// macOS platform directory carries the plugin; pass that directory as an
// additional `-plugin-path`. No-op when the plugin cannot be found.
func swiftUIPluginSearchPath() -> [SwiftSetting] {
    var candidates: [String] = []
    if let developerDir = selectedDeveloperDirectory() {
        candidates.append(contentsOf: [
            developerDir + "/Platforms/MacOSX.platform/Developer/usr/lib/swift/host/plugins",
            developerDir + "/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/host/plugins",
            developerDir + "/usr/lib/swift/host/plugins",
        ])
    }
    // Command Line Tools never ship the SwiftUI macro plugin; fall back to a
    // co-installed Xcode application, which carries it under its macOS
    // platform directory.
    candidates.append(
        "/Applications/Xcode.app/Contents/Developer/Platforms/MacOSX.platform/Developer/usr/lib/swift/host/plugins"
    )
    for path in candidates where FileManager.default.fileExists(atPath: path + "/libSwiftUIMacros.dylib") {
        return [.unsafeFlags(["-plugin-path", path])]
    }
    return []
}

let package = Package(
    name: "PhraseMatch",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .library(name: "PhraseMatchCore", targets: ["PhraseMatchCore"]),
        .executable(name: "PhraseMatchApp", targets: ["PhraseMatchApp"]),
    ],
    targets: [
        .target(name: "PhraseMatchCore"),
        .executableTarget(
            name: "PhraseMatchApp",
            dependencies: ["PhraseMatchCore"],
            swiftSettings: swiftUIPluginSearchPath()
        ),
        .testTarget(
            name: "PhraseMatchCoreTests",
            dependencies: ["PhraseMatchCore"],
            swiftSettings: testingPluginSearchPath()
        ),
    ]
)