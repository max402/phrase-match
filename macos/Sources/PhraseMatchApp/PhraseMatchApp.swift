import AppKit
import PhraseMatchCore

/// Menu-bar app delegate: status item with a "Look up" command that opens
/// the shared lookup panel, plus the ⌃⌥⇧P global hot key registered through
/// HIToolbox. When hot-key registration fails, the failure is reported in
/// the status menu and "Look up" stays as the fallback route (plan §10).
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem?
    private let panelController = PanelController()
    private var hotkeyRegistration: HotkeyRegistration?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.button?.title = AppDefaults.statusItemTitle

        let menu = NSMenu()

        let hotkeyFailure = registerHotkey()
        if let hotkeyFailure {
            let failureItem = NSMenuItem(
                title: hotkeyFailure.description,
                action: nil,
                keyEquivalent: ""
            )
            failureItem.isEnabled = false
            menu.addItem(failureItem)
        }

        let lookUpItem = NSMenuItem(
            title: "Look up",
            action: #selector(showLookupPanel),
            keyEquivalent: ""
        )
        lookUpItem.target = self
        menu.addItem(lookUpItem)

        menu.addItem(.separator())
        menu.addItem(
            NSMenuItem(
                title: AppDefaults.quitItemTitle,
                action: #selector(NSApplication.terminate(_:)),
                keyEquivalent: "q"
            )
        )
        item.menu = menu
        statusItem = item
    }

    func applicationWillTerminate(_ notification: Notification) {
        hotkeyRegistration?.unregister()
    }

    /// Register the global shortcut; returns the failure for the status menu
    /// or nil on success.
    private func registerHotkey() -> HotkeyRegistrationError? {
        let registration = HotkeyRegistration { [panelController] in
            panelController.show()
        }
        do {
            try registration.register()
            hotkeyRegistration = registration
            return nil
        } catch let error as HotkeyRegistrationError {
            return error
        } catch {
            return HotkeyRegistrationError.hotKey(OSStatus(-1))
        }
    }

    @objc private func showLookupPanel() {
        panelController.show()
    }
}

@MainActor
@main
enum PhraseMatchAppMain {
    static func main() {
        let application = NSApplication.shared
        let delegate = AppDelegate()
        application.delegate = delegate
        // Menu-bar-only app: no Dock icon, no main window.
        application.setActivationPolicy(.accessory)
        application.run()
    }
}