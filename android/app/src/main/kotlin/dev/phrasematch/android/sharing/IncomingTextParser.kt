package dev.phrasematch.android.sharing

import android.content.Intent

// The decision an incoming hand-off adds up to (GH-58.11, issue #85).
//
// [IncomingTextParser] is the whole *decision* about a hand-off, taken from
// values an activity read out of its Intent: the action, the MIME type, the
// text of the extra that action names, whether anything non-text came with it,
// and how many independent items arrived. The values are the activity's
// business because only an `Intent` and a `ClipData` know them; the rules are
// this object's business because they are what the acceptance criteria state,
// and a JVM test should pin them without an instrumentation run. So nothing
// here touches a `Context`, a `Uri` or a content provider: `Intent` is
// referenced for its action-name constants alone, and every one of those is a
// compile-time constant the mockable platform jar inlines.
//
// ## Why the checks run in this order
//
// Structural questions first, content questions last: what kind of hand-off is
// this (`action`, `mimeType`), does it carry something that is not text at all
// (`hasAttachments`), does it carry more than one thing (`itemCount`), and only
// then whether the text it carries is there. A share that is both attached and
// text-less is a *file* share, and "share plain text" is the useful answer, not
// "there was no text". A blank text is never a structural problem, so it is not
// refused here at all.
//
// ## What is not a rejection
//
// Blank text, text over `PhraseKey.MAX_PHRASE_CODE_POINTS`, and text carrying a
// control character all come back as a success. That is not laxness: those are
// the three shapes the *phrase* rule refuses, and they are refused by the very
// admission check the typed path runs (`PhraseKey.isValid` inside
// `LookupViewModel.submit`) with the very same message, at submission — after
// the writer has seen what arrived and can fix it in the field. A second,
// stricter rule at the entry point would give the same text two different
// verdicts depending on which door it came through.

/** Refusal [IncomingTextParser] reports for a hand-off it cannot look up.
 *
 *  [rejection] is the only thing this carries: [Throwable.message] is the
 *  rejection's own name, so the shared text cannot ride into a log or a
 *  diagnostic attached to the failure. The activity maps [rejection] to a
 *  string resource for the screen. */
class IncomingTextRejectedException(
    val rejection: IncomingTextRejection,
) : Exception(rejection.name)

/** Turns the shape of one incoming hand-off into the text to look up, or the
 *  reason there is none.
 *
 *  Pure: the same values always produce the same answer, with no `Context`, no
 *  I/O and no dereferenced URI. */
object IncomingTextParser {

    /** The only MIME type both entry points accept. MIME types are
     *  case-insensitive and may carry parameters, so the comparison takes the
     *  bare `type/subtype` — which is what the two manifest filters match on
     *  too. */
    private const val PLAIN_TEXT_MIME_TYPE = "text/plain"

    /** Decide one hand-off.
     *
     *  @param action the intent's action: [Intent.ACTION_SEND] or
     *      [Intent.ACTION_PROCESS_TEXT]; anything else has no contract here.
     *  @param mimeType the intent's MIME type, which both filters require to be
     *      `text/plain`.
     *  @param text the text of the extra this action names — `EXTRA_TEXT` for a
     *      share, `EXTRA_PROCESS_TEXT` for a text-selection — as the caller
     *      supplied it. A styled `CharSequence` is read to its literal plain
     *      text: spans describe presentation, and the phrase is the characters.
     *      Nothing is trimmed or rewritten.
     *  @param hasAttachments true when the hand-off carries something that is
     *      not plain text: an [Intent.EXTRA_STREAM] attachment or a `ClipData`
     *      item with a URI or an embedded intent and no plain-text
     *      representation.
     *  @param itemCount how many *independent* pieces of text arrived. One
     *      extra plus the identical plain-text `ClipData` representation of the
     *      same value is one item, because the platform puts the shared text in
     *      both places; several `ClipData` items holding different values are
     *      several items. */
    fun parse(
        action: String?,
        mimeType: String?,
        text: CharSequence?,
        hasAttachments: Boolean,
        itemCount: Int,
    ): Result<IncomingText> {
        val source = when (action) {
            Intent.ACTION_SEND -> IncomingTextSource.SHARE
            Intent.ACTION_PROCESS_TEXT -> IncomingTextSource.PROCESS_TEXT
            else -> return reject(IncomingTextRejection.UNSUPPORTED_ACTION)
        }

        if (mimeType?.substringBefore(';')?.trim()?.lowercase() != PLAIN_TEXT_MIME_TYPE) {
            return reject(IncomingTextRejection.UNSUPPORTED_MIME_TYPE)
        }

        if (hasAttachments) return reject(IncomingTextRejection.NOT_PLAIN_TEXT)

        if (itemCount > 1) return reject(IncomingTextRejection.MULTIPLE_ITEMS)

        // A null text is no text at all; an empty or blank one is text the
        // phrase rule will refuse, and the field shows it so the writer can see
        // that and change it.
        if (text == null || itemCount < 1) return reject(IncomingTextRejection.MISSING_TEXT)

        return Result.success(IncomingText(phrase = text.toString(), source = source))
    }

    private fun reject(rejection: IncomingTextRejection): Result<IncomingText> =
        Result.failure(IncomingTextRejectedException(rejection))
}
