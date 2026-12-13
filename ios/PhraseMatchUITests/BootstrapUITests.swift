import XCTest

/// Launch smoke test: proves the committed app installs and launches on the
/// simulator and exposes the placeholder input the later lookup tickets drive.
///
/// `@MainActor` because `XCUIApplication` and its element queries are
/// main-actor-isolated, and Swift 6 rejects the unsynchronized access otherwise.
@MainActor
final class BootstrapUITests: XCTestCase {
    func testLaunchExposesLookupInput() {
        let app = XCUIApplication()
        app.launch()

        // Identifier lookup, not positional or type-based: the element is
        // SwiftUI-rendered, so its element type may change while the
        // `lookup.input` identifier must not.
        let input = app.descendants(matching: .any).matching(identifier: "lookup.input").firstMatch
        XCTAssertTrue(
            input.waitForExistence(timeout: 30),
            "the launched app must expose an element identified by lookup.input"
        )
    }
}
