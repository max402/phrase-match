import Foundation
import XCTest

/// The single named offline-UI smoke (GH-73, consumed by #74): the fake phrase
/// streamed through the Debug fixture transport, observed stage by stage, then
/// terminated and relaunched offline over the same storage namespace, where the
/// one device-history row the lookup recorded opens the previous card with the
/// same variants.
///
/// The flow is the ticket's example end to end: submit `делать из мухи слона` —
/// the fake fixture's own phrase, which is also the `generated` fixture's card —
/// observe the progress state, release the preview and observe the provisional
/// content *before* any terminal content exists (AC2), release the terminal
/// frame and observe both expected variants of the completed card, terminate,
/// relaunch with the same namespace and the offline override, and open the
/// single device-history row (AC3).
///
/// The screen's states are driven through the app's own accessibility
/// identifiers — `lookup.input`, `lookup.submit`, `lookup.progress`,
/// `lookup.preview`, `lookup.complete`, the `fixture.releasePreview` /
/// `fixture.releaseTerminal` stage controls, `history.action` and the
/// `history.row.*` rows — and the card's own content is read off the shown
/// text, because the result containers flatten their children's identifiers
/// to their own on the accessibility bridge. All of it runs on the real app
/// process, the real client and the real store behind them.
///
/// `@MainActor` because `XCUIApplication` and its element queries are
/// main-actor-isolated, the same reason `HistoryUITests` carries it.
@MainActor
final class LookupSmokeTests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose — a UI test target
    /// cannot import the app module — so the launch arguments state the backend
    /// the fixture answers instead of inheriting one from the suite.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"
    private static let settingsJSON =
        #"{"baseURL":"http://127.0.0.1:8080","targets":"both"}"#

    /// The fake phrase: the source phrase of `fixtures/fake/make-mountain.json`,
    /// valid input, and the `generated` fixture's own card.
    private static let fakePhrase = "делать из мухи слона"

    /// The two expected variants of the ticket's example, the top-ranked variant
    /// of each target language on the completed card.
    private static let germanVariant = "aus einer Mücke einen Elefanten machen"
    private static let englishVariant = "to make a mountain out of a molehill"

    func testLookupAndOfflineHistory() throws {
        let namespace = "LookupSmokeTests.\(UUID().uuidString)"

        // MARK: The online launch: submit, observe, release, observe.

        let app = launchFixture(offline: false, namespace: namespace)
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the fixture launch must show the lookup screen")

        enter(Self.fakePhrase, in: element(app, "lookup.input"))
        element(app, "lookup.submit").tap()

        // Observe the progress state while the stream is held at its gates.
        XCTAssertTrue(element(app, "lookup.progress").waitForExistence(timeout: 15),
                      "the submitting lookup must show its progress state")

        // Release the preview and observe the provisional content — and, because
        // the terminal gate is still closed, no terminal content at all: the
        // preview is observed *before* the completed card exists (AC2).
        XCTAssertTrue(element(app, "fixture.releasePreview").waitForExistence(timeout: 10),
                      "a fixture launch must offer its stage controls")
        element(app, "fixture.releasePreview").tap()
        XCTAssertTrue(element(app, "lookup.preview").waitForExistence(timeout: 20),
                      "the released preview must show the provisional content")
        XCTAssertFalse(element(app, "lookup.complete").exists,
                       "the terminal frame must stay behind its gate")
        // The provisional content itself: the preview's ranked variant carries
        // the fake fixture's German variant. The content is read off the shown
        // text rather than off `variant.phrase.1`, because the preview card's
        // container flattens its children's accessibility identifiers to its
        // own — the labels are what survive the bridge.
        let previewVariant = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", Self.germanVariant))
        XCTAssertTrue(previewVariant.firstMatch.waitForExistence(timeout: 10),
                      "the provisional card must carry its ranked variant")

        // Release the terminal frame and observe both expected variants.
        element(app, "fixture.releaseTerminal").tap()
        XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 20),
                      "the released terminal frame must complete the lookup")
        // The completed card is the fake fixture's card: its source phrase is
        // on screen (the input field is a text field, not a static text, so the
        // exact match names the card's own source), and both expected variants
        // are readable on it.
        let sourceOnScreen = app.staticTexts.matching(
            NSPredicate(format: "label == %@", Self.fakePhrase))
        XCTAssertTrue(sourceOnScreen.firstMatch.waitForExistence(timeout: 10),
                      "the completed card must show the fake fixture's source phrase")
        reveal(Self.germanVariant, in: app)
        reveal(Self.englishVariant, in: app)
        app.terminate()

        // MARK: The offline relaunch over the same namespace.

        let offline = launchFixture(offline: true, namespace: namespace)
        XCTAssertTrue(wait(for: element(offline, "lookup.input"), timeout: 30),
                      "the offline relaunch must show the lookup screen")

        element(offline, "history.action").tap()

        // The single device-history row the lookup recorded, and nothing else.
        let rows = offline.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'history.row.'"))
        XCTAssertTrue(rows.firstMatch.waitForExistence(timeout: 15),
                      "the offline relaunch must show the recorded device-history row")
        XCTAssertEqual(rows.count, 1,
                       "the smoke recorded exactly one device-history entry, the list holds \(rows.count)")

        // AC3: opening it shows the previous card, from the device's own copy.
        rows.firstMatch.tap()
        XCTAssertTrue(element(offline, "card.detail").waitForExistence(timeout: 15),
                      "selecting the row must open the previous card")
        XCTAssertEqual(cardSource(in: offline), Self.fakePhrase,
                       "the opened card must be the snapshot the lookup saved")
        reveal(Self.germanVariant, in: offline)
        reveal(Self.englishVariant, in: offline)
        offline.terminate()
    }

    // MARK: - Interaction helpers

    /// Launches the app over the Debug fixture transport with this launch's own
    /// storage namespace, and optionally the offline override.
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

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// Waits for one of the card's static texts carrying `phrase`, dragging the
    /// screen's scroll view up when the text sits below the fold — the software
    /// keyboard can cover the lower part of the screen, so the drag starts from a
    /// point above it rather than from the scroll view's middle. SwiftUI renders
    /// a `ScrollView`'s whole content, so the existence check is the assertion;
    /// the dragging only serves the failure message's sake.
    private func reveal(_ phrase: String, in app: XCUIApplication) {
        let predicate = NSPredicate(format: "label CONTAINS %@", phrase)
        let matches = app.staticTexts.matching(predicate)
        if matches.firstMatch.waitForExistence(timeout: 5) { return }
        for _ in 0..<8 {
            let scroll = app.scrollViews.firstMatch
            guard scroll.waitForExistence(timeout: 2) else { break }
            let start = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35))
            let end = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.05))
            start.press(forDuration: 0.1, thenDragTo: end)
            if matches.firstMatch.waitForExistence(timeout: 2) { return }
        }
        XCTAssertTrue(matches.firstMatch.exists,
                      "the card must show \(phrase)")
    }

    /// The source phrase the shared completed-card view is showing, read off the
    /// card view's own element rather than off any list row.
    private func cardSource(in app: XCUIApplication) -> String {
        app.staticTexts.matching(identifier: "card.source").firstMatch.label
    }

    private func wait(for element: XCUIElement, timeout: TimeInterval) -> Bool {
        element.waitForExistence(timeout: timeout)
    }

    /// Replaces a text field's contents, the way `HistoryUITests` does.
    private func enter(_ text: String, in field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        let held = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: held.count) + text)
    }
}