package dev.phrasematch.android.contract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-58/4: the phrase normalization mirrored from the backend's
 * PhraseNormalization, proved against the vectors GH-57.1/GH-60 pinned in
 * `contract/fixtures/mobile/normalization.json` — every original vector must
 * pass — plus the rule mechanics the vectors do not name: code-point
 * counting, the Cc control class, the final-NFC recomposition, and the
 * admission order (raw code-point count and control characters before
 * normalized emptiness).
 */
class PhraseKeyTest {

    // ---- AC1: every original normalization vector passes ------------------

    @Test
    fun everyOriginalNormalizationVectorPasses() {
        val cases = Json.parseToJsonElement(FixtureLoader.text("mobile/normalization.json")).jsonArray
        assertTrue("the pinned vector file must not be empty", cases.isNotEmpty())

        val ids = mutableSetOf<String>()
        for (element in cases) {
            val obj = element.jsonObject
            val id = obj.getValue("id").jsonPrimitive.content
            assertTrue("duplicate vector id: $id", ids.add(id))
            val input = obj.getValue("input").jsonPrimitive.content
            val normalized = obj.getValue("normalized").jsonPrimitive.content
            val valid = obj.getValue("valid").jsonPrimitive.content.toBoolean()

            assertEquals(
                "case \"$id\": normalize(input) must equal the pinned normalized form",
                normalized,
                PhraseKey.normalize(input),
            )
            assertEquals(
                "case \"$id\": the normalized form must be a fixed point of normalization",
                normalized,
                PhraseKey.normalize(normalized),
            )
            assertEquals(
                "case \"$id\": isValid must match the pinned validity",
                valid,
                PhraseKey.isValid(input),
            )
        }

        // The whole pinned set is exercised, not just the vectors that pass
        // by accident: the file ships exactly the ids GH-57.1 requires
        // (NBSP, combining characters, punctuation, е versus ё, controls,
        // blank input and both length boundaries).
        assertEquals(
            setOf(
                "nbsp",
                "combining-diaeresis",
                "e-and-yo-distinct",
                "e-not-folded-to-yo",
                "punctuation-preserved",
                "control-newline",
                "control-nel",
                "whitespace-only",
                "empty-input",
                "length-160-valid",
                "length-161-invalid",
            ),
            ids,
        )
    }

    // ---- The ticket's worked example ---------------------------------------

    @Test
    fun newlinePhraseNormalizesToASpaceAndStaysInvalid() {
        // "а\nб" → normalize to "а б" and isValid=false: the newline is both
        // White_Space (so it collapses) and a Cc control (so the field is
        // rejected even though normalization leaves text).
        assertEquals("а б", PhraseKey.normalize("а\nб"))
        assertFalse(PhraseKey.isValid("а\nб"))
    }

    // ---- codePointLength ----------------------------------------------------

    @Test
    fun codePointLengthCountsCodePointsNotUtf16Units() {
        assertEquals(1, PhraseKey.codePointLength("😀"))
        assertEquals(160, PhraseKey.codePointLength("ф".repeat(158) + "😀😀"))
        assertEquals(161, PhraseKey.codePointLength("ф".repeat(158) + "😀😀" + "а"))
        // A combining sequence is two code points, not one grapheme.
        assertEquals(2, PhraseKey.codePointLength("е\u0308"))
        assertEquals(0, PhraseKey.codePointLength(""))
    }

    // ---- containsControlCharacters ------------------------------------------

    @Test
    fun controlCharacterCheckCoversCcAndOnlyCc() {
        // C0, DEL and C1 (which includes U+0085 NEL) are controls.
        assertTrue(PhraseKey.containsControlCharacters("a\nb"))
        assertTrue(PhraseKey.containsControlCharacters("a\tb"))
        assertTrue(PhraseKey.containsControlCharacters("a\u0000b"))
        assertTrue(PhraseKey.containsControlCharacters("a\u007Fb"))
        assertTrue(PhraseKey.containsControlCharacters("a\u0085b"))
        // Unicode whitespace that is *not* Cc stays: NBSP, FIGURE SPACE,
        // ZWSP, BOM, and the line/paragraph separators.
        assertFalse(PhraseKey.containsControlCharacters("a b")) // NBSP
        assertFalse(PhraseKey.containsControlCharacters("a b")) // FIGURE SPACE
        assertFalse(PhraseKey.containsControlCharacters("a​b")) // ZWSP
        assertFalse(PhraseKey.containsControlCharacters("a﻿b")) // BOM
        assertFalse(PhraseKey.containsControlCharacters("a b")) // LINE SEPARATOR
        assertFalse(PhraseKey.containsControlCharacters("абв"))
    }

    // ---- Normalization mechanics the vectors pin only indirectly ------------

    @Test
    fun whitespaceCollapsesByUnicodeWhiteSpaceAndTrimsOnlyAsciiSpaces() {
        // U+00A0 NBSP and U+2007 FIGURE SPACE collapse like any space; runs
        // collapse to a single space; the ASCII spaces collapsing leaves at
        // the ends are trimmed.
        assertEquals("делать из мухи слона", PhraseKey.normalize(" ДЕЛАТЬ из  мухи слона "))
        assertEquals("a b", PhraseKey.normalize(" a   b"))
        // U+0085 NEL collapses like any space even though it is also a
        // control character (the control rule is checked separately).
        assertEquals("a b", PhraseKey.normalize("ab"))

        // U+FEFF and U+200B are not White_Space: they survive, including at
        // the ends where ASCII trimming would otherwise reach — only the
        // ASCII space a whitespace run leaves behind is trimmed.
        assertEquals("a​", PhraseKey.normalize("a​  "))
        assertEquals("a﻿", PhraseKey.normalize("a﻿  "))
        assertEquals("﻿​ a", PhraseKey.normalize("﻿​  a"))
    }

    @Test
    fun caseAndAccentsBehaveAsThePinnedRule() {
        // Root-locale lowercasing: accents and е/ё survive, case does not.
        assertEquals("всё", PhraseKey.normalize("ВСЁ"))
        assertEquals("всё", PhraseKey.normalize("все\u0308"))
        assertNotEquals(PhraseKey.normalize("все"), PhraseKey.normalize("всё"))
        // Punctuation survives.
        assertEquals("делать из мухи слона!", PhraseKey.normalize("Делать из мухи слона!"))
        // Greek final sigma follows the ROOT tables the backend uses: the
        // word-final capital Sigma lowercases to the final form ς (U+03C2),
        // not the median σ (U+03C3).
        assertEquals("α-ς", PhraseKey.normalize("Α-Σ"))
    }

    @Test
    fun finalNfcRecomposesWhatLowercasingLeftApartAndIsIdempotent() {
        // Uppercase J + U+030C caron has no composed uppercase form, so the
        // first NFC leaves it apart and lowercasing yields j + U+030C; only
        // the final NFC composes it to U+01F0. Without that pass the result
        // would not re-normalize to itself.
        val composed = PhraseKey.normalize("J\u030C")
        assertEquals("ǰ", composed)
        assertEquals(1, PhraseKey.codePointLength(composed))
        assertEquals(composed, PhraseKey.normalize(composed))

        // Normalization is idempotent on every pinned normalized form too
        // (checked for all vectors above); spot-check a decomposed spelling.
        assertEquals("всё", PhraseKey.normalize("ВСЕ\u0308"))
    }

    // ---- isValid: the admission rule and its order --------------------------

    @Test
    fun isValidEnforcesTheAdmissionRuleAndItsOrder() {
        // Both length boundaries, measured in code points of the raw text.
        assertTrue(PhraseKey.isValid("ф".repeat(158) + "😀😀")) // 160 code points
        assertFalse(PhraseKey.isValid("ф".repeat(158) + "😀😀" + "а")) // 161
        assertFalse(PhraseKey.isValid(""))
        assertFalse(PhraseKey.isValid("    ")) // whitespace-only: blank after normalization

        // The raw code-point count is compared *before* normalized emptiness:
        // a 161-code-point phrase that normalization would shorten to 160 is
        // still refused, on its raw length.
        val longButShortenable = " " + "а".repeat(160)
        assertEquals(161, PhraseKey.codePointLength(longButShortenable))
        assertEquals(160, PhraseKey.codePointLength(PhraseKey.normalize(longButShortenable)))
        assertFalse(PhraseKey.isValid(longButShortenable))

        // And the Cc check comes before normalized emptiness as well: a field
        // holding only a control character is refused as a control field.
        assertFalse(PhraseKey.isValid(""))
        assertFalse(PhraseKey.isValid("а\nб"))
    }
}