package app.phrasematch.domain

import com.fasterxml.jackson.databind.JsonNode

/**
 * The invariants JSON Schema cannot express (§3), plus the two source rules
 * that tie content to the lookup or edit it belongs to. The structural layer
 * is [CardContentSchema]; this object adds, for one content document:
 *
 * - control-character-free single-line fields, and text that is not empty
 *   after normalization (JSON length keywords accept `"   "` and U+0085);
 * - no duplicate normalized phrases within a target's variants, and no
 *   warning whose normalized phrase duplicates a ranked variant for that
 *   target — case, whitespace, and combining-mark differences collapse, so
 *   near-copies that readers would treat as the same phrase are rejected;
 * - provider output must carry the searched phrase's normalized form and
 *   language ("check normalized source equality on generated output");
 * - edits must carry the stored card's source **verbatim** — a save is not a
 *   chance to re-spell the phrase the card is filed under.
 *
 * Violation messages carry the field path and read the same as the Node
 * contract tests use, so the two implementations fail alike.
 */
object CardContentValidator {
    /**
     * Full check of one content document: Draft 2020-12 structure first;
     * the invariants run only on a structurally sound document (their field
     * access assumes the schema's shape, and stacking semantic complaints on
     * a malformed body buries the real error).
     */
    fun validateContent(content: JsonNode): List<String> {
        val structural = CardContentSchema.validateContent(content)
        if (structural.isNotEmpty()) return structural
        return invariantViolations(DomainJson.mapper.convertValue(content, CardContent::class.java))
    }

    /** Same full check for an already decoded [CardContent]. */
    fun validateContent(content: CardContent): List<String> =
        validateContent(DomainJson.mapper.valueToTree(content))

    /**
     * Final provider output for the lookup keyed by [key] (§3, §5 step 4):
     * valid content whose source normalizes to [LookupKey.normalizedPhrase]
     * under [LookupKey.sourceLanguage]. The comparison is normalized on both
     * sides, so a model restating the phrase with different case or spacing
     * still passes while a different inflection does not.
     */
    fun validateGeneratedContent(content: CardContent, key: LookupKey): List<String> {
        val violations = validateContent(content).toMutableList()
        if (violations.isEmpty()) {
            if (content.source.language != key.sourceLanguage) {
                violations += "source.language: must be ${key.sourceLanguage.wireValue}, the language of the searched key"
            }
            if (PhraseNormalization.normalize(content.source.phrase) != key.normalizedPhrase) {
                violations += "source.phrase: normalized text does not match the searched phrase"
            }
        }
        return violations.toList()
    }

    /**
     * A PUT body against the currently stored content (§3): valid content
     * whose source phrase equals [currentSource]'s phrase character-for-
     * character — normalization has no role here — and whose source language
     * is unchanged. Target structure and language labels stay fixed because
     * the schema pins them.
     */
    fun validateEditContent(content: CardContent, currentSource: CardSource): List<String> {
        val violations = validateContent(content).toMutableList()
        if (violations.isEmpty()) {
            if (content.source.phrase != currentSource.phrase) {
                violations += "source.phrase: must equal the stored card's phrase verbatim"
            }
            if (content.source.language != currentSource.language) {
                violations += "source.language: must equal the stored card's source language"
            }
        }
        return violations.toList()
    }

    /** The §3 invariants over a decoded, structurally valid content value. */
    internal fun invariantViolations(content: CardContent): List<String> {
        val violations = mutableListOf<String>()

        for ((where, value) in singleLineStrings(content)) {
            if (PhraseNormalization.hasControlCharacter(value)) {
                violations += "$where: contains control characters"
            }
            if (PhraseNormalization.normalize(value).isEmpty()) {
                violations += "$where: empty after normalization"
            }
        }

        content.targets.forEachIndexed { targetIndex, target ->
            val seenPhrases = HashMap<String, Int>()
            target.variants.forEachIndexed { variantIndex, variant ->
                val phrase = PhraseNormalization.normalize(variant.phrase)
                val first = seenPhrases.putIfAbsent(phrase, variantIndex)
                if (first != null) {
                    violations += "targets[$targetIndex]: variants[$variantIndex] duplicates the normalized phrase of variants[$first]"
                }
            }
            target.warnings.forEachIndexed { warningIndex, warning ->
                val phrase = PhraseNormalization.normalize(warning.phrase)
                seenPhrases[phrase]?.let { variantIndex ->
                    violations += "targets[$targetIndex]: warnings[$warningIndex] duplicates the normalized phrase of ranked variants[$variantIndex]"
                }
            }
        }

        return violations.toList()
    }

    /**
     * Every text field the schema declares single-line, paired with its
     * invariant path. `register`, notes, and examples are single-line by
     * contract even though JSON itself would carry a newline in them.
     */
    private fun singleLineStrings(content: CardContent): List<Pair<String, String>> {
        val out = mutableListOf(
            "source.phrase" to content.source.phrase,
            "meaning" to content.meaning,
            "origin.note" to content.origin.note,
        )
        content.usageNotes.forEachIndexed { index, note ->
            out += "usageNotes[$index]" to note
        }
        content.targets.forEachIndexed { targetIndex, target ->
            target.variants.forEachIndexed { variantIndex, variant ->
                out += "targets[$targetIndex].variants[$variantIndex].phrase" to variant.phrase
                out += "targets[$targetIndex].variants[$variantIndex].register" to variant.register
                out += "targets[$targetIndex].variants[$variantIndex].closenessNote" to variant.closenessNote
                out += "targets[$targetIndex].variants[$variantIndex].example" to variant.example
            }
            target.warnings.forEachIndexed { warningIndex, warning ->
                out += "targets[$targetIndex].warnings[$warningIndex].phrase" to warning.phrase
                out += "targets[$targetIndex].warnings[$warningIndex].note" to warning.note
            }
        }
        return out
    }
}
