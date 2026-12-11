/// Trackable open/dismiss state for the lookup panel.
///
/// The AppKit `PanelController` drives the real `NSPanel` from these
/// transitions so the open-and-dismiss logic can be covered by
/// `PanelVisibilityTests` without a GUI. The policy guarantees exactly one
/// visible panel: showing an already-visible panel reports
/// `.alreadyVisible` instead of opening a second one.
public struct PanelVisibilityPolicy {
    /// Result of a `show()` request.
    public enum ShowResult: Sendable {
        /// The panel transitioned from hidden to visible.
        case opened
        /// The panel was already visible; the caller should re-focus the
        /// existing panel instead of creating a new one.
        case alreadyVisible
    }

    /// Whether the panel is currently visible.
    public private(set) var isShowing = false

    /// How many times the visible panel has been re-shown (re-focused) in
    /// the current visible cycle. Reset when the panel opens or closes, so
    /// it distinguishes a refocus of the existing panel (`.alreadyVisible`)
    /// from a fresh open (`.opened`).
    public private(set) var refocusCount = 0

    public init() {}

    /// Request the panel to be visible.
    ///
    /// - Returns: `.opened` when the panel became visible, `.alreadyVisible`
    ///   when it was already showing and the caller should re-focus it.
    public mutating func show() -> ShowResult {
        guard !isShowing else {
            refocusCount += 1
            return .alreadyVisible
        }
        isShowing = true
        refocusCount = 0
        return .opened
    }

    /// Request the panel to be hidden.
    ///
    /// - Returns: `true` when the panel was visible and is now hidden,
    ///   `false` when it was already hidden.
    @discardableResult
    public mutating func dismiss() -> Bool {
        guard isShowing else { return false }
        isShowing = false
        refocusCount = 0
        return true
    }
}