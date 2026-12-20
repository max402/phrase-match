import Foundation
import PhraseMatchCore

/// Everything the lookup surface shows at one moment, in one value.
///
/// The screen has two independent sources and a view model that only ever speaks
/// about one of them. `LookupViewModel` reports the *delivery* — the states of
/// one submitted lookup, `idle → submitting → (provisional) → complete | failed`
/// — and knows nothing about the device's own memory of the phrase. A submission
/// is not only a request, though: it first reads the phrase's snapshot in the
/// active backend scope (ADR 0001 item 11), and that snapshot is what the user
/// reads when the network is not there, when the refresh fails, and while the
/// refresh is still running. Neither half can be expressed in the other, so the
/// screen's value carries both:
///
/// - `lookup` is the delivery state exactly as the shared client produced it —
///   the state names the vectors in `contract/fixtures/mobile/lookup-scenarios.json`
///   use, unchanged.
/// - `cachedCard` is the completed snapshot this scope holds for the phrase, and
///   it is *read-only content*: a snapshot the device stored, never a live
///   delivery, and reading it sent nothing and wrote nothing (item 10, "Reading
///   adds nothing"). It survives a failed refresh precisely because item 11
///   separates the two — a failed refresh clears provisional content and keeps
///   the snapshot — and it survives a cancellation for the same reason.
/// - `failure` is what to tell the user, in the form `MobileFailure` gives. It is
///   nil whenever nothing went wrong, including while a snapshot is on screen
///   beside an in-flight or completed refresh.
/// - `isRefreshing` says whether a live refresh of what is on screen is still
///   running. It is what turns a `cachedCard` from "the answer" into "the answer
///   this device already had, with the backend still working on it", which is the
///   state ADR 0001 item 11 asks for; it is false for a submission that never
///   reached the network, because for that one nothing is being refreshed.
///
/// The four are one `Equatable` value on purpose: the view layer compares one
/// screen state, so a snapshot arriving while a lookup is in flight and a failure
/// arriving beside a snapshot are both a single change to render, and a test can
/// assert a whole screen instead of picking the fields apart.
struct LookupScreenState: Equatable {
    /// The delivery state of the lookup the user submitted.
    var lookup: LookupState

    /// This scope's read-only cached snapshot for the phrase, when it has one.
    var cachedCard: CardEnvelope?

    /// What to tell the user about what went wrong, when something did.
    var failure: MobileFailure?

    /// Whether a live refresh of the phrase is still running.
    var isRefreshing: Bool
}
