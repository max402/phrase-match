import Foundation
import XCTest

/// The history surface as a user reaches it (GH-121, GH-294), driven through
/// the Debug fixture transport: the real app process, the real coordinator and
/// the real store, with the `generated` fixture's card as the backend's answer.
///
/// The screen shows the device's own list only: there is no scope picker and
/// no Server segment, and no request for the backend's history is ever made,
/// because the iOS app has no sign-in and the server returns history only to a
/// signed-in user. Each test is self-contained with its own storage namespace,
/// so the tests never depend on each other's order:
///
/// - an online launch proves the screen carries no scope element and offers no
///   Server button, that a fresh namespace's device history shows the empty
///   state, and that a recorded submission is shown as a selectable device row
///   whose card opens, while the backend's fixture history rows are never
///   drawn (AC1 and the ticket's examples);
/// - an offline launch relaunches the *same* storage namespace after an online
///   launch recorded one completed lookup and cached its card, so the
///   submission and its card are the device's own saved copy: selecting the
///   entry offline displays the shared completed-card view from that copy,
///   with no editor action because the device cannot reach its backend to save
///   a correction against.
///
/// `@MainActor` because `XCUIApplication` and its element queries are
/// main-actor-isolated, the same reason `BootstrapUITests` carries it.
@MainActor
final class HistoryUITests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose — a UI test
    /// target cannot import the app module — so the launch arguments state the
    /// backend the fixture answers instead of inheriting one from the suite.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"
    private static let settingsJSON =
        #"{"baseURL":"http://127.0.0.1:8080","targets":"both"}"#

    /// The phrase the ticket's example flow looks up: valid input, and the
    /// `generated` fixture's own card, so the completed lookup records a device
    /// history entry whose card the offline relaunch can open from its store.
    private static let examplePhrase = "делать из мухи слона"

    /// The newer id `wire/history-page.json` carries: a row that only the
    /// backend's history page ever named, so its absence proves no server
    /// history is on screen.
    private static let newerRowID = "9007199254740997"

    // MARK: - AC1: the device list is all there is

    /// The history screen opens on the device's own collection and carries no
    /// scope picker and no Server segment: a fresh namespace shows the empty
    /// state, and after one completed lookup the submission is a selectable
    /// device row whose card opens — while the backend's fixture history rows
    /// are never drawn, because nothing asks for them (AC1, and the ticket's
    /// examples).
    func testHistoryShowsOnlyTheDeviceList() {
        let app = launchFixture(offline: false, namespace: Self.uniqueNamespace())
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the fixture launch must show the lookup screen")

        // The ticket's example: no device submissions yet, so the device's own
        // list says so.
        element(app, "history.action").tap()
        XCTAssertTrue(element(app, "history.cached").waitForExistence(timeout: 15),
                      "the history action must open the history screen on the device's own list")
        XCTAssertTrue(element(app, "history.empty").waitForExistence(timeout: 10),
                      "a fresh namespace's device history must show the empty state")

        // AC1: no scope picker element and no Server button — the segments the
        // picker carried are gone with it.
        XCTAssertFalse(element(app, "history.scope").exists,
                       "the history screen must not carry a scope picker")
        XCTAssertFalse(app.buttons["Server"].exists,
                       "the history screen must not offer the server scope")
        XCTAssertFalse(app.buttons["On this device"].exists,
                       "the scope picker's device segment must be gone with it")

        goBack(from: app)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 10),
                      "going back from the history screen must return to the lookup")

        // One completed lookup records the device's submission and caches the
        // card its row names.
        enter(Self.examplePhrase, in: element(app, "lookup.input"))
        element(app, "lookup.submit").tap()
        element(app, "fixture.releasePreview").tap()
        element(app, "fixture.releaseTerminal").tap()
        XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 20),
                      "the lookup must complete")

        // Reopening the history shows the device's submission as its row: the
        // device's own caption is on screen, no scope element or Server button
        // has appeared, and no backend history row is drawn. The row is
        // queried inside the list, not off the app: the lookup screen still
        // underneath shows the same phrase on the completed card.
        element(app, "history.action").tap()
        XCTAssertTrue(element(app, "history.cached").waitForExistence(timeout: 15),
                      "the history action must open the history screen on the device's own list")
        let deviceRow = app.scrollViews["history.list"]
            .staticTexts[Self.examplePhrase].firstMatch
        XCTAssertTrue(deviceRow.waitForExistence(timeout: 10),
                      "the recorded submission must be in the device's history")
        XCTAssertFalse(element(app, "history.scope").exists,
                       "the history screen must not carry a scope picker")
        XCTAssertFalse(app.buttons["Server"].exists,
                       "the history screen must not offer the server scope")
        XCTAssertFalse(element(app, "history.row.\(Self.newerRowID)").exists,
                       "the backend's history rows must never be drawn")

        // The device row is selectable: it opens the card its lookup saved.
        deviceRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "selecting the device row must open the card detail")
        XCTAssertEqual(cardSource(in: app), Self.examplePhrase,
                       "the opened card must be the card the lookup saved")
        app.terminate()
    }

    // MARK: - The offline relaunch over the same storage namespace

    /// An online launch first records one completed lookup and caches its card;
    /// an offline relaunch of the *same* namespace then proves the device's own
    /// list still shows the submission, and selecting it offline displays the
    /// shared completed-card view from the device's saved copy with no editor
    /// action, because the device cannot reach its backend to verify one.
    func testOfflineSelectionShowsTheCachedCard() {
        let namespace = Self.uniqueNamespace()
        seedCompletedLookup(over: namespace)

        let app = launchFixture(offline: true, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the offline relaunch must show the lookup screen")

        element(app, "history.action").tap()
        XCTAssertTrue(element(app, "history.cached").waitForExistence(timeout: 15),
                      "the history action must open the history screen on the device's own list")
        XCTAssertFalse(element(app, "history.scope").exists,
                       "the history screen must not carry a scope picker")
        XCTAssertFalse(app.buttons["Server"].exists,
                       "the history screen must not offer the server scope")

        // The device's list holds the submission the online launch recorded,
        // and selecting it offline displays the shared completed-card view —
        // the card its lookup saved — with no editor action. The row is
        // queried inside the list, so the match is the history row itself.
        let deviceRow = app.scrollViews["history.list"]
            .staticTexts[Self.examplePhrase].firstMatch
        XCTAssertTrue(deviceRow.waitForExistence(timeout: 10),
                      "the recorded submission must be in the device's history")
        deviceRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "an offline selection must open the cached card")
        XCTAssertEqual(cardSource(in: app), Self.examplePhrase,
                       "the offline card must be the snapshot the lookup saved")
        XCTAssertFalse(element(app, "card.edit").exists,
                       "an offline cached selection must offer no editor action")
        app.terminate()
    }

    // MARK: - The seeded launch

    /// One online launch over `namespace`, which completes a lookup of the
    /// example phrase and leaves behind exactly what the offline relaunch
    /// reads: the device history entry *and* the card its row names, cached.
    private func seedCompletedLookup(over namespace: String) {
        let app = launchFixture(offline: false, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the seeding launch must show the lookup screen")

        enter(Self.examplePhrase, in: element(app, "lookup.input"))
        element(app, "lookup.submit").tap()
        element(app, "fixture.releasePreview").tap()
        element(app, "fixture.releaseTerminal").tap()
        XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 20),
                      "the seeded lookup must complete")
        app.terminate()
    }

    // MARK: - Interaction helpers

    /// Launches the app over the Debug fixture transport with this launch's
    /// own storage namespace, and optionally the offline scenario.
    private func launchFixture(offline: Bool, namespace: String) -> XCUIApplication {
        let app = XCUIApplication()
        if app.state != .notRunning {
            app.terminate()
        }
        var arguments = ["-\(Self.settingsKey)", Self.settingsJSON,
                         "-PMUITest", "YES",
                         "-PMFixture", "generated",
                         "-PMStorageNamespace", namespace]
        if offline {
            arguments += ["-PMOffline", "YES"]
        }
        app.launchArguments = arguments
        app.launch()
        return app
    }

    /// A storage namespace no earlier run of these tests used, so every test
    /// starts from an empty database and settings suite.
    private static func uniqueNamespace() -> String {
        "HistoryUITests.\(UUID().uuidString)"
    }

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// Leaves the pushed history route through its own back control: the
    /// history screen carries no toolbar of its own, so the navigation bar's
    /// one button is the back button the route is left with.
    private func goBack(from app: XCUIApplication) {
        let back = app.navigationBars.buttons.firstMatch
        XCTAssertTrue(back.waitForExistence(timeout: 10),
                      "the pushed route must carry a back control")
        back.tap()
    }

    /// The source phrase the shared completed-card view is showing, read off
    /// the card view's own element rather than off any list row. A static
    /// text carries its content as its label.
    private func cardSource(in app: XCUIApplication) -> String {
        app.staticTexts.matching(identifier: "card.source").firstMatch.label
    }

    private func wait(for element: XCUIElement, timeout: TimeInterval = 10) -> Bool {
        element.waitForExistence(timeout: timeout)
    }

    /// Replaces a text field's contents, the way `BootstrapUITests` does.
    private func enter(_ text: String, in field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        let held = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: held.count) + text)
    }
}