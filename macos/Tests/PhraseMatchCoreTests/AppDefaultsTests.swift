import PhraseMatchCore
import Testing

/// Smoke test for the stable app defaults used by the app target and the
/// packaged bundle. See `AppDefaults` for the mirrored Info.plist values.
@Suite struct AppDefaultsTests {
    @Test func bundleIdentifierIsStable() {
        #expect(AppDefaults.bundleIdentifier == "dev.phrasematch.PhraseMatch")
    }

    @Test func bundleIdentifierHasReversedDomainShape() {
        let parts = AppDefaults.bundleIdentifier.split(separator: ".")
        #expect(parts.count >= 2)
        #expect(parts.allSatisfy { !$0.isEmpty })
    }

    @Test func displayDefaultsAreStable() {
        #expect(AppDefaults.displayName == "PhraseMatch")
        #expect(AppDefaults.statusItemTitle == "PM")
        #expect(AppDefaults.quitItemTitle == "Quit PhraseMatch")
        #expect(AppDefaults.minimumOSVersion == "14.0")
    }
}