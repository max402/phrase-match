package dev.phrasematch.android.history

import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.util.UUID

// Everything the history surface shows at one moment, in one immutable value
// (GH-83, part of #58).
//
// The screen has three independent sources and no single field can stand for
// all of them:
//
// - the two *lists*, kept apart because Room keeps them apart: device history
//   (what this device submitted, its own rows, never merged with the server's)
//   and the cached server history (what `GET /history` answered for this scope,
//   kept as the server returned it — the original decimal ids, spellings and
//   `lookedUpAt`, never renumbered and never folded into device history). Both
//   are the store's own flows, so each field is simply the newest list the
//   store published for this scope; a refresh of the server list merges a
//   downloaded page into the cache and the merged rows arrive here through that
//   flow, not as a value the view model built by hand.
// - [scope] says which list the user is looking at. It defaults to DEVICE and
//   only opening SERVER ever talks to the backend.
// - the *selection*, which is orthogonal to both lists and to the scope: the
//   card the user tapped, shown at its newest cached revision the instant the
//   row is tapped and refreshed to the current revision only when the network is
//   there. It is a card id and a card, not a list row, because reopening an
//   entry shows the card it points to *now*, not the revision the entry was
//   created against.
//
// The three booleans are three different in-flights, deliberately not collapsed:
// a first page ([loading]), a later page ([loadingMore]) and a selected card
// ([loadingCard]) fail and retry independently, and [hasMore] belongs to the
// server list alone. The two failures are kept apart for the same reason:
// [listFailure] is the server list's verdict, [cardFailure] the selection's, and
// a card that failed to load beside a list that loaded is one screen state, not a
// contradiction. [offline] is the device's connectivity as the monitor last
// reported it — a fact about the device, not the outcome of any request.
//
// One `data class` on purpose: a merged page arriving, a selection landing from
// cache and a card fetch failing beside that selection are each one change to
// render, and a test can assert a whole screen instead of picking its fields
// apart.

/** Which history a [HistoryScreenState] is showing, and therefore whether
 *  opening it may reach the backend at all. */
enum class HistoryScope {
    /** What this device submitted, read from its own store. Opening it never
     *  sends a request. */
    DEVICE,

    /** The server's history for this scope, cached by Room. Opening it online
     *  fetches the first page; offline it stays readable from the cache. */
    SERVER,
}

/** One complete history screen. */
data class HistoryScreenState(
    /** The list the user is on. Defaults to this device's own history. */
    val scope: HistoryScope = HistoryScope.DEVICE,

    /** The device's own submissions, oldest first — the store's device
     *  history verbatim, one row per completed lookup with repeats included.
     *  Refreshing or opening the server list never adds to it. */
    val deviceRows: List<DeviceHistoryEntry> = emptyList(),

    /** The cached server history for this scope, newest first — every page a
     *  refresh or a later-page request merged into the cache, each row keeping
     *  its own id, phrase, source language and time exactly as the wire carried
     *  them. A row whose card snapshot is uncached appears here all the same. */
    val serverRows: List<HistoryItem> = emptyList(),

    /** The id of the card the user selected, or null when nothing is selected. */
    val selectedId: UUID? = null,

    /** The selected card at its newest cached revision: this scope's snapshot
     *  shown the instant the row is tapped, then held at the highest revision
     *  the cache has seen for it. Null when the selection has no snapshot yet —
     *  a selection that has never been cached, while its first fetch runs. */
    val selectedCard: CardEnvelope? = null,

    /** A server first-page refresh is in flight. False for a device open,
     *  which runs no request. */
    val loading: Boolean = false,

    /** A later server page is in flight. */
    val loadingMore: Boolean = false,

    /** A fetch of the selected card's current revision is in flight. False
     *  offline, where selecting a row reads the cache and sends nothing. */
    val loadingCard: Boolean = false,

    /** The server list offers another page. It mirrors the last page's
     *  `nextBefore` and is false while no server list is loaded, on a device
     *  open, and once the server has returned a null cursor. */
    val hasMore: Boolean = false,

    /** The device has no usable network, as the connectivity monitor last
     *  reported. It decides whether an action may reach the backend; a
     *  transport failure a request actually hit is a [listFailure] or a
     *  [cardFailure], not this flag. */
    val offline: Boolean = false,

    /** The server list's verdict, when its last page failed. A failed page
     *  keeps the rows already cached, so this reads beside them rather than
     *  instead of them, and a retry re-requests the cursor it preserved. */
    val listFailure: MobileFailure? = null,

    /** The selection's verdict, when its card fetch failed. The newest cached
     *  snapshot stays visible beside it. */
    val cardFailure: MobileFailure? = null,
)
