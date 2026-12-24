import SwiftUI

/// What the lookup surface says when a lookup gave no answer.
///
/// The failure carries its own retryability (`MobileFailure.isRetryable`): the
/// retry button exists exactly when the caller handed a retry closure, and the
/// callers pass one only for a retryable failure (AC8) — `FailureView` shows
/// `lookup.retry` on the presence of the closure alone, so a non-retryable
/// failure such as refused input or a malformed answer offers nothing to press
/// that could only hit the same wall again.
///
/// The message wording lives here because the screen's question is *what to
/// offer the user*, and `MobileFailure` is already that decision. Identifiers
/// are literal strings, so they are stable in every UI language (AC11).
struct FailureView: View {
    let failure: MobileFailure

    /// The retry action, or nil when this failure offers none.
    let onRetry: (() -> Void)?

    init(failure: MobileFailure, onRetry: (() -> Void)?) {
        self.failure = failure
        self.onRetry = onRetry
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(Self.message(for: failure))
                .font(.callout)
                .foregroundStyle(.red)
                .accessibilityIdentifier("failure.message")

            if let onRetry {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable. The visible
                // label is the control's accessible name.
                Button(action: onRetry) {
                    Text(LocalizedStringResource("common.retry").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("lookup.retry")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// The user-facing reason for a failure, wording the situation and — for the
    /// retryable ones — that trying again is a real option. The wording lives in
    /// the shared string catalog (GH-71) and resolves in the device's language;
    /// the backend's own code stays out of the sentence: the log carries it, and
    /// a screen reader should hear the situation, not a token.
    static func message(for failure: MobileFailure) -> String {
        LocalizedFailure.message(for: failure).resolved
    }
}