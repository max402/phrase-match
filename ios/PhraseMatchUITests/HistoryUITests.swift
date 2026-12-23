import Foundation
import XCTest

/// The history surface as a user reaches it (GH-121), driven through the Debug
/// fixture transport: the real app process, the real coordinator and the real
/// store, with `wire/history-page.json` and the `generated` fixture's card as
/// the backend's answers.
///
/// Each test is self-contained with its own storage namespace, so the tests
/// never depend on each other's order:
///
/// - an online launch proves the device is the default visible scope (AC1),
///   that both original spellings of the history fixture are visible as two
///   selectable rows pointing at one card UUID (AC2 and the ticket's example),
///   and that a selection made while the device can reach its backend opens
///   the shared completed-card view with its editor action;
/// - an offline launch relaunches the *same* storage namespace after an online
///   launch recorded one completed lookup and cached the backend's history
///   page, so its device history and its cached server rows are the device's
///   own saved copy: selecting an entry offline displays the shared
///   completed-card view from that copy, with no editor action because the
///   device cannot reach its backend to save a correction against (AC3);
/// - an offline launch over a namespace that never looked anything up — its
///   server rows are cached but none of their cards is — proves the server
///   scope's list failure and a card-selection failure are independent UI
///   states: separate elements, each with its own message and Retry, and each
///   surviving the other (AC4).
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

    /// The two history ids and the two spellings `wire/history-page.json`
    /// carries: one card UUID behind two original spellings.
    private static let newerRowID = "9007199254740997"
    private static let olderRowID = "9007199254740993"
    private static let lowerCaseSpelling = "делать из мухи слона"
    private static let capitalisedSpelling = "Делать из мухи слона"

    /// The offline failure the shared client types for a request the device
    /// could not put on the wire — the message the list's failure state carries
    /// in an offline launch. The wording is the catalog's `lookup.offline` key
    /// (GH-71), whose English value the screen shows.
    private static let offlineMessage = "No network connection"

    /// The failure of a selection whose card this device has never saved: the
    /// row is here and its card is not, which is what a namespace with no
    /// completed lookup leaves behind.
    private static let notCachedMessage =
        "This card is not saved on this device. Reconnect, then try again."

    // MARK: - AC1, AC2 and the two-rows-one-UUID example, online

    /// The history screen opens on the device's own collection (AC1), the
    /// backend's history fixture shows both of its original spellings as two
    /// selectable rows (AC2), and — because the two rows name one card UUID —
    /// either row opens the same card, fetched from the backend, with its
    /// editor action offered.
    func testDeviceIsTheDefaultScopeAndBothFixtureSpellingsSelectOneCard() {
        let app = launchFixture(offline: false, namespace: Self.uniqueNamespace())
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the fixture launch must show the lookup screen")

        element(app, "history.action").tap()
        let scopePicker = segmentedScopePicker(in: app)
        XCTAssertTrue(scopePicker.waitForExistence(timeout: 15),
                      "the history action must open the history screen")
        XCTAssertTrue(scopePicker.buttons["On this device"].exists,
                      "the history screen must offer the device scope")
        XCTAssertTrue(scopePicker.buttons["Server"].exists,
                      "the history screen must offer the server scope")

        // AC1: the device is the scope the screen opens on. Its own caption is
        // on screen, its list is the empty device list this namespace has, and
        // none of the backend's rows has been drawn.
        XCTAssertTrue(element(app, "history.cached").exists,
                      "the device scope must say its rows are saved on this device")
        XCTAssertTrue(element(app, "history.empty").waitForExistence(timeout: 10),
                      "a fresh namespace's device history must show the empty state")
        XCTAssertFalse(app.staticTexts[Self.capitalisedSpelling].exists,
                      "the default scope must not be the server's history")

        // Switch to the backend's history: the fixture's page merges and its
        // two rows appear, newest first, each with its original spelling and
        // its lookup time (AC2).
        scopePicker.buttons["Server"].tap()
        let newerRow = element(app, "history.row.\(Self.newerRowID)")
        let olderRow = element(app, "history.row.\(Self.olderRowID)")
        XCTAssertTrue(newerRow.waitForExistence(timeout: 15),
                      "the server history must show the fixture's newest row")
        XCTAssertTrue(olderRow.waitForExistence(timeout: 10),
                      "the server history must show the fixture's older row")
        let list = app.scrollViews["history.list"]
        XCTAssertTrue(list.exists, "the history list must be scrollable")
        XCTAssertTrue(list.descendants(matching: .any)
            .matching(identifier: "history.row.\(Self.olderRowID)").firstMatch.exists,
            "the rows must be inside the scrollable list")
        XCTAssertTrue(app.staticTexts[Self.lowerCaseSpelling].firstMatch.waitForExistence(timeout: 5),
                      "the server history must show the original lower-case spelling")
        XCTAssertTrue(app.staticTexts[Self.capitalisedSpelling].firstMatch.waitForExistence(timeout: 5),
                      "the server history must show the original capitalised spelling")
        XCTAssertTrue(element(app, "history.row.time.\(Self.newerRowID)").exists,
                      "a history row must show its lookup time")
        XCTAssertTrue(element(app, "history.row.time.\(Self.olderRowID)").exists,
                      "a history row must show its lookup time")

        // The ticket's example: two spellings pointing to one UUID are two
        // selectable rows, and selecting either one opens that one card,
        // fetched from the backend — the shared completed-card view — with the
        // editor action offered while the device is online.
        newerRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "selecting a server row must open the card detail")
        XCTAssertEqual(cardSource(in: app), Self.lowerCaseSpelling,
                       "the opened card must be the fixture's card")
        XCTAssertTrue(element(app, "card.edit").exists,
                      "an online selection of a complete card must offer its editor action")

        goBack(from: app)
        XCTAssertTrue(newerRow.waitForExistence(timeout: 10),
                      "going back from the card must return to the history list")

        olderRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "the second row must be selectable too")
        XCTAssertEqual(cardSource(in: app), Self.lowerCaseSpelling,
                       "both rows name one card UUID, so both must open the same card")
        XCTAssertTrue(element(app, "card.edit").exists,
                      "the second row's selection must offer the editor action too")
        app.terminate()
    }

    // MARK: - AC3, offline over the same storage namespace

    /// An online launch first records one completed lookup and caches the
    /// backend's history page; an offline relaunch of the *same* namespace then
    /// proves an offline selection displays the shared completed-card view from
    /// the device's saved copy with no editor action, in the device scope and
    /// in the server scope alike (AC3).
    func testOfflineSelectionShowsTheCachedCardInBothScopes() {
        let namespace = Self.uniqueNamespace()
        seedSavedHistory(over: namespace, withLookup: true)

        let app = launchFixture(offline: true, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the offline relaunch must show the lookup screen")

        element(app, "history.action").tap()
        let scopePicker = segmentedScopePicker(in: app)
        XCTAssertTrue(scopePicker.waitForExistence(timeout: 15),
                      "the history action must open the history screen")

        // AC3: the device scope holds the submission the online launch
        // recorded, and selecting it offline displays the shared
        // completed-card view — the card its lookup saved — with no editor
        // action, because the device cannot reach its backend to verify one.
        let deviceRow = app.staticTexts[Self.examplePhrase].firstMatch
        XCTAssertTrue(deviceRow.waitForExistence(timeout: 10),
                      "the recorded submission must be in the device's history")
        deviceRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "an offline selection must open the cached card")
        XCTAssertEqual(cardSource(in: app), Self.examplePhrase,
                       "the offline card must be the snapshot the lookup saved")
        XCTAssertFalse(element(app, "card.edit").exists,
                       "an offline cached selection must offer no editor action")

        goBack(from: app)
        XCTAssertTrue(scopePicker.buttons["Server"].exists,
                      "going back must return to the history list")

        // AC3 in the server scope: the cached rows are on screen beside the
        // list's own offline failure, and selecting one of them opens the card
        // the device saved for it — the shared completed-card view, with no
        // editor action, because the device cannot reach its backend.
        scopePicker.buttons["Server"].tap()
        let listFailure = element(app, "history.list.failure")
        XCTAssertTrue(listFailure.waitForExistence(timeout: 15),
                      "an offline server refresh must show the list's failure")
        XCTAssertEqual(listFailure.label, Self.offlineMessage,
                       "the list failure must say the device is offline")
        XCTAssertTrue(element(app, "history.list.retry").exists,
                      "a retryable list failure must offer its own Retry")
        XCTAssertTrue(element(app, "history.cached").exists,
                      "the offline server list must say its rows are the saved copy")
        let serverRow = app.staticTexts[Self.capitalisedSpelling].firstMatch
        XCTAssertTrue(serverRow.waitForExistence(timeout: 10),
                      "the cached server rows must stay visible beside the failure")

        serverRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "an offline selection of a cached server row must open the cached card")
        XCTAssertEqual(cardSource(in: app), Self.examplePhrase,
                       "the offline server card must be the snapshot the lookup saved")
        XCTAssertFalse(element(app, "card.edit").exists,
                       "an offline cached selection must offer no editor action")
        app.terminate()
    }

    // MARK: - AC4, a list failure and a card failure kept apart

    /// A namespace whose device never made a lookup, relaunched offline: the
    /// backend's history page is cached as rows while none of their cards is, so
    /// the server scope's list fails and a card selection fails in its own state
    /// — a message and a Retry of its own — and leaving the card's route lands
    /// on the list's failure exactly where it was. Neither failure replaces or
    /// clears the other (AC4).
    func testAListFailureAndACardFailureHaveIndependentStates() {
        let namespace = Self.uniqueNamespace()
        seedSavedHistory(over: namespace, withLookup: false)

        let app = launchFixture(offline: true, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the offline relaunch must show the lookup screen")

        element(app, "history.action").tap()
        let scopePicker = segmentedScopePicker(in: app)
        XCTAssertTrue(scopePicker.waitForExistence(timeout: 15),
                      "the history action must open the history screen")

        scopePicker.buttons["Server"].tap()
        let listFailure = element(app, "history.list.failure")
        XCTAssertTrue(listFailure.waitForExistence(timeout: 15),
                      "an offline server refresh must show the list's failure")
        XCTAssertEqual(listFailure.label, Self.offlineMessage,
                       "the list failure must say the device is offline")
        XCTAssertTrue(element(app, "history.list.retry").exists,
                      "a retryable list failure must offer its own Retry")
        XCTAssertFalse(element(app, "history.card.failure").exists,
                       "a list failure alone must not show a card-selection failure")

        // A row whose card this device has never saved fails in the selection's
        // own state, on the card's own route, saying why there is no card.
        app.staticTexts[Self.capitalisedSpelling].firstMatch.tap()
        let cardFailure = element(app, "history.card.failure")
        XCTAssertTrue(cardFailure.waitForExistence(timeout: 15),
                      "an offline selection of an unsaved card must fail in the card's own state")
        XCTAssertEqual(cardFailure.label, Self.notCachedMessage,
                       "the card failure must say the card is not saved on this device")
        XCTAssertTrue(element(app, "history.card.retry").exists,
                      "a retryable card failure must offer its own Retry")
        XCTAssertFalse(listFailure.exists,
                       "the card's failure state is the card's own, not the list's")

        goBack(from: app)
        XCTAssertTrue(listFailure.waitForExistence(timeout: 10),
                      "the card failure must not have replaced the list's failure")
        XCTAssertTrue(element(app, "history.list.retry").exists,
                      "the list's own Retry must survive the card's failure")
        XCTAssertTrue(app.staticTexts[Self.capitalisedSpelling].firstMatch.exists,
                      "the list's rows must survive the card's failure")
        app.terminate()
    }

    // MARK: - The seeded launch

    /// One online launch over `namespace`, which merges the fixture's history
    /// page into the device's store and leaves behind exactly what the offline
    /// relaunch reads.
    ///
    /// - Parameter withLookup: whether the launch first makes a completed lookup
    ///   of the example phrase — which records the device history entry *and*
    ///   caches the card its row names, so an offline relaunch of this namespace
    ///   can open that card. A namespace seeded without one holds the server
    ///   rows alone: their cards are not saved, which is the starting point the
    ///   two-independent-failures test needs.
    private func seedSavedHistory(over namespace: String, withLookup: Bool) {
        let app = launchFixture(offline: false, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the seeding launch must show the lookup screen")

        if withLookup {
            enter(Self.examplePhrase, in: element(app, "lookup.input"))
            element(app, "lookup.submit").tap()
            element(app, "fixture.releasePreview").tap()
            element(app, "fixture.releaseTerminal").tap()
            XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 20),
                          "the seeded lookup must complete")
        }

        element(app, "history.action").tap()
        let scopePicker = segmentedScopePicker(in: app)
        XCTAssertTrue(scopePicker.waitForExistence(timeout: 15),
                      "the seeding launch must open the history screen")
        scopePicker.buttons["Server"].tap()
        XCTAssertTrue(element(app, "history.row.\(Self.newerRowID)").waitForExistence(timeout: 15),
                      "the seeding launch must cache the fixture's history page")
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

    private func segmentedScopePicker(in app: XCUIApplication) -> XCUIElement {
        app.segmentedControls.matching(identifier: "history.scope").firstMatch
    }

    /// Leaves the card detail route through its own back control: the card
    /// screen carries no toolbar of its own, so the navigation bar's one
    /// button is the back button the route is left with.
    private func goBack(from app: XCUIApplication) {
        let back = app.navigationBars.buttons.firstMatch
        XCTAssertTrue(back.waitForExistence(timeout: 10),
                      "the card detail route must carry a back control")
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