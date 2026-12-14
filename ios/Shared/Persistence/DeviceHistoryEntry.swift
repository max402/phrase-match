import Foundation

/// One lookup this device saw complete: the row the local device-history list
/// shows, mirroring a `lookup_history` row (ADR 0001 item 10).
///
/// `phrase` is the text **as submitted** — display form, case and spelling
/// preserved, not the normalized key the cache is addressed by — because the
/// writer recognises what they typed, and because two submissions that
/// normalize alike are two separate lookups. The store keeps the submitted
/// bytes, so `е\u{0308}ж` and `ёж` stay distinguishable rows even though Swift
/// calls those two strings equal.
///
/// `cardID` is the card the lookup resolved to. It is kept as the backend named
/// it, and a device entry outliving its snapshot (a later equivalent card
/// taking the same cache slot) is allowed: the entry is a record of the
/// submission, and the snapshot is a separate collection.
struct DeviceHistoryEntry: Sendable, Equatable {
    let id: UUID
    let cardID: UUID
    let phrase: String
    let completedAt: Date
}
