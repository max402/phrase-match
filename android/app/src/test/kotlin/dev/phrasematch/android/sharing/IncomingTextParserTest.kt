package dev.phrasematch.android.sharing

import android.content.Intent
import dev.phrasematch.android.contract.PhraseKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-58.11 (issue #85), the parser half: every accepted and rejected input
 * shape a hand-off from another app can have, proved as pure JVM facts on
 * [IncomingTextParser] — no `Context`, no instrumentation, no `Intent` object,
 * just the values an activity reads out of one.
 *
 * The criteria this suite pins here are AC1–AC5 and AC7 at the level where
 * their rules actually live: which action maps to which source (AC1, AC2), what
 * a styled `CharSequence` becomes (AC3), one value represented twice counting
 * as one item (AC4), and attachments, URI-only hand-offs, several independent
 * items and non-`text/plain` types being refused (AC5). AC7's rule is pinned by
 * the pair each awkward-text case asserts: the parser *accepts* the text, and
 * `PhraseKey.isValid` — the one admission check a submission goes through,
 * shared with the typed path — refuses it. `TextLookupActivityTest` proves the
 * same shapes through two real `Intent`s and a real activity.
 *
 * Every example is the ticket's own wording where it has wording: the share is
 * `копаться в грязном белье`, the selected text is `делать из мухи слона`.
 */
class IncomingTextParserTest {

    // ---- AC1, AC2: each action is read, and read as itself ------------------

    @Test
    fun shareActionDeliversItsExtraTextAsAShareHandOff() {
        val result = IncomingTextParser.parse(
            action = Intent.ACTION_SEND,
            mimeType = PLAIN_TEXT,
            text = SHARE_PHRASE,
            hasAttachments = false,
            itemCount = 1,
        )

        assertEquals(
            IncomingText(phrase = SHARE_PHRASE, source = IncomingTextSource.SHARE),
            result.getOrThrow(),
        )
    }

    @Test
    fun processTextActionDeliversItsExtraTextAsASelectionHandOff() {
        val result = IncomingTextParser.parse(
            action = Intent.ACTION_PROCESS_TEXT,
            mimeType = PLAIN_TEXT,
            text = SELECTED_PHRASE,
            hasAttachments = false,
            itemCount = 1,
        )

        assertEquals(
            IncomingText(phrase = SELECTED_PHRASE, source = IncomingTextSource.PROCESS_TEXT),
            result.getOrThrow(),
        )
    }

    @Test
    fun theTwoActionsDoNotDeliverEachOtherSources() {
        val share = parse(Intent.ACTION_SEND, SHARE_PHRASE).getOrThrow()
        val selection = parse(Intent.ACTION_PROCESS_TEXT, SELECTED_PHRASE).getOrThrow()

        assertEquals(IncomingTextSource.SHARE, share.source)
        assertEquals(IncomingTextSource.PROCESS_TEXT, selection.source)
        assertNotEquals(share.source, selection.source)
    }

    // ---- AC3: a styled CharSequence becomes its literal plain text ----------

    /** A styled hand-off: the platform hands over a `CharSequence` that carries
     *  presentation alongside the very characters the writer selected — a real
     *  one is an `android.text.SpannedString`, whose spans survive the Intent
     *  parcel. This stands in for it on the JVM, where the platform's spanned
     *  types are unmockable stubs. */
    private class StylizedText(
        val plainText: String,
        /** The half-open range another app marked up, recorded to prove the
         *  span exists and is not what the phrase is made of. */
        val marked: IntRange,
    ) : CharSequence {

        override val length: Int
            get() = plainText.length

        override fun get(index: Int): Char = plainText[index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            plainText.subSequence(startIndex, endIndex)

        /** Spans describe how the text looks. The phrase is its characters. */
        override fun toString(): String = plainText
    }

    @Test
    fun aStyledCharSequenceBecomesItsLiteralPlainText() {
        val styled = StylizedText(plainText = SELECTED_PHRASE, marked = 0..5)

        val phrase = parse(Intent.ACTION_PROCESS_TEXT, styled).getOrThrow().phrase

        assertEquals(SELECTED_PHRASE, phrase)
        assertEquals(SELECTED_PHRASE.length, phrase.length)
        assertTrue("the marked range must really mark something", styled.marked.first < styled.marked.last)
        assertEquals(SELECTED_PHRASE, styled.toString())
    }

    @Test
    fun acceptedTextIsNeverTrimmedNormalizedOrCaseFolded() {
        val cases = listOf(
            "  делать из мухи слона  ",
            "Делать Из Мухи Слона",
            "Ёж в тумане",
            "делать   из   мухи   слона",
            "копаться в грязном белье ",
        )

        for (text in cases) {
            val phrase = parse(Intent.ACTION_SEND, text).getOrThrow().phrase

            assertEquals("text must arrive exactly as it was supplied", text, phrase)
            assertNotEquals(
                "a normalized phrase would be a different submission than the one shared: $text",
                text,
                PhraseKey.normalize(text),
            )
        }
    }

    // ---- AC7: awkward text belongs to the phrase rule, not to the entry point --

    @Test
    fun blankOverlongAndControlTextArriveForTheMainLookupValidation() {
        val awkward = listOf(
            "   ",
            "",
            "а\u0007б",
            "а\u0085б",
            "я".repeat(PhraseKey.MAX_PHRASE_CODE_POINTS + 1),
        )

        for (text in awkward) {
            val delivered = parse(Intent.ACTION_SEND, text)

            assertTrue("the parser must hand \"$text\" to the field", delivered.isSuccess)
            assertEquals(text, delivered.getOrThrow().phrase)
            assertFalse(
                "the shared phrase rule must be the one refusing \"$text\"",
                PhraseKey.isValid(text),
            )
        }

        // And the shape the rule does accept, so the pair above is a split
        // rather than an unconditional refusal of everything.
        assertTrue(PhraseKey.isValid(SELECTED_PHRASE))
        assertEquals(SELECTED_PHRASE, parse(Intent.ACTION_SEND, SELECTED_PHRASE).getOrThrow().phrase)
    }

    // ---- AC4: one value in two representations is one item -------------------

    @Test
    fun oneExtraPlusItsIdenticalClipRepresentationIsOneItem() {
        // The platform writes a shared value into the extra *and* into
        // ClipData, so `TextLookupActivity` counts that pair as the single
        // item it is — which is what reaches this parser as itemCount 1.
        val result = IncomingTextParser.parse(
            action = Intent.ACTION_SEND,
            mimeType = PLAIN_TEXT,
            text = SHARE_PHRASE,
            hasAttachments = false,
            itemCount = 1,
        )

        assertEquals(SHARE_PHRASE, result.getOrThrow().phrase)
    }

    // ---- AC5: what is refused, and refused for what -------------------------

    @Test
    fun severalIndependentItemsAreRefused() {
        for (itemCount in listOf(2, 3)) {
            assertEquals(
                IncomingTextRejection.MULTIPLE_ITEMS,
                rejectionOf(
                    IncomingTextParser.parse(
                        action = Intent.ACTION_SEND,
                        mimeType = PLAIN_TEXT,
                        text = SHARE_PHRASE,
                        hasAttachments = false,
                        itemCount = itemCount,
                    ),
                ),
            )
        }
    }

    @Test
    fun attachmentsAndUriOnlyHandOffsAreRefused() {
        // Both arrive to the activity the same way: something that is not plain
        // text came along, whether it is an EXTRA_STREAM attachment or a clip
        // item whose only content is a URI the app would have to open.
        val attached = IncomingTextParser.parse(
            action = Intent.ACTION_SEND,
            mimeType = PLAIN_TEXT,
            text = SHARE_PHRASE,
            hasAttachments = true,
            itemCount = 1,
        )
        assertEquals(IncomingTextRejection.NOT_PLAIN_TEXT, rejectionOf(attached))

        // A URI-only hand-off carries no text at all. It is still refused as
        // not-plain-text rather than as missing text, because "share plain
        // text" is the answer a link share needs.
        val uriOnly = IncomingTextParser.parse(
            action = Intent.ACTION_SEND,
            mimeType = PLAIN_TEXT,
            text = null,
            hasAttachments = true,
            itemCount = 1,
        )
        assertEquals(IncomingTextRejection.NOT_PLAIN_TEXT, rejectionOf(uriOnly))
    }

    @Test
    fun unsupportedMimeTypesAreRefused() {
        for (mimeType in listOf(null, "image/png", "text/html", "application/json", "text/", "")) {
            assertEquals(
                "refused for the wrong reason: $mimeType",
                IncomingTextRejection.UNSUPPORTED_MIME_TYPE,
                rejectionOf(parse(Intent.ACTION_SEND, SHARE_PHRASE, mimeType = mimeType)),
            )
        }
    }

    @Test
    fun thePlainTextTypeIsAcceptedWhateverShapeItArrivesIn() {
        for (mimeType in listOf("text/plain", "Text/Plain", "TEXT/PLAIN", " text/plain ", "text/plain;charset=utf-8")) {
            val result = IncomingTextParser.parse(
                action = Intent.ACTION_PROCESS_TEXT,
                mimeType = mimeType,
                text = SELECTED_PHRASE,
                hasAttachments = false,
                itemCount = 1,
            )

            assertEquals("accepted for the wrong reason: $mimeType", SELECTED_PHRASE, result.getOrThrow().phrase)
        }
    }

    @Test
    fun missingTextIsRefused() {
        assertEquals(
            IncomingTextRejection.MISSING_TEXT,
            rejectionOf(parse(Intent.ACTION_SEND, null as CharSequence?)),
        )
        assertEquals(
            IncomingTextRejection.MISSING_TEXT,
            rejectionOf(
                IncomingTextParser.parse(
                    action = Intent.ACTION_PROCESS_TEXT,
                    mimeType = PLAIN_TEXT,
                    text = SELECTED_PHRASE,
                    hasAttachments = false,
                    itemCount = 0,
                ),
            ),
        )
    }

    @Test
    fun unsupportedActionsAreRefused() {
        for (action in listOf(null, "", "android.intent.action.VIEW", "android.intent.action.SENDTO", "text/plain")) {
            assertEquals(
                "refused for the wrong reason: $action",
                IncomingTextRejection.UNSUPPORTED_ACTION,
                rejectionOf(
                    IncomingTextParser.parse(
                        action = action,
                        mimeType = PLAIN_TEXT,
                        text = SHARE_PHRASE,
                        hasAttachments = false,
                        itemCount = 1,
                    ),
                ),
            )
        }
    }

    // ---- the refusal order, which decides what the writer is told ------------

    @Test
    fun structuralProblemsOutrankMissingContent() {
        // An unsupported action is not a lookup problem at all, so it is named
        // first however the rest of the hand-off looks.
        assertEquals(
            IncomingTextRejection.UNSUPPORTED_ACTION,
            rejectionOf(
                IncomingTextParser.parse(
                    action = "android.intent.action.VIEW",
                    mimeType = "image/png",
                    text = null,
                    hasAttachments = true,
                    itemCount = 4,
                ),
            ),
        )
        // A non-text type is refused before anything about its contents.
        assertEquals(
            IncomingTextRejection.UNSUPPORTED_MIME_TYPE,
            rejectionOf(
                IncomingTextParser.parse(
                    action = Intent.ACTION_SEND,
                    mimeType = "image/png",
                    text = SHARE_PHRASE,
                    hasAttachments = true,
                    itemCount = 3,
                ),
            ),
        )
        // Several independent items are answered before "there is no text", so a
        // hand-off that carried a list of them is told to share one phrase
        // rather than that it carried nothing.
        assertEquals(
            IncomingTextRejection.MULTIPLE_ITEMS,
            rejectionOf(
                IncomingTextParser.parse(
                    action = Intent.ACTION_SEND,
                    mimeType = PLAIN_TEXT,
                    text = null,
                    hasAttachments = false,
                    itemCount = 2,
                ),
            ),
        )
        // And an attachment outranks both: a share with a file on it is a file
        // share whatever else it carried, and "share plain text" is the answer.
        assertEquals(
            IncomingTextRejection.NOT_PLAIN_TEXT,
            rejectionOf(
                IncomingTextParser.parse(
                    action = Intent.ACTION_SEND,
                    mimeType = PLAIN_TEXT,
                    text = null,
                    hasAttachments = true,
                    itemCount = 2,
                ),
            ),
        )
    }

    // ---- privacy: a refusal says the situation, never the selection ----------

    @Test
    fun aRefusalNeverCarriesTheSharedText() {
        val secret = "секретный отчёт — https://example.invalid/private?token=abc"

        val refused = IncomingTextParser.parse(
            action = Intent.ACTION_SEND,
            mimeType = "image/png",
            text = secret,
            hasAttachments = true,
            itemCount = 2,
        )

        val message = rejectionOf(refused)
        assertEquals(IncomingTextRejection.UNSUPPORTED_MIME_TYPE, message)

        val carried = (refused.exceptionOrNull() as IncomingTextRejectedException).let {
            "${it.message} ${it.rejection}"
        }
        assertFalse("a refusal must not repeat another app's text: $carried", carried.contains(secret))
        assertFalse("a refusal must not echo even part of it: $carried", carried.contains("секретный"))
        assertFalse("a refusal must not echo the link either: $carried", carried.contains("token=abc"))
    }

    // ---- helpers --------------------------------------------------------------

    private fun parse(
        action: String?,
        text: CharSequence?,
        mimeType: String? = PLAIN_TEXT,
    ): Result<IncomingText> = IncomingTextParser.parse(
        action = action,
        mimeType = mimeType,
        text = text,
        hasAttachments = false,
        itemCount = 1,
    )

    private fun rejectionOf(result: Result<IncomingText>): IncomingTextRejection {
        val failure = result.exceptionOrNull()
        assertTrue("expected a refusal, got ${result.getOrNull()}", failure is IncomingTextRejectedException)
        return (failure as IncomingTextRejectedException).rejection
    }

    private companion object {
        const val PLAIN_TEXT = "text/plain"
        const val SHARE_PHRASE = "копаться в грязном белье"
        const val SELECTED_PHRASE = "делать из мухи слона"
    }
}
