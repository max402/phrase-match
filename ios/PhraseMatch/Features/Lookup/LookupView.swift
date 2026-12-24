import SwiftUI

/// The lookup screen: the phrase input above, the live result surface below, and
/// the one control that stops work in progress.
///
/// The screen owns the typed phrase and nothing else about the lookup: the
/// coordinator owns the request, its states and its cancellation, and this view
/// renders `coordinator.state` — an `@Observable` value, so every state change
/// repaints exactly this screen. Submission goes through one closure — the
/// `PhraseInputView`'s keyboard search key and Look up button both call
/// `coordinator.submit(phrase:)` with the text as typed (AC1, AC2, AC3) — and the
/// text is never cleared, so the original input is still on screen after a
/// failure or a cancellation (AC9).
///
/// Cancel is shown exactly while work is active — a submission in flight or a
/// provisional result streaming (AC4) — and pressing it is the coordinator's own
/// `cancel()`: the snapshot the submission read stays, and the frames the retired
/// stream still sends land nowhere.
struct LookupView: View {
    let coordinator: LookupCoordinator
    let targets: TargetVisibility

    /// Where a completed card's editor action goes. The UUID is the card's own,
    /// and only a completed card ever offers one (AC6).
    let onEdit: (UUID) -> Void

    init(coordinator: LookupCoordinator,
         targets: TargetVisibility,
         onEdit: @escaping (UUID) -> Void) {
        self.coordinator = coordinator
        self.targets = targets
        self.onEdit = onEdit
    }

    /// The text as the user typed it. Kept here, on the screen, so a submission,
    /// a failure or a cancellation never takes it away (AC9).
    @State private var phrase: String = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            PhraseInputView(phrase: $phrase) {
                coordinator.submit(phrase: phrase)
            }

            if isActive {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable. The visible
                // label is the control's accessible name.
                Button(action: { coordinator.cancel() }) {
                    Text(LocalizedStringResource("common.cancel").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("lookup.cancel")
            }

            LookupResultView(state: coordinator.state,
                             targets: targets,
                             onRetry: { coordinator.retry() },
                             onEdit: onEdit)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .padding()
    }

    /// Whether a lookup is actively running: a submission in flight or a
    /// provisional result streaming. A completed card, a failure and an idle
    /// screen have nothing to cancel.
    private var isActive: Bool {
        switch coordinator.state.lookup {
        case .submitting, .provisional:
            return true
        case .idle, .complete, .failed:
            return false
        }
    }
}