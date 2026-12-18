package app.phrasematch.domain

import java.text.Normalizer
import java.util.Locale

/**
 * The canonical phrase normalization from poc-plan §3, and the text rules that
 * go with it. One implementation for keys, duplicate detection, and source
 * equality, so storage, provider, and HTTP tasks cannot drift apart.
 *
 * Steps, in order: Unicode NFC, collapse every run of Unicode `White_Space` to
 * a single U+0020, trim the ASCII spaces that collapsing leaves at the ends,
 * lowercase with `Locale.ROOT`, then NFC again. Punctuation, accents, and
 * distinctions such as Russian е/ё survive; case and incidental whitespace do
 * not.
 *
 * The second NFC pass is not a repeat of the first: lowercasing can leave a
 * combining sequence apart where composition is only defined on the lowercase
 * letters. Uppercase `J` + U+030C caron has no composed uppercase form, so the
 * first NFC leaves it as two code points and lowercasing yields `j` + U+030C;
 * only the final NFC composes it to U+01F0. Without that last pass the same
 * search would key differently depending on which spelling was submitted, and
 * normalization would not be idempotent.
 *
 * The whitespace class is Unicode `White_Space`, not Java's
 * [Character.isWhitespace] and not the regex `\s`: Java's class misses
 * NO-BREAK SPACE (U+00A0) and FIGURE SPACE (U+2007) and counts IDEOGRAPHIC
 * SPACE inconsistently, while `\s` never leaves ASCII at all. `White_Space`
 * is exactly the set the shared contract tests pin in JavaScript
 * (`\p{White_Space}`): U+0085 NEL collapses like any space, while U+FEFF and
 * U+200B ZWSP are not whitespace and stay.
 */
object PhraseNormalization {
    private const val SPACE = " "

    private val UNICODE_WHITESPACE_RUN = Regex("\\p{IsWhite_Space}+")

    private val CONTROL_CHARACTER = Regex("\\p{IsCc}")

    /**
     * Normalizes [value] to the comparison form above. Idempotent — the final
     * NFC pass recomposes whatever lowercasing left decomposed, so the result
     * re-normalizes to itself. A whitespace-only input becomes the empty
     * string, which is what makes "empty after normalization" a rejection.
     */
    fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFC)
            .replace(UNICODE_WHITESPACE_RUN, SPACE)
            .trim(SPACE[0])
            .lowercase(Locale.ROOT)
            .let { Normalizer.normalize(it, Normalizer.Form.NFC) }

    /**
     * True when [value] contains a Unicode control character: category `Cc`
     * (C0, DEL, and C1, which includes U+0085 NEL). Single-line fields —
     * request phrases and every card text field — may not contain one, per
     * poc-plan §3. The check is separate from normalization on purpose:
     * `normalize("a\u0085b") == "a b"` because NEL is `White_Space`, yet a
     * field holding NEL is still rejected as a control-character field.
     */
    fun hasControlCharacter(value: String): Boolean = CONTROL_CHARACTER.containsMatchIn(value)

    /**
     * The length in Unicode code points — the unit JSON length limits mean
     * ("above 160 Unicode characters", §4). [String.length] counts UTF-16
     * code units and over-counts any character outside the basic plane.
     */
    fun codePointLength(value: String): Int = value.codePointCount(0, value.length)
}
