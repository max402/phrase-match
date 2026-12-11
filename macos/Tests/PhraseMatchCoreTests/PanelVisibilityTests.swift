import Foundation
import PhraseMatchCore
import Testing

/// Programmatic coverage of the panel open/dismiss behavior that
/// `PanelController` drives on top of `PanelVisibilityPolicy` (T-010):
/// one visible panel, re-focus instead of duplicate on repeat shows, and
/// Escape-style dismissal that hands focus back.
@Suite struct PanelVisibilityTests {
    @Test func panelStartsHidden() {
        let policy = PanelVisibilityPolicy()
        #expect(policy.isShowing == false)
    }

    @Test func showOpensThePanel() {
        var policy = PanelVisibilityPolicy()
        let result = policy.show()
        #expect(result == .opened)
        #expect(policy.isShowing == true)
    }

    @Test func repeatedShowReusesTheVisiblePanel() {
        var policy = PanelVisibilityPolicy()
        #expect(policy.show() == .opened)
        // The second show must not open a second panel; it reports that the
        // existing one is already visible so the controller re-focuses it.
        #expect(policy.show() == .alreadyVisible)
        #expect(policy.isShowing == true)
    }

    @Test func dismissHidesTheVisiblePanel() {
        var policy = PanelVisibilityPolicy()
        _ = policy.show()
        #expect(policy.dismiss() == true)
        #expect(policy.isShowing == false)
    }

    @Test func dismissWhileHiddenDoesNothing() {
        var policy = PanelVisibilityPolicy()
        #expect(policy.dismiss() == false)
        #expect(policy.isShowing == false)
    }

    @Test func openDismissCyclesCanBeRepeated() {
        var policy = PanelVisibilityPolicy()
        for _ in 0..<3 {
            #expect(policy.show() == .opened)
            #expect(policy.isShowing == true)
            #expect(policy.dismiss() == true)
            #expect(policy.isShowing == false)
        }
    }

    @Test func dismissAfterAlreadyVisibleShowHidesThePanel() {
        var policy = PanelVisibilityPolicy()
        _ = policy.show()
        _ = policy.show() // alreadyVisible
        // Dismissal still ends the cycle exactly once.
        #expect(policy.dismiss() == true)
        #expect(policy.isShowing == false)
        #expect(policy.dismiss() == false)
    }

    // MARK: - Reopen vs refocus

    /// A repeat show drives the policy's refocus transition: the panel stays
    /// visible, no second open is reported, and each repeat counts as a
    /// refocus of the existing panel (whose content `PanelController` keeps).
    @Test func alreadyVisibleShowRefocusesWithoutReopening() {
        var policy = PanelVisibilityPolicy()
        #expect(policy.show() == .opened)
        #expect(policy.refocusCount == 0)

        #expect(policy.show() == .alreadyVisible)
        #expect(policy.refocusCount == 1)
        #expect(policy.isShowing == true)

        #expect(policy.show() == .alreadyVisible)
        #expect(policy.refocusCount == 2)
        #expect(policy.isShowing == true)
    }

    /// After dismissal the next show is a fresh open, not a refocus: the
    /// refocus counter starts over for the new visible cycle.
    @Test func showAfterDismissReopensRatherThanRefocuses() {
        var policy = PanelVisibilityPolicy()
        _ = policy.show()
        _ = policy.show() // alreadyVisible refocus
        #expect(policy.refocusCount == 1)

        _ = policy.dismiss()
        #expect(policy.refocusCount == 0)

        #expect(policy.show() == .opened)
        #expect(policy.refocusCount == 0)
        #expect(policy.isShowing == true)
    }
}