import Foundation
import PhraseMatchCore
import Testing

/// Smoke test for the stable app defaults used by the app target and the
/// packaged bundle. See `AppDefaults` for the mirrored Info.plist values.
@Suite struct AppDefaultsTests {
    @Test func bundleIdentifierIsStable() {
        #expect(AppDefaults.bundleIdentifier == "dev.phrasematch.PhraseMatch")
    }

    /// The bundled `Info.plist` must mirror the Core defaults; a mismatch
    /// means one side was changed without the other.
    @Test func infoPlistMatchesCoreDefaults() throws {
        // #filePath is <macos>/Tests/PhraseMatchCoreTests/AppDefaultsTests.swift;
        // strip the file, test directory, and Tests directory to reach macos/.
        var macosDir = (#filePath as NSString).deletingLastPathComponent
        macosDir = (macosDir as NSString).deletingLastPathComponent
        macosDir = (macosDir as NSString).deletingLastPathComponent
        let infoPlistURL = URL(fileURLWithPath: macosDir)
            .appendingPathComponent("Info.plist")
        let data = try Data(contentsOf: infoPlistURL)
        let plist = try PropertyListSerialization.propertyList(from: data, format: nil)
        let values = try #require(plist as? [String: Any])
        #expect(values["CFBundleIdentifier"] as? String == AppDefaults.bundleIdentifier)
        #expect(values["LSMinimumSystemVersion"] as? String == AppDefaults.minimumOSVersion)
    }

    @Test func displayDefaultsAreStable() {
        #expect(AppDefaults.displayName == "PhraseMatch")
        #expect(AppDefaults.statusItemTitle == "PM")
        #expect(AppDefaults.quitItemTitle == "Quit PhraseMatch")
        #expect(AppDefaults.minimumOSVersion == "14.0")
    }
}