import Foundation
import XCTest

/// GH-313: the Settings account section on the launched app.
///
/// AC2's launch: a build that carries no Google client id — the committed
/// default, and the empty `-PMGoogleClientID` override this test states
/// explicitly the way every other launch argument here states a starting
/// point — shows the not-configured text beside a sign-in button that is
/// there but disabled. The launch also names a backend of its own on a random
/// loopback port: the account section belongs to the active backend, and a
/// port no other test or earlier run used means the Keychain holds no stored
/// session for it, so the section opens on the signed-out state this test
/// asserts.
///
/// `@MainActor` because `XCUIApplication` and its element queries are
/// main-actor-isolated, and Swift 6 rejects the unsynchronized access
/// otherwise.
@MainActor
final class SettingsAccountUITests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose: a UI test
    /// target cannot import the app module, and if the key ever changes the
    /// launch arguments stop overriding anything and the test fails loudly
    /// instead of quietly testing the wrong state.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"

    /// The launch-argument pair that states this build's Google client id —
    /// the Debug seam `GoogleClientId` reads, the same pattern the settings
    /// override follows.
    private static let clientIdFlag = "-PMGoogleClientID"

    /// AC2: a launch with an empty client id finds the not-configured text and
    /// a disabled sign-in button on the Settings screen.
    func testEmptyClientIdDisablesSignIn() {
        // A backend key of this test's own: the app is configured, so the
        // Settings screen opens from the lookup screen's toolbar, and the
        // random port's Keychain entry holds no stored session from an earlier
        // run.
        let port = UInt16.random(in: 20_000...30_000)
        let app = XCUIApplication()
        // Launch arguments apply to a launch, not to a running process, so a
        // process a previous test left behind is stopped first.
        if app.state != .notRunning {
            app.terminate()
        }
        app.launchArguments = ["-\(Self.settingsKey)",
                               "{\"baseURL\":\"http://127.0.0.1:\(port)\",\"targets\":\"both\"}",
                               Self.clientIdFlag, ""]
        app.launch()

        // The app is configured, so it opens on the lookup screen; the
        // Settings action leads to the screen under test.
        let lookupInput = element(app, "lookup.input")
        XCTAssertTrue(lookupInput.waitForExistence(timeout: 30),
                      "a launch whose settings name a backend must show the lookup screen")
        let settingsAction = element(app, "settings.action")
        XCTAssertTrue(settingsAction.waitForExistence(timeout: 10),
                      "the Settings action must exist")
        settingsAction.tap()

        // The account section's not-configured text: the build carries no
        // Google client id, so sign-in is not configured for it.
        let notConfigured = element(app, "account.notConfigured")
        XCTAssertTrue(notConfigured.waitForExistence(timeout: 30),
                      "an empty client id must show the account.notConfigured text")

        // The sign-in button is there and disabled: an unconfigured build
        // offers the action but refuses to start an exchange with it.
        let signIn = element(app, "account.signIn")
        XCTAssertTrue(signIn.waitForExistence(timeout: 10),
                      "the account.signIn button must exist even while unconfigured")
        XCTAssertFalse(signIn.isEnabled,
                       "the account.signIn button must be disabled while the client id is empty")

        // Nothing is signed in: no stored session exists for this backend, and
        // the signed-in text belongs to an account session alone.
        XCTAssertFalse(element(app, "account.signedIn").exists,
                       "an empty launch must not show the signed-in text")
    }

    // MARK: - Helpers

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }
}