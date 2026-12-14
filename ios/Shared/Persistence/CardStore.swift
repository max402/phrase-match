import Foundation
import PhraseMatchCore
import SQLite3

/// Everything the local store reports when it cannot do what was asked.
///
/// Two shapes only: SQLite refusing a step (`sql`, carrying SQLite's own result
/// code and its own text, so a refused unique index or an unopenable file stays
/// diagnosable), and a storage location that cannot hold the database at all
/// (`location`). The store adds no interpretation on top: the caller decides
/// whether a failure is worth surfacing to a writer, and ADR 0001 says a
/// failed local save never discards the delivered card.
enum CardStoreFailure: Error, Equatable, Sendable {
    /// SQLite refused a step. `operation` names the statement or call,
    /// `result` is SQLite's raw result code and `message` is the text SQLite
    /// returned for it (empty when SQLite had none).
    case sql(operation: String, result: Int32, message: String)

    /// The requested storage location cannot hold the database, for example a
    /// relative URL or a non-file URL. The text says what to pass instead.
    case location(String)

    /// Whether SQLite refused because of a uniqueness rule: primary key or
    /// unique index. SQLite numbers a constraint failure as its
    /// `SQLITE_CONSTRAINT` class in the low byte with the specific rule above
    /// it, and the extended codes for the individual rules are macros Swift
    /// cannot import, so the class is what a caller can test against.
    var isConstraintViolation: Bool {
        guard case let .sql(_, result, _) = self else { return false }
        return result & 0xff == SQLITE_CONSTRAINT
    }
}

extension CardStoreFailure: CustomStringConvertible {
    var description: String {
        switch self {
        case let .sql(operation, result, message):
            let detail = message.isEmpty ? "no message from SQLite" : message
            return "SQLite refused \(operation) (code \(result)): \(detail)"
        case let .location(reason):
            return "Unusable database location: \(reason)"
        }
    }
}

/// The device's own card cache and submission history for one backend scope.
///
/// Scope is the constructor's `backendKey`, never a settings string: ADR 0001
/// item 8 scopes everything the device stores by the normalized backend key, so
/// switching backends switches both collections and the two never merge. A
/// card is found by the phrase that keys it (`card(phrase:)`) or by the id the
/// backend gave it (`card(id:)`), always inside the store's scope.
///
/// What a completed lookup writes is one decision, not two:
/// `recordCompletion(card:submittedPhrase:completedAt:)` commits the guarded
/// cache snapshot and exactly one device-history row in one SQLite
/// transaction, so a completion can never leave a history row pointing at a
/// snapshot that was never written, or a snapshot whose lookup is missing from
/// history (ADR 0001, "One local transaction per completion").
protocol CardStore: Sendable {
    /// The cached snapshot for `id` in this scope, or nil when this device has
    /// never cached that card — including a card cached under another backend.
    func card(id: UUID) async throws -> CardEnvelope?

    /// The cached snapshot a lookup of `phrase` would use in this scope: the
    /// phrase is normalized with the shared rule, so every equivalent spelling
    /// finds the same snapshot, or nil when nothing is cached for it. Reading
    /// writes nothing (ADR 0001 item 10, "Reading adds nothing").
    func card(phrase: String) async throws -> CardEnvelope?

    /// Persist one completed lookup: append exactly one device-history row for
    /// `submittedPhrase` as it was submitted, and replace the cached snapshot
    /// for the card's own normalized phrase unless a snapshot of the same or a
    /// newer revision is already stored (ADR 0001 items 9 and 10). Both halves
    /// commit together; a failure rolls both back.
    ///
    /// Only a *completed* lookup is recorded, and only by the request that saw
    /// it complete: a failure, a cancellation, a retired request and every
    /// offline read leave both collections alone (ADR 0001, "Write counts"). The
    /// store does not police `submittedPhrase` — the lookup path admits it with
    /// `PhraseKey.isValid` first — because this is the layer that keeps the
    /// submitted text exactly as typed.
    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws

    /// Store `card` as this scope's snapshot for its normalized phrase,
    /// guarded the same way `recordCompletion` guards it: an older arriving
    /// revision cannot replace a newer cached snapshot (ADR 0001 item 9).
    func upsert(_ card: CardEnvelope) async throws

    /// This scope's device history: what this device submitted, oldest
    /// submitted first, with every submission in its own row and its own
    /// submitted spelling (ADR 0001 item 10 — repeats of the same phrase are
    /// separate entries, and the entry shows the phrase as submitted, never
    /// the normalized key). A display list may reverse this; the store keeps
    /// the order the submissions happened in.
    func deviceHistory() async throws -> [DeviceHistoryEntry]
}
