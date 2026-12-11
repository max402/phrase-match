import Foundation
import Testing

@testable import PhraseMatchApp

/// Coverage for the hotkey registration failure path (T-010): when the
/// shortcut cannot be registered, the status menu must name the unavailable
/// combination and point at the "Look up" fallback (plan §10).
@MainActor
@Suite struct HotkeyRegistrationTests {
    /// A duplicate in-process registration is the closest headless analogue
    /// of another application holding the shortcut: `RegisterEventHotKey`
    /// rejects the combination, and the failure must report the shortcut and
    /// the menu fallback, leaving nothing registered behind.
    @Test func duplicateRegistrationFailsAndReportsTheShortcut() throws {
        let first = HotkeyRegistration { }
        try first.register()
        #expect(first.isRegistered)
        defer { first.unregister() }

        let second = HotkeyRegistration { }
        var failure: HotkeyRegistrationError?
        do {
            try second.register()
        } catch let error as HotkeyRegistrationError {
            failure = error
        }
        let unwrapped = try #require(failure, "duplicate registration should fail")

        // A failed registration must not leak the event handler or hotkey.
        #expect(second.isRegistered == false)

        // The status-menu message names the shortcut and the fallback route.
        let message = unwrapped.description
        #expect(message.contains(HotkeyRegistration.defaultShortcutDescription))
        #expect(message.contains("Look up"))
    }

    /// Both failure kinds name the shortcut so the user can identify the
    /// unavailable combination even without an OSStatus lookup.
    @Test func failureMessagesNameTheShortcutAndFallback() {
        for error in [
            HotkeyRegistrationError.eventHandler(-50),
            HotkeyRegistrationError.hotKey(-9878),
        ] {
            let message = error.description
            #expect(message.contains(HotkeyRegistration.defaultShortcutDescription))
            #expect(message.contains("Look up"))
        }
    }
}