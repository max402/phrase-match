import SwiftUI

/// The lookup surface inside the Share sheet: the shared text editable in the app's own phrase
/// field, the app's own result surface under it, and the two controls that end the request.
///
/// Nothing here is a second lookup screen. The field is `PhraseInputView`, the result is
/// `LookupResultView`, and the request is the same `LookupCoordinator` the app runs, so admission
/// (`PhraseKey.isValid` inside `submit`), progress, provisional content, cached reading and the
/// failure wording are the app's rules rather than an extension copy of them (AC7). The target
/// visibility is the one the writer chose in Settings, read from the same shared value, so hiding
/// English in the app hides it here too.
///
/// Two controls, and deliberately not a third:
///
/// - **Done** hands the request back to the host and returns the writer to their app. The view
///   controller retires whatever is still running first, so Done in front of a provisional card
///   keeps the writer out of a lookup they have already left and keeps that preview out of storage.
/// - **Cancel** backs out of the request the same way.
///
/// There is no "stop this lookup and stay": the sheet is the writer's detour from their own text,
/// and both exits stop the lookup. Retry stays available inside `LookupResultView`, because the
/// coordinator's own `retry()` is the app's rule for a failure the writer may want another go at.
///
/// Omitted on purpose: history, settings and the editor. This surface looks up the text the writer
/// selected and gives it back; everything else lives in the app, where there is room for it.
///
/// `onDone` and `onCancel` are the view controller's, which is what makes the buttons the door to
/// the host's `completeRequest` / `cancelRequest` rather than a local state change.
struct ShareLookupView: View {
    let coordinator: LookupCoordinator
    let targets: TargetVisibility

    /// Where the finished request goes: the host's `completeRequest(returningItems:)`.
    private let onDone: () -> Void

    /// Where the backed-out request goes: the host's `cancelRequest(withError:)`.
    private let onCancel: () -> Void

    /// The phrase as the writer has it right now: the shared text to start from, editable from
    /// there. The screen owns the text, exactly as `LookupView` does, so a submission, a failure
    /// and a retry all keep it on screen.
    @State private var phrase: String

    init(initialPhrase: String,
         coordinator: LookupCoordinator,
         targets: TargetVisibility,
         onDone: @escaping () -> Void,
         onCancel: @escaping () -> Void) {
        self.coordinator = coordinator
        self.targets = targets
        self.onDone = onDone
        self.onCancel = onCancel
        self._phrase = State(initialValue: initialPhrase)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                // The hit areas are the frames *inside* the labels (GH-72,
                // AC4): SwiftUI hit-tests a button's label, so a frame outside
                // the Button would leave the extra space untappable. The
                // visible labels are the controls' accessible names.
                Button(action: onCancel) {
                    Text(LocalizedStringResource("common.cancel").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("share.cancel")
                Spacer()
                Button(action: onDone) {
                    Text(LocalizedStringResource("common.done").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("share.done")
            }

            // One submission path, as in the app: the keyboard's search key and Look up both call
            // `coordinator.submit(phrase:)` with the text as edited. Nothing here submits while
            // the shared text is being read, and nothing here submits on a keystroke (AC6, AC7).
            PhraseInputView(phrase: $phrase) {
                coordinator.submit(phrase: phrase)
            }

            // `onEdit` stays nil: the editor is an app screen, and a cached snapshot beside a
            // failure was already edit-free in `LookupResultView`'s own rules (AC6 of that ticket).
            LookupResultView(state: coordinator.state,
                             targets: targets,
                             onRetry: { coordinator.retry() },
                             onEdit: nil)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .padding()
    }
}

/// What the extension shows when there is no lookup to run yet: the reason, the one thing the
/// writer can do about it, and Done.
///
/// The reason is the writer's own device state, so the view names it instead of showing a spinner
/// over an empty field: a device with no backend cannot look anything up from anywhere, and a
/// device whose shared container is missing would have the extension write a cache the app never
/// sees. Both are fixed in the main app, and the view says so.
struct ShareProblemView: View {
    let problem: ShareProblem

    /// Where the finished request goes. Only Done is offered: there is no lookup to back out of.
    let onDone: () -> Void

    var body: some View {
        // The sheet shows this screen at the device's text size, which the
        // largest accessibility categories can push past the screen height, so
        // the content scrolls and every control stays reachable (GH-72, AC5).
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(problem.headline)
                    .font(.headline)
                    .accessibilityIdentifier("share.problem.headline")
                Text(problem.detail)
                    .font(.body)
                    .foregroundStyle(.secondary)
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button(action: onDone) {
                    Text(LocalizedStringResource("common.done").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("share.done")
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
            // The container carries the screen's own identifier so a test can name the state it is on
            // rather than infer it from which controls happen to be visible, and its children — the
            // headline and Done — stay individually reachable inside it.
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("share.problem")
        }
    }
}
