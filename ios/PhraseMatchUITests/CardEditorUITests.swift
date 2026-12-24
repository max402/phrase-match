import Foundation
import XCTest

/// The card editor as a writer reaches it (GH-122), driven through the Debug
/// fixture transport: the real app process, the real coordinator, the real
/// client, and the fixture transport that models the card's GET and its
/// conditional PUT.
///
/// One launch walks the whole editor journey the ticket's acceptance criteria
/// name, because every step depends on the one before it:
///
/// - a completed lookup's Edit action opens the editor (AC1, lookup side),
///   and the form shows both target sections and every approved editable
///   field, prefilled with the stored card (AC2 and the ticket's example);
/// - an out-of-band change — the `fixture.changeCard` control moves the
///   served card behind the open editor, with one more English variant than
///   the draft holds — makes the next save genuinely stale, so the 412 path
///   runs for real and the conflict comparison appears: the visible draft is
///   preserved field for field, and Save is blocked by the structure change
///   (AC3);
/// - closing the dirty editor asks the one question it must — keep editing or
///   discard — and only an explicit discard closes it (AC4);
/// - the history surface's own Edit action opens the editor for the selected
///   card (AC1, history side), and a clean editor closes directly, with no
///   discard decision to make.
///
/// `@MainActor` because `XCUIApplication` and its element queries are
/// main-actor-isolated, the same reason `HistoryUITests` carries it.
@MainActor
final class CardEditorUITests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose — a UI test
    /// target cannot import the app module — so the launch arguments state the
    /// backend the fixture answers instead of inheriting one from the suite.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"
    private static let settingsJSON =
        #"{"baseURL":"http://127.0.0.1:8080","targets":"both"}"#

    /// The phrase the ticket's example flow looks up: valid input, and the
    /// `generated` fixture's own card.
    private static let examplePhrase = "делать из мухи слона"

    /// The stored meaning the `generated` fixture's card carries — the value
    /// the editor's meaning field is prefilled with, and the value the
    /// conflict comparison's persisted section shows.
    private static let storedMeaning =
        "To blow up a trivial matter into a big issue: "
        + "treating a small problem as if it were huge."

    /// The writer's deliberate correction: distinct from every stored value,
    /// so "retained after the conflict" can only mean the draft survived.
    private static let editedMeaning = "My deliberate correction, typed in the editor."

    // MARK: - The whole journey

    func testEditorOpensFromBothEntryPointsAndConflictKeepsTheDraft() {
        let app = launchFixture(namespace: Self.uniqueNamespace())
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "the fixture launch must show the lookup screen")

        // A completed lookup of the example phrase: the ticket's entry point.
        enter(Self.examplePhrase, in: element(app, "lookup.input"))
        element(app, "lookup.submit").tap()
        element(app, "fixture.releasePreview").tap()
        element(app, "fixture.releaseTerminal").tap()
        XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 20),
                      "the lookup must complete")

        // AC1 (lookup side): the completed card's Edit action opens the
        // editor for that card. The editor's open fetch is the fixture's own
        // card route, so the form arrives prefilled with the stored card.
        element(app, "card.edit").tap()
        let meaning = element(app, "editor.meaning")
        XCTAssertTrue(meaning.waitForExistence(timeout: 20),
                      "the lookup's Edit action must open the card editor")
        XCTAssertEqual(meaning.value as? String ?? "", Self.storedMeaning,
                       "the editor must prefill the meaning from the stored card")
        XCTAssertEqual(meaning.label, "Meaning",
                       "a prefilled field must still be named for VoiceOver")

        // AC2 and the ticket's example: both target sections are present —
        // German and English fields side by side — and every approved
        // editable field of the form exists: the source (read-only), the
        // meaning, the variants' phrase/register/closeness/example, the
        // warning's phrase/note, both usage notes, and the origin status
        // and note.
        XCTAssertTrue(element(app, "editor.source").exists,
                      "the editor must show the card's source")
        XCTAssertTrue(element(app, "editor.variant.de.1.phrase").exists,
                      "the German variant fields must be present")
        XCTAssertTrue(element(app, "editor.variant.de.1.register").exists,
                      "the German variant register must be present")
        XCTAssertTrue(element(app, "editor.variant.en.1.phrase").exists,
                      "the English variant fields must be present too — both targets, regardless")
        XCTAssertTrue(element(app, "editor.variant.en.3.example").exists,
                      "every existing variant's example must be editable")
        XCTAssertTrue(element(app, "editor.warning.de.1.phrase").exists,
                      "the German warning's phrase must be editable")
        XCTAssertTrue(element(app, "editor.warning.de.1.note").exists,
                      "the German warning's note must be editable")
        XCTAssertTrue(element(app, "editor.usage.1").exists,
                      "the first usage note must be editable")
        XCTAssertTrue(element(app, "editor.usage.2").exists,
                      "the second usage note must be editable")
        XCTAssertTrue(element(app, "editor.originStatus").exists,
                      "the origin status must be editable")
        XCTAssertTrue(element(app, "editor.originNote").exists,
                      "the origin note must be editable")

        // The writer's deliberate correction, typed into the meaning field.
        replace(Self.editedMeaning, in: meaning, in: app)
        XCTAssertEqual(meaning.value as? String ?? "", Self.editedMeaning,
                       "the edited meaning must be in the draft")

        // The out-of-band change: the served card moves ahead — a newer
        // revision with one more English variant — behind the open editor,
        // so the next save is genuinely stale. The stage controls under the
        // sheet are hidden while it is up, so this is the one control of its
        // name on screen — the sheet's own copy.
        let changeCard = element(app, "fixture.changeCard")
        XCTAssertTrue(changeCard.waitForExistence(timeout: 5),
                      "the editor sheet must carry the fixture stage controls")
        changeCard.tap()

        // AC3: the save conflicts for real (412, the client's one automatic
        // re-read), and the conflict comparison appears in two distinct
        // sections. The visible draft is preserved: the edited meaning is
        // still in the form and in the draft section of the comparison, and
        // the persisted section shows the re-read card — the original stored
        // meaning at the newer revision.
        // Dismiss the keyboard the edit left up, so the save control — below
        // it — is the tap's target and not a keyboard key.
        app.staticTexts["Correct card"].firstMatch.tap()

        element(app, "editor.save").tap()
        let review = element(app, "editor.conflictReview")
        let savedBanner = element(app, "editor.saved")
        let reviewAppeared = review.waitForExistence(timeout: 20)
        var diagnostic = ""
        if !reviewAppeared {
            for identifier in ["editor.saved", "editor.saveFailure", "editor.validation",
                               "editor.conflictBanner", "editor.reloadedBanner",
                               "editor.openFailure"] {
                let found = element(app, identifier)
                if found.exists {
                    diagnostic += " \(identifier)[\(found.label)]"
                }
            }
        }
        XCTAssertTrue(reviewAppeared,
                      "the stale save must surface the conflict comparison"
                          + (savedBanner.exists
                              ? " — the save succeeded instead, so the out-of-band "
                                  + "change did not take"
                              : diagnostic.isEmpty
                                  ? "" : " — on screen instead:\(diagnostic)"))
        XCTAssertEqual(element(app, "editor.meaning").value as? String ?? "",
                       Self.editedMeaning,
                       "the conflict must preserve the visible draft")
        XCTAssertTrue(element(app, "editor.review.draft").exists,
                      "the comparison must show the draft section")
        XCTAssertTrue(element(app, "editor.review.persisted").exists,
                      "the comparison must show the persisted section")
        XCTAssertEqual(element(app, "review.draft.meaning").label,
                       "Meaning: \(Self.editedMeaning)",
                       "the draft section must carry the writer's edit")
        XCTAssertEqual(element(app, "review.persisted.meaning").label,
                       "Meaning: \(Self.storedMeaning)",
                       "the persisted section must carry the re-read card")
        XCTAssertTrue(element(app, "editor.conflictBanner").exists,
                      "the conflict must say the card changed")

        // Save blocked after the structure change: the re-read card holds one
        // more English variant than the draft, so the coordinator's structure
        // guard disables Save and says why.
        XCTAssertFalse(element(app, "editor.save").isEnabled,
                       "a changed structure must block the resubmission")
        XCTAssertTrue(element(app, "editor.structureNote").exists,
                      "the comparison must explain why Save is blocked")

        // AC4: closing the dirty editor requires an explicit discard decision.
        // The first close asks; "Keep editing" returns to the form with the
        // edit intact; the second close's "Discard edits" closes it.
        element(app, "editor.close").tap()
        let alert = app.alerts.firstMatch
        XCTAssertTrue(alert.waitForExistence(timeout: 10),
                      "closing a dirty editor must ask what to do with the edits")
        alert.buttons["Keep editing"].tap()
        XCTAssertTrue(element(app, "editor.meaning").waitForExistence(timeout: 10),
                      "keeping editing must return to the form")
        XCTAssertEqual(element(app, "editor.meaning").value as? String ?? "",
                       Self.editedMeaning,
                       "keeping editing must keep the edit")

        element(app, "editor.close").tap()
        XCTAssertTrue(app.alerts.firstMatch.waitForExistence(timeout: 10),
                      "the dirty editor must ask again")
        app.alerts.firstMatch.buttons["Discard edits"].tap()
        XCTAssertTrue(element(app, "lookup.complete").waitForExistence(timeout: 10),
                      "discarding must close the editor back to the lookup screen")

        // AC1 (history side): the history surface's own Edit action opens the
        // editor for the selected card. The completed lookup recorded the
        // device-history entry, and the screen opens on the device's own list
        // (GH-294), so the device list's row opens that card directly.
        element(app, "history.action").tap()
        XCTAssertTrue(element(app, "history.cached").waitForExistence(timeout: 15),
                      "the history action must open the history screen on the device's own list")
        // The row is queried inside the list, not off the app: the lookup
        // screen still underneath shows the same phrase on the completed card.
        let deviceRow = app.scrollViews["history.list"]
            .staticTexts[Self.examplePhrase].firstMatch
        XCTAssertTrue(deviceRow.waitForExistence(timeout: 10),
                      "the completed lookup must have recorded a device-history entry")
        deviceRow.tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 15),
                      "selecting the history row must open the card detail")
        element(app, "card.edit").tap()
        XCTAssertTrue(element(app, "editor.meaning").waitForExistence(timeout: 20),
                      "the history's Edit action must open the card editor")

        // A clean editor closes directly: no discard decision, and the card
        // detail it came from is still underneath.
        element(app, "editor.close").tap()
        XCTAssertTrue(element(app, "card.detail").waitForExistence(timeout: 10),
                      "closing a clean editor must return to the card detail")
        XCTAssertFalse(app.alerts.firstMatch.exists,
                       "a clean editor must not ask about discarding")
        app.terminate()
    }

    // MARK: - Interaction helpers

    /// Launches the app over the Debug fixture transport with this launch's
    /// own storage namespace.
    private func launchFixture(namespace: String) -> XCUIApplication {
        let app = XCUIApplication()
        if app.state != .notRunning {
            app.terminate()
        }
        app.launchArguments = ["-\(Self.settingsKey)", Self.settingsJSON,
                               "-PMUITest", "YES",
                               "-PMFixture", "generated",
                               "-PMStorageNamespace", namespace]
        app.launch()
        return app
    }

    /// A storage namespace no earlier run of these tests used, so every test
    /// starts from an empty database and settings suite.
    private static func uniqueNamespace() -> String {
        "CardEditorUITests.\(UUID().uuidString)"
    }

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// Replaces a text field's contents, the way `HistoryUITests` does — for
    /// a field that starts empty or nearly so.
    private func enter(_ text: String, in field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        let held = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: held.count) + text)
    }

    /// Replaces a long field's contents through its selection: a tap lands
    /// the cursor wherever the visible text ends, and backspace alone cannot
    /// reach the tail of a value longer than the field shows, so the stored
    /// value is selected first and the typed text replaces the selection.
    private func replace(_ text: String, in field: XCUIElement, in app: XCUIApplication) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        field.press(forDuration: 0.5)
        let selectAll = app.menuItems["Select All"].firstMatch
        XCTAssertTrue(selectAll.waitForExistence(timeout: 5),
                      "the field's edit menu must offer Select All")
        selectAll.tap()
        field.typeText(text)
        // The selection is only replaced once the first keystroke lands; if
        // the field still holds the old text, clear it and type again.
        var held = field.value as? String ?? ""
        var rounds = 0
        while held != text, rounds < 40 {
            rounds += 1
            field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue,
                                  count: min(max(held.count, 1), 16)))
            held = field.value as? String ?? ""
        }
        if held != text {
            field.typeText(text)
        }
    }

    private func wait(for element: XCUIElement, timeout: TimeInterval = 10) -> Bool {
        element.waitForExistence(timeout: timeout)
    }
}