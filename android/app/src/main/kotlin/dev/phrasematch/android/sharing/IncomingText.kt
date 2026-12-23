package dev.phrasematch.android.sharing

// The text another app handed this one, and the shape of a refusal (GH-58.11,
// issue #85).
//
// Android reaches this app from two platform entry points — the Share sheet
// (`ACTION_SEND`) and the text-selection menu (`ACTION_PROCESS_TEXT`) — and
// both arrive as an `Intent`: an action, a MIME type, the text in an extra of
// the action's own name, and a `ClipData` that often carries the *same* text a
// second time. What the compact lookup screen needs is neither the Intent nor
// the extras but the one decision they add up to: the text to put in the field,
// and — when there is none — which of a handful of situations this is, so the
// screen can name it.
//
// [IncomingText] is that decision's success half, and it is deliberately a
// plain [String]: the phrase travels to the same editable field and the same
// admission rule (`PhraseKey.isValid`, applied by `LookupViewModel.submit`) as
// text the writer typed themselves. Nothing here trims, normalizes, case-folds
// or otherwise improves the text on the way in. A hand-off that arrives blank,
// over the 160-code-point limit, or carrying a control character is a *valid
// hand-off* whose lookup is refused by the shared phrase rule, in the same
// words the typed path uses, and that distinction is what keeps the two entry
// points telling one consistent story.
//
// Privacy follows the rule the rest of the app already keeps for user-supplied
// text that could carry anything: a refusal names the situation only, never the
// text, so a rejected share cannot leak another app's selection into a screen
// or a log.

/** Which platform entry point an incoming piece of text came from. */
enum class IncomingTextSource {
    /** The Share sheet: `ACTION_SEND`, whose text is `Intent.EXTRA_TEXT`. */
    SHARE,

    /** The text-selection menu: `ACTION_PROCESS_TEXT`, whose text is
     *  `Intent.EXTRA_PROCESS_TEXT`. */
    PROCESS_TEXT,
}

/** One piece of plain text another app handed this one to look up.
 *
 *  [phrase] is the text **exactly as it arrived** — [IncomingTextParser] reads
 *  a supplied `CharSequence` to its literal plain text and changes nothing
 *  else, so the spelling, spacing and case the writer selected are what the
 *  field shows and what an explicit submission sends.
 *
 *  [source] says which extra the text came from. The screen renders one screen
 *  for both entry points — the difference that matters, that a
 *  `PROCESS_TEXT` caller may be read-only, is handled by never returning a
 *  result at all — so this is the hand-off's provenance, kept for the host's
 *  and the tests' use rather than for display. */
data class IncomingText(val phrase: String, val source: IncomingTextSource)

/** Why an incoming intent carried nothing this app may look up.
 *
 *  Every value maps to exactly one string resource, which is how a malformed
 *  hand-off is surfaced: the activity hands the resource id to the screen and
 *  the shared text itself appears nowhere in the message. */
enum class IncomingTextRejection {
    /** No text arrived in the extra this action names — a URI-only hand-off
     *  whose plain-text representation is absent gets this when it carries no
     *  attachment either, because there is nothing here to read. */
    MISSING_TEXT,

    /** The hand-off carries something that is not plain text: an
     *  `Intent.EXTRA_STREAM` attachment, or a `ClipData` item with only a
     *  `content://` URI or an embedded intent and no plain-text
     *  representation. This app never dereferences an incoming URI, so it
     *  refuses such a hand-off rather than opening a provider it knows nothing
     *  about. */
    NOT_PLAIN_TEXT,

    /** More than one independent piece of text arrived — several `ClipData`
     *  items that are not one text value's two representations — and a compact
     *  lookup of a single phrase cannot pick among them. */
    MULTIPLE_ITEMS,

    /** The action is neither `ACTION_SEND` nor `ACTION_PROCESS_TEXT`, so this
     *  app has no contract for what the intent is asking for. */
    UNSUPPORTED_ACTION,

    /** The MIME type is not `text/plain`. Both registered intent filters accept
     *  `text/plain` only, so this reaches the screen only through a hand-off
     *  that named this activity directly. */
    UNSUPPORTED_MIME_TYPE,

    /** The extras bundle could not be read at all — the usual cause being a
     *  Parcelable another app put in it that this class loader cannot resolve.
     *  Reading extras and `ClipData` is wrapped for exactly this case: the
     *  classic share-target crash is a `BadParcelableException` thrown on the
     *  first extra read, and a refusal the user can act on beats a crash. */
    UNREADABLE_INTENT,
}
