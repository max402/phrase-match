import AppKit
import Foundation
@testable import PhraseMatchCore
import Testing

@testable import PhraseMatchApp

/// Offscreen checks for the lookup panel's *open* path (GH-189): showing
/// the panel — fresh or while already visible — must never submit the
/// phrase field, so the panel does not greet the writer with
/// "Type a phrase to look up." before any input.
///
/// The defect: the phrase field's action was wired to `submitTapped`, and
/// an `NSTextField` can send its action when editing ends (not only on
/// Return). `PanelController.show()` focuses the field on every open,
/// which could end and restart editing and fire an empty submit.
///
/// The tests drive the real `PanelController` offscreen — `ensurePanel()`
/// plus `show()`, the same path the menu item and the hotkey take — and
/// assert the view model's state directly. Serialized like
/// `CardEditorAppTests`: each test owns the app's key panel and its
/// first responder, and concurrent offscreen AppKit runs intermittently
/// stall each other's awaits.
@MainActor
@Suite(.serialized) struct PanelOpenSubmitTests {
    /// AC1: a fresh open — the first `show()`, which builds the panel,
    /// makes it key, and focuses the phrase field — must not call
    /// `viewModel.submit`: the state stays `.idle`, so no failure with the
    /// empty-phrase validation message appears.
    @Test func freshOpenDoesNotSubmit() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        _ = controller.ensurePanel()

        controller.show()
        await Self.settleRunloop()
        controller.dismiss()

        #expect(viewModel.state == .idle,
                "opening the panel submitted the empty phrase: \(viewModel.state)")
    }

    /// AC4: re-opening the panel while it is visible keeps the typed text
    /// (selected for replacement) and produces no new error.
    @Test func reOpenWhileVisibleKeepsTextSelectedAndShowsNoError() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        controller.show()
        await Self.settleRunloop()
        rootView.phraseField.stringValue = "делать из мухи слона"

        // Re-open while already visible (the hotkey path when the panel is
        // already key).
        controller.show()
        await Self.settleRunloop()

        #expect(rootView.phraseField.stringValue == "делать из мухи слона",
                "re-opening lost the typed text")
        #expect(viewModel.state == .idle,
                "re-opening submitted the phrase: \(viewModel.state)")
        // The retained text is selected so the writer can replace it
        // outright — the contract `focusPhraseField` documents.
        let selection = rootView.phraseField.currentEditor()?.selectedRange
        let selectedLength = selection.map { NSMaxRange($0) - $0.location } ?? -1
        #expect(selectedLength == "делать из мухи слона".count,
                "the retained text is not selected on re-open: \(String(describing: selection))")

        controller.dismiss()
    }

    /// AC2: the explicit submit path still validates an empty field —
    /// pressing the Look up button with a blank field shows the validation
    /// message (the QA scenario's `validation-shown` check).
    @Test func emptySubmitStillShowsValidationMessage() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        controller.show()
        await Self.settleRunloop()
        #expect(viewModel.state == .idle,
                "opening the panel submitted the empty phrase: \(viewModel.state)")
        rootView.phraseField.stringValue = "   "
        // The Look up button's configured action, dispatched the way
        // `CardEditorAppTests` does it: `sendAction(_:to:)` rather than an
        // offscreen `performClick`, whose residue stalled the *next*
        // test's view-model awaits while the runner exited unreported
        // (T-014 review round 3 MUST_FIX 3).
        let button = rootView.submitButton
        button.sendAction(button.action, to: button.target)
        await Self.settleRunloop()
        controller.dismiss()

        guard case .failed(let failure) = viewModel.state else {
            Issue.record("expected the empty submit to fail, got \(viewModel.state)")
            return
        }
        #expect(failure.code == "invalid_request")
        #expect(failure.message == "Type a phrase to look up.")
    }

    /// AC3: pressing Return in the field still submits — the action the
    /// field editor sends on Return reaches `submitTapped` even though
    /// editing-end no longer does. Driven the way AppKit drives it: the
    /// field editor sends the field's action to the field's target.
    @Test func returnInEmptyFieldStillSubmits() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        controller.show()
        await Self.settleRunloop()
        #expect(viewModel.state == .idle,
                "opening the panel submitted the empty phrase: \(viewModel.state)")
        let action = try #require(rootView.phraseField.action)
        rootView.phraseField.sendAction(action, to: rootView.phraseField.target)
        await Self.settleRunloop()
        controller.dismiss()

        guard case .failed(let failure) = viewModel.state else {
            Issue.record("expected Return in the empty field to fail, got \(viewModel.state)")
            return
        }
        #expect(failure.code == "invalid_request")
        #expect(failure.message == "Type a phrase to look up.")
    }

    /// AC3 end to end: a real Return key event delivered to the shown
    /// panel — through the window, to the focused field editor — submits
    /// the empty phrase. This proves the key path the writer uses survives
    /// the editing-end change, not just the field's action wiring.
    @Test func returnKeyEventInEmptyFieldSubmits() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()

        controller.show()
        await Self.settleRunloop()
        #expect(viewModel.state == .idle,
                "opening the panel submitted the empty phrase: \(viewModel.state)")
        // The Return key (`kVK_Return`, key code 36) delivered to the
        // panel; the window routes it to the focused field editor, whose
        // `insertNewline:` sends the field's action.
        let event = try #require(NSEvent.keyEvent(
            with: .keyDown,
            location: .zero,
            modifierFlags: [],
            timestamp: ProcessInfo.processInfo.systemUptime,
            windowNumber: panel.windowNumber,
            context: nil,
            characters: "\r",
            charactersIgnoringModifiers: "\r",
            isARepeat: false,
            keyCode: 36
        ))
        panel.sendEvent(event)
        await Self.settleRunloop()
        controller.dismiss()

        guard case .failed(let failure) = viewModel.state else {
            Issue.record("expected the Return key event to submit the empty phrase, got \(viewModel.state)")
            return
        }
        #expect(failure.code == "invalid_request")
        #expect(failure.message == "Type a phrase to look up.")
    }

    /// AC1 regression guard at the field level: focusing then ending
    /// editing on the phrase field — what `PanelController.show()` does on
    /// every open — must not fire the field's action.
    @Test func focusingAndEndingEditingDoesNotSubmit() async throws {
        let viewModel = LookupViewModel(client: nil)
        let controller = PanelController(viewModel: viewModel)
        controller.visibleFrameOverride = Self.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        // Focus begins editing; handing first responder back ends it.
        panel.makeFirstResponder(rootView.phraseField)
        await Self.settleRunloop()
        panel.makeFirstResponder(nil)
        await Self.settleRunloop()

        #expect(viewModel.state == .idle,
                "ending editing submitted the empty phrase: \(viewModel.state)")
    }

    // MARK: - Helpers

    /// The screen frame the offscreen tests clamp against, matching
    /// `PanelLayoutTests.fixedVisibleFrame`.
    static let fixedVisibleFrame = NSRect(x: 0, y: 0, width: 1440, height: 900)

    /// Let AppKit deliver deferred editing-end and display-cycle work, so
    /// an erroneous submit triggered by focus changes cannot slip in after
    /// the assertion. Suspending on the main actor lets the main run loop
    /// keep draining while the test awaits.
    static func settleRunloop() async {
        for _ in 0..<10 {
            try? await Task.sleep(nanoseconds: 2_000_000)
        }
    }
}
