import AppKit
import PhraseMatchCore

/// Minimal AppKit startup path for the PoC: an unobtrusive menu-bar item
/// with a Quit action, so the packaged bundle can be smoke tested on a real
/// Mac. Hotkey, lookup UI, and backend wiring arrive in later tasks.
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.button?.title = AppDefaults.statusItemTitle

        let menu = NSMenu()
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