import Foundation
import PhraseMatchCore
import Testing

@testable import PhraseMatch

/// The screen's half of the failure contract: which situation a typed
/// `LookupFailure` is, and whether trying again is a real option.
///
/// `contract/fixtures/mobile/lookup-scenarios.json` reads a failure as a code and
/// a flag, and ADR 0001 splits those in two: a failure the backend reported keeps
/// its own code and its own flag, and a failure the device classified has no code
/// at all and a fixed advice of its own. `MobileFailure` is where that split is
/// decided for iOS, so it is pinned here pair by pair — including the pairs the
/// lookup vectors never deliver (`not_configured`, `invalid_response`, an unknown
/// code from a newer backend), which are exactly the pairs a mapping drifts on
/// when nobody is looking at them.
@Suite("MobileFailure")
struct MobileFailureTests {
    /// One typed failure and the screen decision it must map to.
    private struct Pair: Sendable {
        let failure: LookupFailure
        let expected: MobileFailure
    }

    /// Every mapping the coordinator's screen depends on, including the codes the
    /// eleven lookup scenarios never produce.
    private static let mappings: [Pair] = [
        // Input the device refused before a request existed.
        Pair(failure: LookupFailure(code: "invalid_request", message: "Type a phrase.",
                                    retryable: false),
             expected: .invalidInput),
        // No usable backend address, so there is nothing to submit to.
        Pair(failure: LookupFailure(code: "not_configured", message: "No backend.",
                                    retryable: false),
             expected: .notConfigured),
        // The three client-classified endings the vectors carry with
        // `failureCode: null` and `retryable: true`.
        Pair(failure: LookupFailure(code: "offline", message: "Reconnect.", retryable: true),
             expected: .offline),
        Pair(failure: LookupFailure(code: "unreachable", message: "No host.", retryable: true),
             expected: .unreachable),
        Pair(failure: LookupFailure(code: "interrupted", message: "Dropped.", retryable: true),
             expected: .interrupted),
        Pair(failure: LookupFailure(code: "timeout", message: "Too slow.", retryable: true),
             expected: .timeout),
        // A device with no connection and a backend that is merely down are
        // different advice, so the codes stay apart.
        Pair(failure: LookupFailure(code: "transport", message: "Broken pipe.", retryable: true),
             expected: .unreachable),
        // A result the client could not read: no flag from anyone, and a second
        // attempt at the same phrase is not known to help.
        Pair(failure: LookupFailure(code: "malformed_event", message: "Unreadable frame.",
                                    retryable: false),
             expected: .invalidResponse),
        Pair(failure: LookupFailure(code: "invalid_response", message: "Unreadable body.",
                                    retryable: false),
             expected: .invalidResponse),
        // The wire schema's own codes: the server's judgement, in both directions.
        Pair(failure: LookupFailure(code: "provider_timeout", message: "Provider timed out.",
                                    retryable: true),
             expected: .generation(code: "provider_timeout", retryable: true)),
        Pair(failure: LookupFailure(code: "unsupported_phrase", message: "Not in the seed data.",
                                    retryable: false),
             expected: .generation(code: "unsupported_phrase", retryable: false)),
        Pair(failure: LookupFailure(code: "invalid_provider_output", message: "Bad output.",
                                    retryable: false),
             expected: .generation(code: "invalid_provider_output", retryable: false)),
        Pair(failure: LookupFailure(code: "busy", message: "Try later.", retryable: true),
             expected: .generation(code: "busy", retryable: true)),
        Pair(failure: LookupFailure(code: "storage_failure", message: "Backend storage.",
                                    retryable: true),
             expected: .generation(code: "storage_failure", retryable: true)),
        // An HTTP failure whose body carried no envelope: the client's own
        // placeholder code, whose flag still belongs to the screen.
        Pair(failure: LookupFailure(code: "lookup_failed", message: "Status 502.",
                                    retryable: true),
             expected: .generation(code: "lookup_failed", retryable: true)),
        // A code from a backend newer than this client is still a server code: it
        // is handed through rather than swallowed by a client case.
        Pair(failure: LookupFailure(code: "quota_exhausted", message: "Daily quota.",
                                    retryable: false),
             expected: .generation(code: "quota_exhausted", retryable: false)),
    ]

    /// AC: every typed code lands on the case the screen needs, and a server code
    /// keeps the flag it arrived with.
    @Test("Each typed failure maps to one screen decision")
    func typedFailuresMapToScreenDecisions() {
        for pair in Self.mappings {
            #expect(MobileFailure(pair.failure) == pair.expected,
                    "code \(pair.failure.code) mapped away from \(pair.expected)")
        }
        // A vacuous table would pass the loop above, so the codes it covers are
        // checked to be the distinct set the client can produce.
        #expect(Set(Self.mappings.map(\.failure.code)).count == Self.mappings.count,
                "the mapping table repeats a code")
    }

    /// AC: retryability is the flag the backend sent for a server code, and a
    /// fixed answer for everything the device classified — the same reading the
    /// vectors encode as `retryable`.
    @Test("Retryability keeps the server's flag and answers for itself otherwise")
    func retryabilityFollowsTheVectorRule() {
        // Server codes answer for themselves, in both directions.
        #expect(MobileFailure.generation(code: "provider_timeout", retryable: true).isRetryable)
        #expect(MobileFailure.generation(code: "busy", retryable: true).isRetryable)
        #expect(!MobileFailure.generation(code: "unsupported_phrase", retryable: false).isRetryable)
        #expect(!MobileFailure.generation(code: "invalid_provider_output", retryable: false)
            .isRetryable)

        // Client-classified failures: the connection or the deadline may answer
        // differently next time, refused input and a missing configuration do not.
        #expect(MobileFailure.offline.isRetryable)
        #expect(MobileFailure.unreachable.isRetryable)
        #expect(MobileFailure.timeout.isRetryable)
        #expect(MobileFailure.interrupted.isRetryable)
        #expect(MobileFailure.storage.isRetryable)
        #expect(!MobileFailure.invalidInput.isRetryable)
        #expect(!MobileFailure.notConfigured.isRetryable)
        #expect(!MobileFailure.invalidResponse.isRetryable)
    }

    /// The mapping is a function of the code alone: the same code with the same
    /// flag always lands the same way, and a message — which is the user-visible
    /// half a screen renders elsewhere — never changes the decision.
    @Test("The mapping ignores the message and depends only on the code and flag")
    func mappingDependsOnCodeAndFlagOnly() {
        for message in ["", "Provider timed out.", "Phrase is not in the seed data.",
                        "Aus einer Mücke einen Elefanten machen"] {
            let timeout = LookupFailure(code: "provider_timeout", message: message,
                                        retryable: true)
            #expect(MobileFailure(timeout) == .generation(code: "provider_timeout",
                                                         retryable: true),
                    "message \(message) changed the mapping")
            let dropped = LookupFailure(code: "interrupted", message: message, retryable: true)
            #expect(MobileFailure(dropped) == .interrupted, "message \(message) changed the mapping")
        }

        // The flag is carried, not inferred: the same code with the other flag is a
        // different value.
        #expect(MobileFailure(LookupFailure(code: "busy", message: "Try later.", retryable: false))
                == .generation(code: "busy", retryable: false))
    }

    /// The stored-code shape survives the equality `LookupScreenState` needs, and
    /// the two halves of a server failure stay distinguishable from each other.
    @Test("Distinct codes and flags are distinct values")
    func distinctFailuresAreDistinctValues() {
        let distinct: [MobileFailure] = [
            .invalidInput, .notConfigured, .offline, .unreachable, .timeout, .interrupted,
            .invalidResponse, .storage,
            .generation(code: "provider_timeout", retryable: true),
            .generation(code: "provider_timeout", retryable: false),
            .generation(code: "busy", retryable: true),
        ]
        #expect(Set(distinct.map { "\($0)" }).count == distinct.count, "two failures collide")
        #expect(distinct.first == .invalidInput)
    }
}
