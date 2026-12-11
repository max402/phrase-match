import AppKit
import PhraseMatchCore
import SwiftUI

/// Virtual key code for the Escape key (`kVK_Escape`).
private let escapeKeyCode: UInt16 = 53

/// An `NSPanel` that can always become key so the phrase field inside
/// accepts keyboard focus even while another application is frontmost.
final class LookupPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

/// Owns the single reusable lookup `NSPanel`.
///
/// Both the global hot key and the menu-bar "Look up" item route through
/// `show()`; open/dismiss bookkeeping lives in `PanelVisibilityPolicy`
/// (`PhraseMatchCore`) so it is covered by `PanelVisibilityTests` without a
/// GUI. Showing activates the app and focuses the placeholder phrase field;
/// Escape dismisses the panel and hands keyboard focus back to the
/// application that was frontmost before the panel opened.
@MainActor
final class PanelController {
    private var policy = PanelVisibilityPolicy()
    private var panel: LookupPanel?
    private var escapeMonitor: Any?
    private var previousApplication: NSRunningApplication?

    /// Whether the panel is currently visible (mirrors the policy).
    var isShowing: Bool { policy.isShowing }

    /// Show the panel, activate this app, and focus the phrase field.
    /// Showing an already-visible panel re-focuses the same panel instead of
    /// opening a second one.
    func show() {
        rememberPreviousApplication()
        NSApp.activate()

        let panel = makeOrUpdatePanel()
        _ = policy.show()
        panel.makeKeyAndOrderFront(nil)
        panel.makeFirstResponder(panel.contentView)
        startEscapeMonitor()
    }

    /// Hide the panel and give keyboard focus back to the application that
    /// was frontmost before it opened. No-op when the panel is hidden.
    func dismiss() {
        guard policy.dismiss() else { return }
        panel?.orderOut(nil)
        stopEscapeMonitor()

        let previous = previousApplication
        previousApplication = nil
        previous?.activate()
    }

    // MARK: - Panel management

    /// Create the panel on first use; on later shows, replace the content
    /// view with a fresh `RootView` so its `onAppear` focuses the phrase
    /// field again.
    private func makeOrUpdatePanel() -> LookupPanel {
        let hostingView = NSHostingView(rootView: RootView())
        if let panel {
            panel.contentView = hostingView
            panel.setContentSize(hostingView.fittingSize)
            return panel
        }

        let panel = LookupPanel(
            contentRect: NSRect(x: 0, y: 0, width: 360, height: 120),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.title = AppDefaults.displayName
        panel.contentView = hostingView
        panel.setContentSize(hostingView.fittingSize)
        panel.center()
        self.panel = panel
        return panel
    }

    /// Remember the application to restore focus to on dismiss. Only the
    /// first show of an open cycle records it, so repeated hot-key presses
    /// cannot overwrite the real previous application with PhraseMatch
    /// itself.
    private func rememberPreviousApplication() {
        guard previousApplication == nil else { return }
        guard
            let frontmost = NSWorkspace.shared.frontmostApplication,
            frontmost.processIdentifier != ProcessInfo.processInfo.processIdentifier
        else { return }
        previousApplication = frontmost
    }

    // MARK: - Escape handling

    private func startEscapeMonitor() {
        guard escapeMonitor == nil else { return }
        escapeMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard event.keyCode == escapeKeyCode else { return event }
            MainActor.assumeIsolated {
                guard let self else { return }
                self.dismiss()
            }
            return nil
        }
    }

    private func stopEscapeMonitor() {
        if let escapeMonitor {
            NSEvent.removeMonitor(escapeMonitor)
            self.escapeMonitor = nil
        }
    }
}