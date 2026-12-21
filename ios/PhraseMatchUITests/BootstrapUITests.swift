import XCTest

/// Launch smoke tests: the installed app launches, and shows the screen the settings value it
/// starts from says it should.
///
/// `@MainActor` because `XCUIApplication` and its element queries are main-actor-isolated, and
/// Swift 6 rejects the unsynchronized access otherwise.
///
/// Three launches and three starting points:
///
/// - the defaults the installed app really has, which is the launched-app proof of AC1: a first
///   run on the Debug simulator has a backend, and the lookup screen is on screen;
/// - a cleared backend forced by launch argument, which is the state a physical device with no
///   configured backend is in — nothing would default it, because a device's default is nil — and
///   which needs neither an App Group container nor a developer team;
/// - the loopback development backend forced by launch argument, from which the Settings screen
///   is walked end to end: prefilled with the address it was handed, refusing a bad one, retiring
///   when the field is cleared, and configuring the app again when a good one is saved.
///
/// The forced values are launch arguments — `-<versioned settings key> <json>` — read by
/// `SettingsStore` in a Debug build, so each test states the starting point it needs instead of
/// inheriting one from the test before it, and instead of writing app defaults that the next test
/// would then have to undo. The pair is read from the argument list rather than from
/// `UserDefaults`: Foundation's argument-domain parser keeps plain words and numbers but drops a
/// value that looks to it like a property list, which a JSON settings value is, so the defaults
/// route answers nil for exactly this value. `SettingsStore.launchArgumentOverride` is the
/// documented seam, and it is read once at launch — saving during the launch writes what the user
/// chose, and the next launch without arguments sees the stored value again.
///
/// The two forced cases never save. The Settings walk does: it clears the address, then saves
/// loopback plus English. That walk restores the Debug simulator default — loopback and
/// Both — before it finishes, so a later plain launch still finds the fresh-install settings
/// AC1 describes, whatever order XCTest runs the three in. XCTest may leave one test's app
/// process running for the next, and launch arguments die with the process, so every launch
/// here stops a running process first: a plain launch that attached to the previous test's
/// process would carry that test's starting point.
@MainActor
final class BootstrapUITests: XCTestCase {
    /// The versioned settings key, duplicated here on purpose: a UI test target cannot import the
    /// app module, and if the key ever changes the launch arguments stop overriding anything and
    /// the forced cases fail loudly instead of quietly testing the wrong state.
    private static let settingsKey = "dev.phrasematch.ios.settings.v1"

    /// "No backend configured" as the app stores it: an address the user cleared.
    private static let clearedSettingsJSON = #"{"targets":"both"}"#

    /// The development backend a simulator reaches without leaving the machine.
    private static let loopbackAddress = "http://127.0.0.1:8080"
    private static let loopbackSettingsJSON =
        #"{"baseURL":"http://127.0.0.1:8080","targets":"both"}"#

    /// AC1's launched-app half: the installed app, launched with nothing forced, draws the
    /// lookup screen, which means the settings it found named a backend.
    func testLaunchExposesLookupInput() {
        let app = XCUIApplication()
        stopIfRunning(app)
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

    /// AC2: a device with nothing configured has no lookup to show and one action that leads to
    /// the screen where the backend is chosen.
    func testForcedClearedAddressShowsSettingsAction() {
        let app = launch(overridingSettingsWith: Self.clearedSettingsJSON)

        // The screen's own message first. The Settings action carries the same identifier on
        // the lookup screen's toolbar, so its existence alone cannot tell the two states apart,
        // and checking for the lookup screen before anything had been drawn would pass for the
        // wrong reason.
        XCTAssertTrue(wait(for: element(app, "unconfigured.message"), timeout: 30),
                      "an unconfigured install must show its no-backend message")
        XCTAssertTrue(element(app, "settings.action").exists,
                      "an unconfigured install must expose a Settings action")
        XCTAssertFalse(element(app, "lookup.input").exists,
                       "an unconfigured launch must not show the lookup screen")
    }

    /// The Settings screen as a user reaches it: opened from a configured app and prefilled with
    /// the address the app was given, refusing an address it cannot use without changing anything,
    /// retiring the backend when the field is cleared, and configuring the app again when a usable
    /// address is saved (AC3's and AC4's visible half, and AC9's "nothing else moved").
    func testSettingsValidatesAndSavingAnAddressConfiguresTheApp() {
        defer { restoreDebugSimulatorDefaults() }
        let app = launch(overridingSettingsWith: Self.loopbackSettingsJSON)

        let input = element(app, "settings.address")
        let settingsAction = element(app, "settings.action")
        let unconfigured = element(app, "unconfigured.message")
        let validation = element(app, "settings.validationMessage")
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 30),
                      "a launch whose settings name a backend must show the lookup screen")

        settingsAction.tap()
        XCTAssertTrue(wait(for: input), "no backend address field")
        XCTAssertEqual(input.value as? String, Self.loopbackAddress,
                       "the address field must show the address the app was given")
        let picker = visibilityPicker(in: app)
        XCTAssertTrue(picker.exists, "no target-language picker")
        for title in ["Both", "German", "English"] {
            XCTAssertTrue(picker.buttons[title].exists, "the picker has no \(title) segment")
        }
        let save = element(app, "settings.save")
        XCTAssertTrue(save.exists, "no Save action")

        // Clearing the field and saving retires the backend: the app goes to its unconfigured
        // state, which is where the Settings action lives again.
        enter(" ", in: input)
        save.tap()
        XCTAssertTrue(wait(for: unconfigured, timeout: 20),
                      "saving an empty address must retire the backend")
        XCTAssertFalse(input.exists, "the settings screen must have closed after a save")

        // A refused address says what is wrong, keeps the user on the screen, and leaves the app
        // unconfigured rather than half-configured (AC4).
        settingsAction.tap()
        XCTAssertTrue(wait(for: input), "Settings must reopen from the unconfigured state")
        enter("not-an-address", in: input)
        save.tap()
        XCTAssertTrue(wait(for: validation), "a refused address must show a validation message")
        XCTAssertTrue(save.exists, "a refused save must keep the user on the Settings screen")
        XCTAssertFalse(element(app, "lookup.input").exists,
                       "a refused save must not have configured a backend")

        // The accepted address gives the app a session again, and the language choice came from
        // the same screen (AC9 pins what a language-only change must not disturb). The picker is
        // queried again here rather than reused: the stack was discarded and rebuilt when the
        // backend went away and came back.
        let languagePicker = visibilityPicker(in: app)
        XCTAssertTrue(languagePicker.buttons["English"].exists, "no English segment after a save")
        languagePicker.buttons["English"].tap()
        enter(Self.loopbackAddress, in: input)
        save.tap()
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 20),
                      "saving a usable address must configure the app")
        XCTAssertFalse(validation.exists, "an accepted address must not keep a validation message")
    }

    // MARK: - Interaction helpers

    /// Writes the Debug simulator default the plain launch expects: loopback and Both.
    ///
    /// Saving during a launch-argument override persists the chosen value, so the Settings
    /// walk would otherwise leave English (or a cleared address, if it failed mid-way) for
    /// the next process that starts with no arguments.
    private func restoreDebugSimulatorDefaults() {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launch()

        let settingsAction = element(app, "settings.action")
        XCTAssertTrue(wait(for: settingsAction, timeout: 30),
                      "restore needs the Settings action on whichever screen is showing")
        settingsAction.tap()

        let input = element(app, "settings.address")
        XCTAssertTrue(wait(for: input), "restore needs the backend address field")
        let picker = visibilityPicker(in: app)
        XCTAssertTrue(picker.buttons["Both"].exists, "restore needs the Both segment")
        picker.buttons["Both"].tap()
        enter(Self.loopbackAddress, in: input)
        element(app, "settings.save").tap()
        XCTAssertTrue(wait(for: element(app, "lookup.input"), timeout: 20),
                      "restoring the Debug default must configure the loopback backend")
        app.terminate()
    }

    /// Launches with a settings value that is readable for this launch only.
    private func launch(overridingSettingsWith settingsJSON: String) -> XCUIApplication {
        let app = XCUIApplication()
        stopIfRunning(app)
        app.launchArguments = ["-\(Self.settingsKey)", settingsJSON]
        app.launch()
        return app
    }

    /// Terminates a process a previous test left behind, if any.
    ///
    /// Launch arguments apply to a launch, not to a running process, so attaching to a live app
    /// would keep that app's starting point instead of the one asked for here.
    private func stopIfRunning(_ app: XCUIApplication) {
        if app.state != .notRunning {
            app.terminate()
        }
    }

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func visibilityPicker(in app: XCUIApplication) -> XCUIElement {
        app.segmentedControls.matching(identifier: "settings.visibility").firstMatch
    }

    /// Waits for an element to exist, which is how a SwiftUI-rendered element becomes reliably
    /// queryable after a launch, a navigation, or a save.
    private func wait(for element: XCUIElement, timeout: TimeInterval = 10) -> Bool {
        element.waitForExistence(timeout: timeout)
    }

    /// Replaces a text field's contents.
    ///
    /// Deletes what the field holds from its end, then types. Selecting it with a triple tap is
    /// not reliable: on iOS 27 the tap selects nothing in a URL field, the text is appended, and
    /// a typed space is trimmed away on save, so the old address stays. A single space is still a
    /// usable way to type "nothing": the save trims it and retires the backend.
    private func enter(_ text: String, in field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        let held = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: held.count) + text)
    }
}
