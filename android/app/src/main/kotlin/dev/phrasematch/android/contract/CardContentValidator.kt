package dev.phrasematch.android.contract

/**
 * One semantic validation violation: a stable indexed field path into the
 * card content document (`source.phrase`, `targets[0].variants[1].phrase`,
 * `usageNotes[2]`) and a stable machine-readable code. Paths name the exact
 * entry the rule rejects; codes never embed values, so callers may match on
 * them without parsing messages.
 */
data class ValidationIssue(val path: String, val code: String)

/**
 * The invariants the JSON Schema cannot express, mirrored from the backend's
 * `CardContentValidator` (poc-plan §3), plus the edit rules that tie a draft
 * to the stored card it replaces. The structural layer is [WireValidation];
 * this object adds, for one content document:
 *
 * - control-character-free single-line fields, and text that is not empty
 *   after normalization (schema length keywords accept `"   "` and U+0085);
 * - no duplicate normalized phrases within a target's variants, and no
 *   warning whose normalized phrase duplicates a ranked variant **for that
 *   target** — the comparison is scoped per target, so the same phrase may
 *   appear under `de` and `en` on one card;
 * - edits must carry the stored card's source **verbatim** — normalization
 *   has no role there — and must not change the card's list structure.
 *
 * Codes are the stable vocabulary from the ticket: `required` (a list the
 * schema requires to be non-empty holds no entries), `blank`,
 * `control_character`, `too_long`, `invalid_language`, `invalid_count`,
 * `invalid_origin`, `duplicate_variant`, `warning_matches_variant`,
 * `source_changed` and `structure_changed`. The editor layer owns
 * `payload_too_large`; it never appears here.
 *
 * A list that must be non-empty (`targets`, each target's `variants`)
 * reports `required` when empty and `invalid_count` when non-empty but out
 * of its range, so one violation carries one code.
 */
object CardContentValidator {

    const val CODE_REQUIRED = "required"
    const val CODE_BLANK = "blank"
    const val CODE_CONTROL_CHARACTER = "control_character"
    const val CODE_TOO_LONG = "too_long"
    const val CODE_INVALID_LANGUAGE = "invalid_language"
    const val CODE_INVALID_COUNT = "invalid_count"
    const val CODE_INVALID_ORIGIN = "invalid_origin"
    const val CODE_DUPLICATE_VARIANT = "duplicate_variant"
    const val CODE_WARNING_MATCHES_VARIANT = "warning_matches_variant"
    const val CODE_SOURCE_CHANGED = "source_changed"
    const val CODE_STRUCTURE_CHANGED = "structure_changed"

    /**
     * Full check of one content document against the card contract: language
     * labels in their pinned order, list counts, per-field control, blank and
     * code-point rules, the origin status, and the per-target duplicate and
     * warning-collision rules. An empty list means the content is valid.
     */
    fun validate(content: CardContent): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()

        issues += textFieldIssues("source.phrase", content.source.phrase, WireValidation.PHRASE_MAX_LENGTH)
        if (content.source.language != "ru") {
            issues += ValidationIssue("source.language", CODE_INVALID_LANGUAGE)
        }
        issues += textFieldIssues("meaning", content.meaning, WireValidation.NOTE_MAX_LENGTH)

        if (content.targets.isEmpty()) {
            issues += ValidationIssue("targets", CODE_REQUIRED)
        } else {
            if (content.targets.size != WireValidation.TARGET_LANGUAGES.size) {
                issues += ValidationIssue("targets", CODE_INVALID_COUNT)
            }
            content.targets.forEachIndexed { targetIndex, target ->
                issues += validateTarget(target, targetIndex)
            }
        }

        if (content.usageNotes.size > WireValidation.USAGE_NOTES_MAX_ITEMS) {
            issues += ValidationIssue("usageNotes", CODE_INVALID_COUNT)
        }
        content.usageNotes.forEachIndexed { noteIndex, note ->
            issues += textFieldIssues("usageNotes[$noteIndex]", note, WireValidation.NOTE_MAX_LENGTH)
        }

        if (content.origin.status !in WireValidation.ORIGIN_STATUSES) {
            issues += ValidationIssue("origin.status", CODE_INVALID_ORIGIN)
        }
        issues += textFieldIssues("origin.note", content.origin.note, WireValidation.NOTE_MAX_LENGTH)

        return issues
    }

    /**
     * The semantic half of a preview event's check: the meaning and every
     * variant field satisfy the card contract's single-line rules through the
     * same [textFieldIssues] the finished card runs, so one field is
     * measured the same way whether it arrives in a preview or in the final
     * card. The preview's language membership is structural and stays in
     * [WireValidation.validatePreviewEvent].
     */
    internal fun validatePreview(preview: PreviewEvent): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        issues += textFieldIssues("meaning", preview.meaning, WireValidation.NOTE_MAX_LENGTH)
        issues += textFieldIssues("variant.phrase", preview.variant.phrase, WireValidation.PHRASE_MAX_LENGTH)
        issues += textFieldIssues("variant.register", preview.variant.register, WireValidation.REGISTER_MAX_LENGTH)
        issues += textFieldIssues(
            "variant.closenessNote",
            preview.variant.closenessNote,
            WireValidation.NOTE_MAX_LENGTH,
        )
        issues += textFieldIssues("variant.example", preview.variant.example, WireValidation.NOTE_MAX_LENGTH)
        return issues
    }

    /**
     * A draft against the stored card it would replace (§3): the draft's own
     * [validate] issues, plus the two edit rules. The source travels
     * **verbatim** — a save is not a chance to re-spell the phrase the card
     * is filed under, so both source fields are compared character for
     * character with normalization playing no role — and the editable list
     * structure (ordered target labels, per-target variant and warning
     * counts, usage-note count) is fixed: the form cannot represent entries
     * the persisted card has or lacks, so a structural change is reported
     * rather than silently saved.
     */
    fun validateEdit(draft: CardContent, persisted: CardContent): List<ValidationIssue> {
        val issues = validate(draft).toMutableList()
        if (draft.source.phrase != persisted.source.phrase) {
            issues += ValidationIssue("source.phrase", CODE_SOURCE_CHANGED)
        }
        if (draft.source.language != persisted.source.language) {
            issues += ValidationIssue("source.language", CODE_SOURCE_CHANGED)
        }
        issues += structureIssues(draft, persisted)
        return issues
    }

    /**
     * Whether [draft] and [persisted] carry the same list structure: the
     * ordered target labels, each target's variant and warning counts, and
     * the usage-note count. Text inside the entries is free to change.
     */
    fun structureMatches(draft: CardContent, persisted: CardContent): Boolean =
        structureIssues(draft, persisted).isEmpty()

    private fun validateTarget(target: CardTarget, targetIndex: Int): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        val field = "targets[$targetIndex]"

        val expected = WireValidation.TARGET_LANGUAGES.getOrNull(targetIndex)
        if (expected != null && target.language != expected) {
            issues += ValidationIssue("$field.language", CODE_INVALID_LANGUAGE)
        }

        if (target.variants.isEmpty()) {
            issues += ValidationIssue("$field.variants", CODE_REQUIRED)
        } else if (target.variants.size > WireValidation.TARGET_VARIANTS_MAX_ITEMS) {
            issues += ValidationIssue("$field.variants", CODE_INVALID_COUNT)
        }
        target.variants.forEachIndexed { variantIndex, variant ->
            issues += textFieldIssues(
                "$field.variants[$variantIndex].phrase",
                variant.phrase,
                WireValidation.PHRASE_MAX_LENGTH,
            )
            issues += textFieldIssues(
                "$field.variants[$variantIndex].register",
                variant.register,
                WireValidation.REGISTER_MAX_LENGTH,
            )
            issues += textFieldIssues(
                "$field.variants[$variantIndex].closenessNote",
                variant.closenessNote,
                WireValidation.NOTE_MAX_LENGTH,
            )
            issues += textFieldIssues(
                "$field.variants[$variantIndex].example",
                variant.example,
                WireValidation.NOTE_MAX_LENGTH,
            )
        }

        if (target.warnings.size > WireValidation.TARGET_WARNINGS_MAX_ITEMS) {
            issues += ValidationIssue("$field.warnings", CODE_INVALID_COUNT)
        }
        target.warnings.forEachIndexed { warningIndex, warning ->
            issues += textFieldIssues(
                "$field.warnings[$warningIndex].phrase",
                warning.phrase,
                WireValidation.PHRASE_MAX_LENGTH,
            )
            issues += textFieldIssues(
                "$field.warnings[$warningIndex].note",
                warning.note,
                WireValidation.NOTE_MAX_LENGTH,
            )
        }

        issues += duplicateIssues(target, field)
        return issues
    }

    /**
     * The backend's `invariantViolations` duplicate rule, scoped to one
     * target: no duplicate normalized phrase among the target's variants,
     * and no warning whose normalized phrase duplicates a ranked variant of
     * **this** target. The seen-phrases map is built per target, so the same
     * phrase under `de` and `en` is not a collision. Case, whitespace and
     * combining-mark differences collapse through [PhraseKey.normalize], so
     * near-copies that readers would treat as the same phrase are rejected.
     */
    private fun duplicateIssues(target: CardTarget, field: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        val seenPhrases = HashMap<String, Int>()
        target.variants.forEachIndexed { variantIndex, variant ->
            val first = seenPhrases.putIfAbsent(PhraseKey.normalize(variant.phrase), variantIndex)
            if (first != null) {
                issues += ValidationIssue("$field.variants[$variantIndex].phrase", CODE_DUPLICATE_VARIANT)
            }
        }
        target.warnings.forEachIndexed { warningIndex, warning ->
            if (seenPhrases.containsKey(PhraseKey.normalize(warning.phrase))) {
                issues += ValidationIssue("$field.warnings[$warningIndex].phrase", CODE_WARNING_MATCHES_VARIANT)
            }
        }
        return issues
    }

    private fun structureIssues(draft: CardContent, persisted: CardContent): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (draft.targets.size != persisted.targets.size) {
            issues += ValidationIssue("targets", CODE_STRUCTURE_CHANGED)
        }
        draft.targets.forEachIndexed { targetIndex, target ->
            val other = persisted.targets.getOrNull(targetIndex) ?: return@forEachIndexed
            val field = "targets[$targetIndex]"
            if (target.language != other.language) {
                issues += ValidationIssue("$field.language", CODE_STRUCTURE_CHANGED)
            }
            if (target.variants.size != other.variants.size) {
                issues += ValidationIssue("$field.variants", CODE_STRUCTURE_CHANGED)
            }
            if (target.warnings.size != other.warnings.size) {
                issues += ValidationIssue("$field.warnings", CODE_STRUCTURE_CHANGED)
            }
        }
        if (draft.usageNotes.size != persisted.usageNotes.size) {
            issues += ValidationIssue("usageNotes", CODE_STRUCTURE_CHANGED)
        }
        return issues
    }

    /**
     * The two §3 rules a single-line text field has beyond its schema length
     * window: no control character, and something left after normalization.
     * Both are reported when both hold (U+0085 NEL is `White_Space` *and* a
     * control character), and in this order — the same order the backend's
     * diagnostics have always read like. The code-point limit is checked on
     * the raw field, measured in code points exactly as the schema counts.
     */
    private fun textFieldIssues(path: String, value: String, maxLength: Int): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (PhraseKey.containsControlCharacters(value)) {
            issues += ValidationIssue(path, CODE_CONTROL_CHARACTER)
        }
        if (PhraseKey.normalize(value).isEmpty()) {
            issues += ValidationIssue(path, CODE_BLANK)
        }
        val codePoints = PhraseKey.codePointLength(value)
        if (codePoints > maxLength) {
            issues += ValidationIssue(path, CODE_TOO_LONG)
        }
        return issues
    }
}