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
                Button("Try again", action: onRetry)
                    .accessibilityIdentifier("lookup.retry")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// The user-facing reason for a failure, wording the situation and — for the
    /// retryable ones — that trying again is a real option. The backend's own
    /// code stays out of the sentence: the log carries it, and a screen reader
    /// should hear the situation, not a token.
    static func message(for failure: MobileFailure) -> String {
        switch failure {
        case .invalidInput:
            "Type a phrase to look up."
        case .notConfigured:
            "No backend is configured. Choose one in Settings."
        case .offline:
            "You appear to be offline. Reconnect, then try again."
        case .unreachable:
            "The backend could not be reached. Trying again may work."
        case .timeout:
            "The lookup ran out of time. Trying again may work."
        case .interrupted:
            "The connection ended before the result arrived. Trying again may work."
        case .generation:
            "The backend could not complete this lookup."
        case .invalidResponse:
            "The backend’s answer could not be read."
        case .storage:
            "The result could not be saved on this device."
        }
    }
}