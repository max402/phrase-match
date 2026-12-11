// swift-tools-version:6.0
import Foundation
import PackageDescription

// Tools version 6.0 puts every target in Swift 6 language mode by default.

// Workaround for a Swift Build flake with Command Line Tools: the build
// engine intermittently omits `-plugin-path` for the toolchain's swift-testing
// macro plugin (nested under `usr/lib/swift/host/plugins/testing`), so
// `swift test` fails with "plugin for module 'TestingMacros' not found".
// Pass the plugin path for the active toolchain explicitly instead.
func testingPluginSearchPath() -> [SwiftSetting] {
    let candidates: [String]
    if let developerDir = ProcessInfo.processInfo.environment["DEVELOPER_DIR"], !developerDir.isEmpty {
        candidates = [
            developerDir + "/usr/lib/swift/host/plugins/testing",
            developerDir + "/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/host/plugins/testing",
            "/Library/Developer/CommandLineTools/usr/lib/swift/host/plugins/testing",
            "/Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/host/plugins/testing",
        ]
    } else {
        candidates = [
            "/Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/host/plugins/testing",
            "/Library/Developer/CommandLineTools/usr/lib/swift/host/plugins/testing",
        ]
    }
    for path in candidates where FileManager.default.fileExists(atPath: path + "/libTestingMacros.dylib") {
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
            dependencies: ["PhraseMatchCore"]
        ),
        .testTarget(
            name: "PhraseMatchCoreTests",
            dependencies: ["PhraseMatchCore"],
            swiftSettings: testingPluginSearchPath()
        ),
    ]
)