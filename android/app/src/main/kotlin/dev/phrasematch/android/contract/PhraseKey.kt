package dev.phrasematch.android.contract

import java.text.Normalizer
import java.util.Locale

/**
 * The canonical phrase normalization mirrored from the backend's
 * `PhraseNormalization` (poc-plan §3), pinned for both mobile clients by the
 * vectors in `contract/fixtures/mobile/normalization.json` (GH-57.1/GH-60).
 * One implementation for keys, duplicate detection, and the submission
 * admission check, so the client's phrase comparisons cannot drift from the
 * backend's rule.
 *
 * Steps, in order: Unicode NFC, collapse every run of Unicode `White_Space`
 * to a single U+0020, trim the ASCII spaces that collapsing leaves at the
 * ends, lowercase with `Locale.ROOT`, then NFC again. Punctuation, accents,
 * and distinctions such as Russian е/ё survive; case and incidental
 * whitespace do not.
 *
 * The second NFC pass is not a repeat of the first: lowercasing can leave a
 * combining sequence apart where composition is only defined on the lowercase
 * letters. Uppercase `J` + U+030C caron has no composed uppercase form, so
 * the first NFC leaves it as two code points and lowercasing yields `j` +
 * U+030C; only the final NFC composes it to U+01F0. Without that last pass
 * the same search would key differently depending on which spelling was
 * submitted, and normalization would not be idempotent.
 *
 * The whitespace class is Unicode `White_Space`, not `Character.isWhitespace`
 * or the regex `\s`: Java's class misses NO-BREAK SPACE (U+00A0) and FIGURE
 * SPACE (U+2007), while `\s` never leaves ASCII at all. U+0085 NEL collapses
 * like any space, while U+FEFF and U+200B ZWSP are not whitespace and stay.
 *
 * The class is spelled out code point by code point instead of the
 * `\p{IsWhite_Space}` / `\p{IsCc}` property prefixes: Android's regex engine
 * only learned those prefixes in API 29, while the app's minSdk is 26, and
 * on API 26–28 the prefixed patterns would throw `PatternSyntaxException`
 * during this object's initialization.
 */
object PhraseKey {

    /**
     * The longest phrase the contract admits, in Unicode code points of the
     * submitted text — the unit the schema's `maxLength` keywords and the
     * backend's `RequestValidator` measure ("above 160 Unicode characters",
     * §4). Measured on the raw submission, not the normalized form: a phrase
     * that normalization would shorten but that arrives too long is refused.
     */
    const val MAX_PHRASE_CODE_POINTS = 160

    // Unicode White_Space, enumerated: TAB–CR, SPACE, NEL, NBSP,
    // OGHAM SPACE MARK, the U+2000–U+200A spaces, LINE/PARA separators,
    // NARROW NBSP, MEDIUM NBSP, IDEOGRAPHIC SPACE.
    private val UNICODE_WHITESPACE_RUN =
        Regex("[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]+")

    private val CONTROL_CHARACTER = Regex("\\p{Cc}")

    /**
     * Normalizes [value] to the comparison form above. Idempotent — the final
     * NFC pass recomposes whatever lowercasing left decomposed, so the result
     * re-normalizes to itself. A whitespace-only input becomes the empty
     * string, which is what makes "empty after normalization" a rejection.
     */
    fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFC)
            .replace(UNICODE_WHITESPACE_RUN, " ")
            .trim(' ')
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
    fun containsControlCharacters(value: String): Boolean = CONTROL_CHARACTER.containsMatchIn(value)

    /**
     * The length in Unicode code points — the unit JSON length limits mean.
     * [String.length] counts UTF-16 code units and over-counts any character
     * outside the basic plane.
     */
    fun codePointLength(value: String): Int = value.codePointCount(0, value.length)

    /**
     * Whether [value] may be submitted or stored as a phrase, mirroring the
     * backend's admission rule that the normalization vectors pin: one to
     * [MAX_PHRASE_CODE_POINTS] code points, no Unicode control character, and
     * something left once normalized.
     *
     * The raw code-point count and the `Cc` control check are compared before
     * testing normalized emptiness, in that order, so a too-long phrase with
     * a control character is refused for its length rather than reported
     * empty — the vectors' `valid` field is exactly this answer.
     */
    fun isValid(value: String): Boolean {
        val codePoints = codePointLength(value)
        if (codePoints < 1 || codePoints > MAX_PHRASE_CODE_POINTS) return false
        if (containsControlCharacters(value)) return false
        return normalize(value).isNotEmpty()
    }
}