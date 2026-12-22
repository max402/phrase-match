import Foundation

/// Reads the repository's own contract fixtures out of the bundle the unit tests load from.
///
/// The unit-test target carries `contract/fixtures` as a folder reference, so the bytes here are
/// the ones the contract's own tests read and the ones the app's Debug fixture transport copies
/// into its own bundle: when a shared fixture changes, a test that expects the old bytes fails
/// instead of quietly agreeing with a copy somebody made for the app. The bundle is the source
/// because a unit test runs inside the app's sandbox, where the repository is not present.
///
/// Paths are relative to the fixtures root, so the generated lookup stream is
/// `FixtureLoader.data("wire/generated.sse")` and the shared history page is
/// `FixtureLoader.data("wire/history-page.json")`.
enum FixtureLoader {
    /// One fixture's bytes, or a throw naming the fixture the bundle does not carry.
    static func data(_ relativePath: String) throws -> Data {
        try Data(contentsOf: url(relativePath))
    }

    /// Where this bundle keeps one fixture.
    static func url(_ relativePath: String) throws -> URL {
        guard let resources = Bundle(for: FixtureLoaderToken.self).resourceURL else {
            throw Missing(relativePath: relativePath)
        }
        let file = resources.appending(path: "fixtures/\(relativePath)")
        guard FileManager.default.isReadableFile(atPath: file.path) else {
            throw Missing(relativePath: relativePath)
        }
        return file
    }

    /// A fixture the test bundle does not carry.
    struct Missing: Error, CustomStringConvertible {
        let relativePath: String
        var description: String { "the unit-test bundle carries no fixture at \(relativePath)" }
    }
}

/// Resolves the bundle these tests were loaded from, so a fixture lookup here never falls back to
/// the host app's copy of the same names.
private final class FixtureLoaderToken: NSObject {}
