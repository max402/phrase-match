package dev.phrasematch.android.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.phrasematch.android.R
import dev.phrasematch.android.contract.CardContentValidator
import dev.phrasematch.android.contract.ValidationIssue
import dev.phrasematch.android.contract.WireValidation
import dev.phrasematch.android.editor.CODE_PAYLOAD_TOO_LARGE

/** The one mapping from a [ValidationIssue] to localized words (ticket #86,
 *  GH-58/12): [messageId] for the code's sentence and [fieldDescription] for
 *  the indexed field path inside it.
 *
 *  Two rules shape both halves:
 *
 *  - Every code the app or the backend emits has its own message, including
 *    the editor's own `payload_too_large`. A code this build has never seen
 *    — the contract vocabulary can grow server-side — maps to
 *    [R.string.validation_unknown], a fixed localized sentence. Neither the
 *    raw code nor any backend prose is ever a fallback: the code is a stable
 *    token, not a message, and arbitrary provider text stays off the screen.
 *  - An indexed path (`targets[0].variants[1].phrase`) becomes a human-
 *    readable field description with **one-based** indexes and the target's
 *    localized language name — "Phrase of German variant 2". The internal
 *    path itself is never displayed. A path this build cannot parse maps to
 *    the generic "This entry" description, so even a future path shape reads
 *    as a sentence.
 *
 *  [messageId] and [fieldDescription] are pure so JVM tests can assert the
 *  mapping; [validationIssueMessage] is the composable that renders one. */
object LocalizedValidation {

    /** Where an issue's path points, in the terms the localized strings name:
     *  a description resource plus, when the template plugs them in, a
     *  language-name resource and a zero-based index (displayed one-based). */
    data class FieldDescription(
        @StringRes val resId: Int,
        @StringRes val languageResId: Int? = null,
        val index: Int? = null,
    )

    /** The localized message for one issue's code. Every message except
     *  [R.string.validation_payload_too_large] takes exactly one argument:
     *  the [fieldDescription] of the same issue, rendered through
     *  [validationIssueMessage]. */
    @StringRes
    fun messageId(issue: ValidationIssue): Int = when (issue.code) {
        CardContentValidator.CODE_REQUIRED -> R.string.validation_required
        CardContentValidator.CODE_BLANK -> R.string.validation_blank
        CardContentValidator.CODE_CONTROL_CHARACTER -> R.string.validation_control_character
        CardContentValidator.CODE_TOO_LONG -> R.string.validation_too_long
        CardContentValidator.CODE_INVALID_LANGUAGE -> R.string.validation_invalid_language
        CardContentValidator.CODE_INVALID_COUNT -> R.string.validation_invalid_count
        CardContentValidator.CODE_INVALID_ORIGIN -> R.string.validation_invalid_origin
        CardContentValidator.CODE_DUPLICATE_VARIANT -> R.string.validation_duplicate_variant
        CardContentValidator.CODE_WARNING_MATCHES_VARIANT -> R.string.validation_warning_matches_variant
        CardContentValidator.CODE_SOURCE_CHANGED -> R.string.validation_source_changed
        CardContentValidator.CODE_STRUCTURE_CHANGED -> R.string.validation_structure_changed
        CODE_PAYLOAD_TOO_LARGE -> R.string.validation_payload_too_large
        else -> R.string.validation_unknown
    }

    /** The localized, human-readable description of the field [issue]'s path
     *  points at, or the generic "This entry" description for a path this
     *  build cannot parse. */
    fun fieldDescription(issue: ValidationIssue): FieldDescription =
        parsePath(issue.path) ?: FieldDescription(R.string.validation_field_generic)

    // ---- path parsing ---------------------------------------------------------

    private val SOURCE_PHRASE = Regex("""source\.phrase""")
    private val SOURCE_LANGUAGE = Regex("""source\.language""")
    private val MEANING = Regex("""meaning""")
    private val TARGETS = Regex("""targets""")
    private val USAGE_NOTES = Regex("""usageNotes""")
    private val USAGE_NOTE = Regex("""usageNotes\[(\d+)]""")
    private val ORIGIN_STATUS = Regex("""origin\.status""")
    private val ORIGIN_NOTE = Regex("""origin\.note""")
    private val TARGET_BARE = Regex("""targets\[(\d+)]""")
    private val TARGET_LANGUAGE = Regex("""targets\[(\d+)]\.language""")
    private val TARGET_VARIANTS = Regex("""targets\[(\d+)]\.variants""")
    private val TARGET_WARNINGS = Regex("""targets\[(\d+)]\.warnings""")
    private val VARIANT_FIELD =
        Regex("""targets\[(\d+)]\.variants\[(\d+)]\.(phrase|register|closenessNote|example)""")
    private val WARNING_FIELD =
        Regex("""targets\[(\d+)]\.warnings\[(\d+)]\.(phrase|note)""")
    private val PREVIEW_FIELD = Regex("""variant\.(phrase|register|closenessNote|example)""")

    private fun parsePath(path: String): FieldDescription? = when {
        SOURCE_PHRASE.matches(path) -> plain(R.string.validation_field_source_phrase)
        SOURCE_LANGUAGE.matches(path) -> plain(R.string.validation_field_source_language)
        MEANING.matches(path) -> plain(R.string.validation_field_meaning)
        TARGETS.matches(path) -> plain(R.string.validation_field_targets)
        USAGE_NOTES.matches(path) -> plain(R.string.validation_field_usage_notes)
        ORIGIN_STATUS.matches(path) -> plain(R.string.validation_field_origin_status)
        ORIGIN_NOTE.matches(path) -> plain(R.string.validation_field_origin_note)
        else -> {
            USAGE_NOTE.matchEntire(path)?.let { m ->
                FieldDescription(R.string.validation_field_usage_note, index = m.groupValues[1].toInt())
            } ?: TARGET_BARE.matchEntire(path)?.let { m ->
                // A bare indexed target: the target's own language names it.
                languageDescription(R.string.validation_field_target_language, m.groupValues[1].toInt())
            } ?: TARGET_LANGUAGE.matchEntire(path)?.let { m ->
                languageDescription(R.string.validation_field_target_language, m.groupValues[1].toInt())
            } ?: TARGET_VARIANTS.matchEntire(path)?.let { m ->
                languageDescription(R.string.validation_field_target_variants, m.groupValues[1].toInt())
            } ?: TARGET_WARNINGS.matchEntire(path)?.let { m ->
                languageDescription(R.string.validation_field_target_warnings, m.groupValues[1].toInt())
            } ?: VARIANT_FIELD.matchEntire(path)?.let { m ->
                val res = when (m.groupValues[3]) {
                    "phrase" -> R.string.validation_field_variant_phrase
                    "register" -> R.string.validation_field_variant_register
                    "closenessNote" -> R.string.validation_field_variant_closeness
                    else -> R.string.validation_field_variant_example
                }
                languageDescription(res, m.groupValues[1].toInt(), m.groupValues[2].toInt())
            } ?: WARNING_FIELD.matchEntire(path)?.let { m ->
                val res = when (m.groupValues[3]) {
                    "phrase" -> R.string.validation_field_warning_phrase
                    else -> R.string.validation_field_warning_note
                }
                languageDescription(res, m.groupValues[1].toInt(), m.groupValues[2].toInt())
            } ?: PREVIEW_FIELD.matchEntire(path)?.let { m ->
                plain(
                    when (m.groupValues[1]) {
                        "phrase" -> R.string.validation_field_preview_phrase
                        "register" -> R.string.validation_field_preview_register
                        "closenessNote" -> R.string.validation_field_preview_closeness
                        else -> R.string.validation_field_preview_example
                    },
                )
            }
        }
    }

    private fun plain(resId: Int) = FieldDescription(resId)

    /** A description whose template names the target language; a target index
     *  this build has no language name for (only `de` and `en` are pinned)
     *  falls back to the generic description rather than show a bare number. */
    private fun languageDescription(resId: Int, targetIndex: Int, index: Int? = null): FieldDescription? {
        val language = languageResId(targetIndex) ?: return null
        return FieldDescription(resId, languageResId = language, index = index)
    }

    private fun languageResId(targetIndex: Int): Int? =
        when (WireValidation.TARGET_LANGUAGES.getOrNull(targetIndex)) {
            "de" -> R.string.validation_language_german
            "en" -> R.string.validation_language_english
            else -> null
        }
}

/** The one rendering of a validation issue: the code's message with the
 *  issue's own localized field description plugged in. The internal path and
 *  the raw code never appear in the result. */
@Composable
fun validationIssueMessage(issue: ValidationIssue): String {
    val messageRes = LocalizedValidation.messageId(issue)
    if (messageRes == R.string.validation_payload_too_large) {
        // The one message that names no field: its sentence is complete.
        return stringResource(messageRes)
    }
    val field = LocalizedValidation.fieldDescription(issue)
    val language = field.languageResId
    val index = field.index
    val fieldText = when {
        language == null ->
            if (index == null) stringResource(field.resId)
            else stringResource(field.resId, index + 1)
        index == null -> stringResource(field.resId, stringResource(language))
        else -> stringResource(field.resId, stringResource(language), index + 1)
    }
    return stringResource(messageRes, fieldText)
}