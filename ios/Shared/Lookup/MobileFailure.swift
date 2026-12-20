import Foundation
import PhraseMatchCore

/// The reason a lookup did not give the user an answer, in the form the iOS
/// lookup surface can present.
///
/// `LookupFailure` (`PhraseMatchCore`) is the shared client's view of the same
/// question: a `{code, message, retryable}` envelope, whether the code came
/// from a server `lookup_error`, from an HTTP error body, or from the client's
/// own transport classification. That shape is right for a wire layer and wrong
/// for a screen: a screen decides *what to offer the user*, and the only thing a
/// screen needs from a failure is which of a handful of situations it is in and
/// whether trying again is a real option. This enum is that decision, and
/// `MobileFailure.init(_:)` is the one mapping between the two.
///
/// Two rules decide the shape of the mapping (ADR 0001, "Failure codes and
/// retryability"):
///
/// - A failure the **device** classified has no server code behind it, so it
///   gets its own case and its own fixed advice — nothing here re-derives a
///   retry flag for it, and the shared vectors read all of them as
///   `failureCode: null` with `retryable: true` (an interrupted lookup, an
///   offline hit, an offline miss).
/// - A failure the **backend** reported stays itself: `generation(code:retryable:)`
///   carries the server's code and the server's flag verbatim, because only the
///   backend knows whether the provider timed out or the phrase is simply not in
///   its seed data. Dropping a server code into a client case would throw away
///   the distinction the vectors exist to pin.
///
/// `storage` is the device's own half of a lookup: the card arrived and stays on
/// screen, and what failed was saving it (ADR 0001: "the delivered result stays
/// readable on the current screen, because the lookup itself succeeded").
enum MobileFailure: Equatable, Sendable {
    /// The submitted text is not something the backend would admit — blank, over
    /// 160 code points, or carrying a control character. Nothing was sent and
    /// nothing will change until the text does.
    case invalidInput

    /// No backend is configured for this device, so there is no address to
    /// submit to. Configuring one is the fix; a retry without one is not.
    case notConfigured

    /// The device has no connection at all. A cached snapshot can still be on
    /// screen beside this failure (ADR 0001 item 11), and resubmitting once the
    /// connection is back is exactly what turns the snapshot back into a lookup.
    case offline

    /// Nothing answered at the configured address: the host resolves nowhere, or
    /// no service is listening at it.
    case unreachable

    /// The lookup ran out of its deadline. Card generation on a local model can
    /// take tens of seconds, so a timeout is expected occasionally and trying
    /// again is a normal answer.
    case timeout

    /// The stream ended before its terminal event: a dropped connection, or an
    /// EOF with no `complete` and no `lookup_error`. Whatever the backend may
    /// have committed server-side, this device did not see the result.
    case interrupted

    /// The backend answered with its own code — `provider_timeout`,
    /// `unsupported_phrase`, `busy`, `storage_failure`, … — and with its own
    /// judgement about whether a retry makes sense. Both are kept exactly as
    /// they arrived.
    case generation(code: String, retryable: Bool)

    /// The result could not be read: a frame or a body that did not decode into
    /// the contract shape. Retrying the same phrase may or may not help, and the
    /// server sent no flag to say which, so this one is not offered as retryable.
    case invalidResponse

    /// The card arrived and is readable; saving it to this backend's scope did
    /// not. The lookup succeeded, so the result stays on screen.
    case storage
}

extension MobileFailure {
    /// Whether the user may ask for the same submission again.
    ///
    /// A server code answers for itself (`generation` keeps the flag it arrived
    /// with, in both directions — `unsupported_phrase` really is not worth
    /// resending). Everything the device classified is retryable except the
    /// situations where the same input reaches the same wall: refused input and
    /// a missing backend configuration. A storage failure is retryable because
    /// the phrase itself was fine and the save may simply come off next time —
    /// and `LookupCoordinator.retry()` only ever acts on an explicit tap anyway.
    var isRetryable: Bool {
        switch self {
        case .invalidInput, .notConfigured, .invalidResponse:
            return false
        case .offline, .unreachable, .timeout, .interrupted, .storage:
            return true
        case let .generation(_, retryable):
            return retryable
        }
    }

    /// Map the shared client's typed failure onto the screen's decision.
    ///
    /// The codes below are the ones `LookupViewModel` produces for conditions
    /// this device classified — `invalid_request` from its own admission check,
    /// `not_configured`, `offline`, `unreachable`, `timeout`, `interrupted`,
    /// `malformed_event`, `invalid_response`, `transport` — and they are the
    /// whole of the mapping: anything else is a code that came from the backend's
    /// envelope or from an HTTP body, and it is handed through unchanged.
    ///
    /// `transport` is the one code with no case of its own: the client could not
    /// say whether the device or the backend was at fault, which is precisely the
    /// question `.unreachable` and `.offline` answer. It joins them as the
    /// "could not get there" failure rather than being dressed up as a backend
    /// generation code it never was.
    init(_ failure: LookupFailure) {
        switch failure.code {
        case "invalid_request": self = .invalidInput
        case "not_configured": self = .notConfigured
        case "offline": self = .offline
        case "unreachable", "transport": self = .unreachable
        case "timeout": self = .timeout
        case "interrupted": self = .interrupted
        case "malformed_event", "invalid_response": self = .invalidResponse
        default: self = .generation(code: failure.code, retryable: failure.retryable)
        }
    }
}
