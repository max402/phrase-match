import Foundation
@testable import PhraseMatchCore
import Testing

/// T-011b: the Swift client must accept every timestamp form the shared
/// contract allows — canonical UTC with an uppercase `Z` and 0–9 fractional
/// digits — for both `updatedAt` (card envelope) and `lookedUpAt` (history
/// item), and reject everything the contract rejects: a 10-or-more-digit
/// fraction and any non-`Z` offset.
///
/// The cases run through `WireCoding.makeDecoder()` against the real wire
/// types, which is the exact decoding path `PhraseMatchClient` uses for its
/// JSON bodies and SSE frames.
struct WireTimestampTests {
    private static let cardID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"

    private static let contentJSON = """
    {"source":{"phrase":"x","language":"ru"},"meaning":"m",\
    "targets":[{"language":"de","variants":[{"phrase":"p","register":"r",\
    "closenessNote":"c","example":"e"}],"warnings":[]}],\
    "usageNotes":[],"origin":{"status":"imagery","note":"n"}}
    """

    /// The expected instant `2026-12-11T09:00:00<fraction>Z` in UTC, with
    /// the fraction (up to 9 digits) applied as nanoseconds.
    private func expectedDate(fraction: String) throws -> Date {
        var components = DateComponents()
        components.year = 2026
        components.month = 12
        components.day = 11
        components.hour = 9
        components.minute = 0
        components.second = 0
        components.timeZone = TimeZone(identifier: "UTC")
        let base = try #require(Calendar(identifier: .gregorian).date(from: components))
        guard !fraction.isEmpty else { return base }
        // `Date` is a `Double` of seconds; the nanosecond count only needs
        // to survive that representation, so a sub-microsecond tolerance
        // still distinguishes every fraction tested here from its
        // truncated variants.
        let padded = fraction.dropFirst() + String(repeating: "0", count: 9)
        let nanoseconds = padded.prefix(9).reduce(0) { $0 * 10 + Int(String($1))! }
        return base.addingTimeInterval(TimeInterval(nanoseconds) / 1_000_000_000)
    }

    private func decodeUpdatedAt(_ stamp: String) throws -> Date {
        let json = Data("""
        {"id":"\(Self.cardID)","revision":7,"updatedAt":"\(stamp)",\
        "provenance":{"origin":"seed"},"content":\(Self.contentJSON)}
        """.utf8)
        return try WireCoding.makeDecoder().decode(CardEnvelope.self, from: json).updatedAt
    }

    private func decodeLookedUpAt(_ stamp: String) throws -> Date {
        let json = Data("""
        {"id":"9007199254740997","cardId":"\(Self.cardID)","phrase":"x",\
        "sourceLanguage":"ru","lookedUpAt":"\(stamp)"}
        """.utf8)
        return try WireCoding.makeDecoder().decode(HistoryItem.self, from: json).lookedUpAt
    }

    private func assertSameInstant(_ decoded: Date, _ expected: Date,
                                   _ label: String) {
        // `Date` stores seconds as a `Double`; 1e-6 s is far below the
        // resolution that distinguishes any two tested fractions.
        let difference = abs(decoded.timeIntervalSince1970 - expected.timeIntervalSince1970)
        guard difference >= 1e-6 else { return }
        Issue.record("\(label): decoded \(decoded.timeIntervalSince1970), expected \(expected.timeIntervalSince1970)")
    }

    /// 0, 1, 3, 6 and 9 fractional digits decode on both fields, at full
    /// precision (a millisecond-truncating parser would fail the 6- and
    /// 9-digit cases).
    @Test func acceptsWholeAndOneToNineFractionalDigits() throws {
        for fraction in ["", ".5", ".123", ".123456", ".123456789"] {
            let stamp = "2026-12-11T09:00:00\(fraction)Z"
            let expected = try expectedDate(fraction: fraction)
            assertSameInstant(try decodeUpdatedAt(stamp), expected,
                              "updatedAt \(stamp)")
            assertSameInstant(try decodeLookedUpAt(stamp), expected,
                              "lookedUpAt \(stamp)")
        }
    }

    /// A 10-or-more-digit fraction is not a canonical form: both fields
    /// reject it instead of silently truncating.
    @Test func rejectsTenDigitFraction() throws {
        for stamp in ["2026-12-11T09:00:00.1234567890Z",
                      "2026-12-11T09:00:00.0000000000Z",
                      "2026-12-11T09:00:00.123456789012345Z"] {
            #expect(throws: DecodingError.self) { _ = try decodeUpdatedAt(stamp) }
            #expect(throws: DecodingError.self) { _ = try decodeLookedUpAt(stamp) }
        }
    }

    /// Every non-`Z` zone form is rejected — numeric offsets even when they
    /// denote UTC (`+00:00` included), with and without a fraction — and so
    /// are the lowercase `t`/`z` the contract also rules out.
    @Test func rejectsNonZOffsetsAndLowercaseForms() throws {
        for stamp in [
            "2026-12-11T09:00:00+01:00",
            "2026-12-11T09:00:00-07:00",
            "2026-12-11T09:00:00+00:00",
            "2026-12-11T09:00:00.250+01:00",
            "2026-12-11T09:00:00.250-07:00",
            "2026-12-11T09:00:00.250+00:00",
            "2026-12-11t09:00:00Z",
            "2026-12-11T09:00:00z",
            "2026-12-11T09:00:00.25z",
            "2026-12-11 09:00:00Z",
            "2026-12-11T09:00:00",
            "2026-12-11T09:00:00.Z",
        ] {
            #expect(throws: DecodingError.self) { _ = try decodeUpdatedAt(stamp) }
            #expect(throws: DecodingError.self) { _ = try decodeLookedUpAt(stamp) }
        }
    }

    /// Proleptic-Gregorian regression (T-011b review round 1): valid
    /// timestamps before the 1582-10-15 calendar cutover must resolve to
    /// the proleptic instant, not the one `Calendar(identifier:
    /// .gregorian)` produces by treating the pre-cutover date as Julian.
    ///
    /// The expected instants are computed independently of the parser:
    /// 1500-03-01 is 171,605 days before 1970-01-01 in the proleptic
    /// Gregorian calendar (470 years × 365 days + 114 leap days − 59 days
    /// from January 1 to March 1), so midnight UTC is
    /// −171,605 × 86,400 = −14,826,672,000 seconds since the epoch.
    @Test func resolvesPreCutoverDatesAsProlepticGregorian() throws {
        let epochSeconds: Double = -14_826_672_000

        // The regression is not vacuous: Foundation's default Gregorian
        // calendar resolves the same components ten days late, which is
        // exactly the shift the proleptic conversion removes.
        var shifted = DateComponents()
        shifted.year = 1500
        shifted.month = 3
        shifted.day = 1
        shifted.timeZone = TimeZone(identifier: "UTC")
        let foundationDate = try #require(
            Calendar(identifier: .gregorian).date(from: shifted))
        #expect(foundationDate.timeIntervalSince1970 - epochSeconds == 10 * 86_400,
                "expected the Foundation calendar to be ten days late as a baseline")

        for (stamp, fraction) in [("1500-03-01T00:00:00Z", 0.0),
                                  ("1500-03-01T00:00:00.25Z", 0.25)] {
            let expected = epochSeconds + fraction
            assertSameInstant(try decodeUpdatedAt(stamp),
                              Date(timeIntervalSince1970: expected),
                              "updatedAt \(stamp)")
            assertSameInstant(try decodeLookedUpAt(stamp),
                              Date(timeIntervalSince1970: expected),
                              "lookedUpAt \(stamp)")
        }
    }

    /// Calendar validity still holds: an impossible date is rejected rather
    /// than normalized (the `format: date-time` half of the contract check).
    @Test func rejectsImpossibleCalendarDates() throws {
        for stamp in ["2026-02-30T09:00:00Z",
                      "2026-13-01T09:00:00Z",
                      "2026-12-11T24:00:00Z",
                      "2026-12-11T09:60:00Z",
                      "2026-12-11T09:00:60Z"] {
            #expect(throws: DecodingError.self) { _ = try decodeUpdatedAt(stamp) }
            #expect(throws: DecodingError.self) { _ = try decodeLookedUpAt(stamp) }
        }
        // February 29 on a leap year is valid; on a non-leap year it is not.
        #expect(throws: Never.self) {
            _ = try decodeUpdatedAt("2024-02-29T09:00:00.5Z")
        }
        #expect(throws: DecodingError.self) {
            _ = try decodeUpdatedAt("2026-02-29T09:00:00.5Z")
        }
    }
}