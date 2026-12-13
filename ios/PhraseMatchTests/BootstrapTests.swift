import Foundation
import PhraseMatchCore
import Testing

/// Bootstrap checks for the iOS target, in swift-testing like the macOS test
/// targets: the shared wire encoder produces the contract's request body when
/// called from iOS, and the repository's own fixtures reach the test bundle.
@Suite("Bootstrap")
struct BootstrapTests {
    /// The exact body `POST /lookups` must carry. `PhraseMatchCore` is the same
    /// product the macOS client links, so this pins the iOS request shape
    /// against the contract instead of against an iOS copy of it.
    @Test("LookupRequest encodes the contract request body")
    func lookupRequestEncodesContractRequestBody() throws {
        let data = try WireCoding.makeEncoder().encode(LookupRequest(phrase: "делать из мухи слона"))
        let object = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])

        #expect(Set(object.keys) == ["phrase", "sourceLanguage", "targetLanguages"])
        #expect(object["phrase"] as? String == "делать из мухи слона")
        #expect(object["sourceLanguage"] as? String == "ru")
        #expect(object["targetLanguages"] as? [String] == ["de", "en"])
    }

    /// The unit-test bundle carries `contract/fixtures` as a folder reference,
    /// so later tickets decode the original wire and seed fixtures out of the
    /// bundle instead of copying them into `ios/`.
    @Test("Repository fixtures are readable from the unit-test bundle")
    func repositoryFixturesShipWithTheUnitTestBundle() throws {
        let resources = try #require(Bundle(for: FixturesToken.self).resourceURL)
        for relative in ["fixtures/wire/generated.sse", "fixtures/seed/tighten-screws.json"] {
            let fixture = resources.appending(path: relative)
            #expect(FileManager.default.fileExists(atPath: fixture.path), "missing fixture \(relative)")
        }
    }
}

/// Resolves the bundle the runner loads these tests from, so the fixture lookup
/// above never falls back to the host app's bundle.
private final class FixturesToken: NSObject {}
