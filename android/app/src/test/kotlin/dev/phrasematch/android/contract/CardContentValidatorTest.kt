package dev.phrasematch.android.contract

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * GH-58/4: card content validation mirrored from the backend's
 * CardContentValidator, and its connection to the decode boundary.
 *
 * Acceptance criteria:
 * - AC1 — every original normalization vector passes (PhraseKeyTest);
 *   here the table-driven seed, fake and negative cases run over the same
 *   rule set the vectors feed;
 * - AC2 — card, preview and complete decoding reject semantically invalid
 *   payloads (the *decode* tests at the bottom);
 * - AC3 — duplicate and warning collisions are scoped to a target
 *   (the scoping tests);
 * - AC4 — changing source spelling or list structure produces its stable
 *   edit issue (the validateEdit tests).
 *
 * Negative cases are table-driven: each row mutates one fixture value and
 * pins the exact list of (path, code) issues, so a rule that moves,
 * renames a path, or stops reporting buries the regression in the row that
 * names it.
 */
class CardContentValidatorTest {

    // ---- Seed and fake fixtures are valid content --------------------------

    /** The fake provider fixture, as the baseline valid content document. */
    private fun fake(): CardContent = WireJson.decodeContent(FixtureLoader.text("fake/make-mountain.json"))

    @Test
    fun seedAndFakeFixturesProduceNoIssues() {
        for (path in listOf(
            "seed/dirty-laundry.json",
            "seed/tighten-screws.json",
            "fake/make-mountain.json",
        )) {
            val content = WireJson.decodeContent(FixtureLoader.text(path))
            assertEquals(
                "$path must satisfy every semantic rule",
                emptyList<ValidationIssue>(),
                CardContentValidator.validate(content),
            )
        }
    }

    @Test
    fun fieldLengthBoundariesAcceptTheMaximumCodePointCount() {
        // 158 BMP characters plus two emoji: exactly 160 code points for the
        // phrase fields and 400 for a note — the schema's own boundary.
        val phrase160 = "ф".repeat(158) + "😀😀"
        val note400 = "н".repeat(400)
        val base = fake()
        val content = base.copy(
            source = base.source.copy(phrase = phrase160),
            meaning = note400,
            targets = base.targets.map { target ->
                target.copy(
                    variants = target.variants.mapIndexed { index, variant ->
                        if (index == 0) variant.copy(phrase = phrase160, closenessNote = note400) else variant
                    },
                )
            },
            usageNotes = listOf(note400),
            origin = base.origin.copy(note = note400),
        )
        assertEquals(
            emptyList<ValidationIssue>(),
            CardContentValidator.validate(content),
        )
    }

    // ---- Table-driven negative cases ----------------------------------------

    private data class NegativeCase(
        val name: String,
        val mutate: (CardContent) -> CardContent,
        val expected: List<ValidationIssue>,
    )

    @Test
    fun negativeCasesProduceTheirExactStableIssues() {
        val base = fake()
        val cases = listOf(
            NegativeCase(
                "source phrase carries a control character",
                { c -> c.copy(source = c.source.copy(phrase = "делать\nиз мухи слона")) },
                listOf(ValidationIssue("source.phrase", "control_character")),
            ),
            NegativeCase(
                "source phrase is blank after normalization",
                { c -> c.copy(source = c.source.copy(phrase = " \u00a0 \u2003 ")) },
                listOf(ValidationIssue("source.phrase", "blank")),
            ),
            NegativeCase(
                "source phrase is 161 code points",
                { c -> c.copy(source = c.source.copy(phrase = "а".repeat(161))) },
                listOf(ValidationIssue("source.phrase", "too_long")),
            ),
            NegativeCase(
                "source language is not ru",
                { c -> c.copy(source = c.source.copy(language = "en")) },
                listOf(ValidationIssue("source.language", "invalid_language")),
            ),
            NegativeCase(
                "meaning is blank after normalization",
                { c -> c.copy(meaning = " \u00a0 ") },
                listOf(ValidationIssue("meaning", "blank")),
            ),
            NegativeCase(
                "meaning carries a U+0085 control character",
                { c -> c.copy(meaning = "okvalue") },
                listOf(ValidationIssue("meaning", "control_character")),
            ),
            NegativeCase(
                "meaning is 401 code points",
                { c -> c.copy(meaning = "н".repeat(401)) },
                listOf(ValidationIssue("meaning", "too_long")),
            ),
            NegativeCase(
                "targets list is empty",
                { c -> c.copy(targets = emptyList()) },
                listOf(ValidationIssue("targets", "required")),
            ),
            NegativeCase(
                "targets list has one entry",
                { c -> c.copy(targets = c.targets.take(1)) },
                listOf(ValidationIssue("targets", "invalid_count")),
            ),
            NegativeCase(
                "targets are in the wrong order",
                { c -> c.copy(targets = listOf(c.targets[1], c.targets[0])) },
                listOf(
                    ValidationIssue("targets[0].language", "invalid_language"),
                    ValidationIssue("targets[1].language", "invalid_language"),
                ),
            ),
            NegativeCase(
                "target variants are empty",
                { c -> c.copy(targets = swapTarget(c, 0, variants = emptyList())) },
                listOf(ValidationIssue("targets[0].variants", "required")),
            ),
            NegativeCase(
                "target has four variants",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            variants = c.targets[0].variants +
                                c.targets[1].variants[0], // a distinct phrase, so only the count fails
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].variants", "invalid_count")),
            ),
            NegativeCase(
                "target has four warnings",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            warnings = c.targets[0].warnings +
                                listOf(
                                    CardWarning("eine andere Fliege", "not this one"),
                                    CardWarning("noch eine Fliege", "nor this one"),
                                    CardWarning("dritte Fliege", "neither this one"),
                                ),
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].warnings", "invalid_count")),
            ),
            NegativeCase(
                "usage notes exceed four entries",
                { c -> c.copy(usageNotes = c.usageNotes + listOf("noch eine Notiz", "unde", "drei")) },
                listOf(ValidationIssue("usageNotes", "invalid_count")),
            ),
            NegativeCase(
                "origin status is not imagery or unknown",
                { c -> c.copy(origin = c.origin.copy(status = "literal")) },
                listOf(ValidationIssue("origin.status", "invalid_origin")),
            ),
            NegativeCase(
                "variant register is 61 code points",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            variants = c.targets[0].variants.mapIndexed { i, v ->
                                if (i == 0) v.copy(register = "r".repeat(61)) else v
                            },
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].variants[0].register", "too_long")),
            ),
            NegativeCase(
                "variant example is 401 code points",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            variants = c.targets[0].variants.mapIndexed { i, v ->
                                if (i == 0) v.copy(example = "н".repeat(401)) else v
                            },
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].variants[0].example", "too_long")),
            ),
            NegativeCase(
                "warning note carries a control character",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            warnings = c.targets[0].warnings.mapIndexed { i, w ->
                                if (i == 0) w.copy(note = "erstes\nZeilennote") else w
                            },
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].warnings[0].note", "control_character")),
            ),
            // The ticket's example: a duplicate second German variant reports
            // the duplicate's own indexed path.
            NegativeCase(
                "second German variant restates the first",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            variants = c.targets[0].variants.mapIndexed { i, v ->
                                if (i == 1) v.copy(phrase = "AUS EINER MÜCKE EINEN ELEFANTEN MACHEN") else v
                            },
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].variants[1].phrase", "duplicate_variant")),
            ),
            NegativeCase(
                "German warning restates a ranked German variant",
                { c ->
                    c.copy(
                        targets = swapTarget(
                            c,
                            0,
                            warnings = c.targets[0].warnings.mapIndexed { i, w ->
                                if (i == 0) w.copy(phrase = " Hochspielen ") else w
                            },
                        ),
                    )
                },
                listOf(ValidationIssue("targets[0].warnings[0].phrase", "warning_matches_variant")),
            ),
            NegativeCase(
                "origin note is blank after normalization",
                { c -> c.copy(origin = c.origin.copy(note = "\u00a0")) },
                listOf(ValidationIssue("origin.note", "blank")),
            ),
            // Both text rules report when both hold, control first — the
            // backend's diagnostic order.
            NegativeCase(
                "usage note is a lone control character",
                { c -> c.copy(usageNotes = listOf("")) },
                listOf(
                    ValidationIssue("usageNotes[0]", "control_character"),
                    ValidationIssue("usageNotes[0]", "blank"),
                ),
            ),
        )

        for (case in cases) {
            assertEquals(
                "case \"${case.name}\"",
                case.expected,
                CardContentValidator.validate(case.mutate(base)),
            )
        }
    }

    // ---- AC3: duplicates and warning collisions are scoped to a target ------

    @Test
    fun duplicateAndWarningCollisionsAreScopedToTheirTarget() {
        val base = fake()

        // The same normalized phrase under de and en is not a collision.
        val acrossTargets = base.copy(
            targets = listOf(
                base.targets[0],
                base.targets[1].copy(
                    variants = base.targets[1].variants.mapIndexed { i, v ->
                        if (i == 0) v.copy(phrase = "AUS EINER MÜCKE EINEN ELEFANTEN MACHEN") else v
                    },
                ),
            ),
        )
        assertEquals(
            "the identical phrase under both targets must not collide",
            emptyList<ValidationIssue>(),
            CardContentValidator.validate(acrossTargets),
        )

        // A warning whose phrase duplicates a variant of the *other* target
        // does not collide either: the seen-phrases map is per target.
        val warningFromOtherTarget = base.copy(
            targets = listOf(
                base.targets[0].copy(
                    warnings = base.targets[0].warnings.mapIndexed { i, w ->
                        if (i == 0) w.copy(phrase = "to make a mountain out of a molehill") else w
                    },
                ),
                base.targets[1],
            ),
        )
        assertEquals(
            "a German warning matching an English variant must not collide",
            emptyList<ValidationIssue>(),
            CardContentValidator.validate(warningFromOtherTarget),
        )

        // ...while the same warning inside its own target does.
        val warningInOwnTarget = base.copy(
            targets = listOf(
                base.targets[0],
                base.targets[1].copy(
                    warnings = listOf(
                        CardWarning("To Make A Mountain Out Of A MoleHill", "the same phrase, another spelling"),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(ValidationIssue("targets[1].warnings[0].phrase", "warning_matches_variant")),
            CardContentValidator.validate(warningInOwnTarget),
        )
    }

    // ---- AC4: edit issues are stable ----------------------------------------

    @Test
    fun unchangedAndTextOnlyEditsValidateCleanly() {
        val persisted = fake()
        assertEquals(emptyList<ValidationIssue>(), CardContentValidator.validateEdit(persisted, persisted))
        assertTrue(CardContentValidator.structureMatches(persisted, persisted))

        // Editing text inside the entries is the point of a save: the
        // structure is untouched and no issue appears.
        val textEdit = persisted.copy(
            meaning = "Completely rewritten meaning, still one line.",
            targets = persisted.targets.map { target ->
                target.copy(
                    variants = target.variants.map { v -> v.copy(closenessNote = v.closenessNote + " Rewritten.") },
                )
            },
        )
        assertEquals(emptyList<ValidationIssue>(), CardContentValidator.validateEdit(textEdit, persisted))
        assertTrue(CardContentValidator.structureMatches(textEdit, persisted))
    }

    @Test
    fun reSpellingTheSourceProducesSourceChangedEvenWhenNormalizationMatches() {
        val persisted = fake()

        // A case rewrite: normalization folds both spellings together, but a
        // save is not a chance to re-spell the phrase, so the edit fails.
        val caseRewrite = persisted.copy(
            source = persisted.source.copy(phrase = "Делать из мухи слона"),
        )
        assertEquals(
            "the two spellings must normalize alike for this test to prove verbatim comparison",
            PhraseKey.normalize(persisted.source.phrase),
            PhraseKey.normalize(caseRewrite.source.phrase),
        )
        assertEquals(
            listOf(ValidationIssue("source.phrase", "source_changed")),
            CardContentValidator.validateEdit(caseRewrite, persisted),
        )

        // An NFC rewrite of the same characters: JVM string equality is by
        // code unit sequence, so a precomposed ё and е + U+0308 differ
        // verbatim even though normalization composes them identically.
        val composed = persisted.copy(source = persisted.source.copy(phrase = "ёлка"))
        val decomposed = composed.copy(source = composed.source.copy(phrase = "е\u0308лка"))
        assertEquals(
            PhraseKey.normalize(composed.source.phrase),
            PhraseKey.normalize(decomposed.source.phrase),
        )
        assertEquals(
            listOf(ValidationIssue("source.phrase", "source_changed")),
            CardContentValidator.validateEdit(decomposed, composed),
        )

        // The source language is verbatim too (it also fails the semantic
        // language rule, which is reported alongside).
        val languageChange = persisted.copy(source = persisted.source.copy(language = "en"))
        assertEquals(
            listOf(
                ValidationIssue("source.language", "invalid_language"),
                ValidationIssue("source.language", "source_changed"),
            ),
            CardContentValidator.validateEdit(languageChange, persisted),
        )
    }

    @Test
    fun structureChangesProduceTheirStableEditIssues() {
        val persisted = fake()

        // A warning removed from the German target.
        val warningDropped = persisted.copy(
            targets = listOf(
                persisted.targets[0].copy(warnings = emptyList()),
                persisted.targets[1],
            ),
        )
        assertEquals(
            listOf(ValidationIssue("targets[0].warnings", "structure_changed")),
            CardContentValidator.validateEdit(warningDropped, persisted),
        )
        assertFalse(CardContentValidator.structureMatches(warningDropped, persisted))

        // A warning added to the English target.
        val warningAdded = persisted.copy(
            targets = listOf(
                persisted.targets[0],
                persisted.targets[1].copy(
                    warnings = listOf(CardWarning("eine Fliege", "a near-miss phrase")),
                ),
            ),
        )
        assertEquals(
            listOf(ValidationIssue("targets[1].warnings", "structure_changed")),
            CardContentValidator.validateEdit(warningAdded, persisted),
        )

        // A variant added: the count fails structurally for the draft itself
        // and as a structure change against the persisted card.
        val variantAdded = persisted.copy(
            targets = listOf(
                persisted.targets[0].copy(
                    variants = persisted.targets[0].variants +
                        persisted.targets[1].variants[0],
                ),
                persisted.targets[1],
            ),
        )
        assertEquals(
            listOf(
                ValidationIssue("targets[0].variants", "invalid_count"),
                ValidationIssue("targets[0].variants", "structure_changed"),
            ),
            CardContentValidator.validateEdit(variantAdded, persisted),
        )
        assertFalse(CardContentValidator.structureMatches(variantAdded, persisted))

        // A usage note removed.
        val noteDropped = persisted.copy(usageNotes = persisted.usageNotes.dropLast(1))
        assertEquals(
            listOf(ValidationIssue("usageNotes", "structure_changed")),
            CardContentValidator.validateEdit(noteDropped, persisted),
        )
        assertFalse(CardContentValidator.structureMatches(noteDropped, persisted))

        // Reordering the variants keeps the counts and labels: the structure
        // matches, because the guard compares ordered labels and existing
        // counts, not entry identity.
        val variantsReordered = persisted.copy(
            targets = listOf(
                persisted.targets[0].copy(
                    variants = persisted.targets[0].variants.reversed(),
                ),
                persisted.targets[1],
            ),
        )
        assertTrue(CardContentValidator.structureMatches(variantsReordered, persisted))

        // Reordering the targets themselves changes the ordered labels — and
        // with them the per-target warning counts, which the structure guard
        // compares position by position.
        val targetsReordered = persisted.copy(targets = persisted.targets.reversed())
        assertFalse(CardContentValidator.structureMatches(targetsReordered, persisted))
        assertEquals(
            listOf(
                ValidationIssue("targets[0].language", "invalid_language"),
                ValidationIssue("targets[1].language", "invalid_language"),
                ValidationIssue("targets[0].language", "structure_changed"),
                ValidationIssue("targets[0].warnings", "structure_changed"),
                ValidationIssue("targets[1].language", "structure_changed"),
                ValidationIssue("targets[1].warnings", "structure_changed"),
            ),
            CardContentValidator.validateEdit(targetsReordered, persisted),
        )
    }

    // ---- AC2: card, preview and complete decoding reject semantic failures --

    @Test
    fun contentDecodingRejectsSemanticallyInvalidPayloads() {
        val base = Json.parseToJsonElement(FixtureLoader.text("fake/make-mountain.json"))

        assertRejectedWithIssues(
            "content with a control character in the meaning",
            base.replaceAt(listOf("meaning"), JsonPrimitive("okvalue")),
            "meaning",
            "control_character",
        ) { WireJson.decodeContent(it) }

        assertRejectedWithIssues(
            "content with a blank-after-normalization usage note",
            base.replaceAt(listOf("usageNotes", "0"), JsonPrimitive("\u00a0\u2003")),
            "usageNotes[0]",
            "blank",
        ) { WireJson.decodeContent(it) }

        assertRejectedWithIssues(
            "content with a duplicate second German variant",
            base.replaceAt(
                listOf("targets", "0", "variants", "1", "phrase"),
                JsonPrimitive("AUS EINER MÜCKE EINEN ELEFANTEN MACHEN"),
            ),
            "targets[0].variants[1].phrase",
            "duplicate_variant",
        ) { WireJson.decodeContent(it) }

        assertRejectedWithIssues(
            "content with a German warning colliding with a ranked German variant",
            base.replaceAt(listOf("targets", "0", "warnings", "0", "phrase"), JsonPrimitive(" Hochspielen ")),
            "targets[0].warnings[0].phrase",
            "warning_matches_variant",
        ) { WireJson.decodeContent(it) }
    }

    @Test
    fun cardDecodingRejectsSemanticallyInvalidContent() {
        val card = Json.parseToJsonElement(cardTextOf("wire/generated.sse"))
        assertRejectedWithIssues(
            "card whose content holds a duplicate variant",
            card.replaceAt(
                listOf("content", "targets", "0", "variants", "1", "phrase"),
                JsonPrimitive("AUS EINER MÜCKE EINEN ELEFANTEN MACHEN"),
            ),
            "targets[0].variants[1].phrase",
            "duplicate_variant",
        ) { WireJson.decodeCard(it) }

        assertRejectedWithIssues(
            "card whose source phrase carries a control character",
            card.replaceAt(listOf("content", "source", "phrase"), JsonPrimitive("делать\nиз мухи слона")),
            "source.phrase",
            "control_character",
        ) { WireJson.decodeCard(it) }
    }

    @Test
    fun previewDecodingRejectsSemanticallyInvalidPayloads() {
        val preview = Json.parseToJsonElement(dataOf("wire/generated.sse", "preview"))

        assertRejectedWithIssues(
            "preview whose variant phrase carries a control character",
            preview.replaceAt(listOf("variant", "phrase"), JsonPrimitive("hoch\nspielen")),
            "variant.phrase",
            "control_character",
        ) { WireJson.decodeEvent("preview", it) }

        assertRejectedWithIssues(
            "preview whose meaning is blank after normalization",
            preview.replaceAt(listOf("meaning"), JsonPrimitive("\u00a0")),
            "meaning",
            "blank",
        ) { WireJson.decodeEvent("preview", it) }

        // The shipped preview still decodes.
        assertTrue(
            WireJson.decodeEvent("preview", dataOf("wire/generated.sse", "preview")) is LookupEvent.Preview,
        )
    }

    @Test
    fun completeDecodingRejectsSemanticallyInvalidContent() {
        val complete = Json.parseToJsonElement(dataOf("wire/generated.sse", "complete"))

        assertRejectedWithIssues(
            "complete whose card content holds a warning collision",
            complete.replaceAt(
                listOf("card", "content", "targets", "0", "warnings", "0", "phrase"),
                JsonPrimitive("hochspielen"),
            ),
            "targets[0].warnings[0].phrase",
            "warning_matches_variant",
        ) { WireJson.decodeEvent("complete", it) }

        // The shipped complete event still decodes.
        assertTrue(
            WireJson.decodeEvent("complete", dataOf("wire/generated.sse", "complete")) is LookupEvent.Complete,
        )
    }

    // ---- helpers -------------------------------------------------------------

    /** Replaces the entry at [path] (digits index into arrays). */
    private fun JsonElement.replaceAt(path: List<String>, value: JsonElement): JsonElement {
        require(path.isNotEmpty())
        val updated = if (path.size == 1) value else childAt(path.first()).replaceAt(path.drop(1), value)
        return when (this) {
            is JsonObject -> buildJsonObject {
                forEach { (key, element) -> put(key, if (key == path.first()) updated else element) }
            }

            is JsonArray -> buildJsonArray {
                forEachIndexed { index, element ->
                    add(if (index == path.first().toInt()) updated else element)
                }
            }

            else -> error("cannot descend into $this")
        }
    }

    private fun JsonElement.childAt(key: String): JsonElement = when (this) {
        is JsonObject -> getValue(key)
        is JsonArray -> this[key.toInt()]
        else -> error("cannot descend into $this at \"$key\"")
    }

    /** The content with target [index] replaced by one built from [variants]/[warnings]. */
    private fun swapTarget(
        content: CardContent,
        index: Int,
        variants: List<CardVariant> = content.targets[index].variants,
        warnings: List<CardWarning> = content.targets[index].warnings,
    ): List<CardTarget> = content.targets.mapIndexed { i, target ->
        if (i == index) target.copy(variants = variants, warnings = warnings) else target
    }

    /** Asserts strict decoding rejects [text] and names [path] with [code]. */
    private fun assertRejectedWithIssues(
        name: String,
        element: JsonElement,
        path: String,
        code: String,
        decode: (String) -> Any?,
    ) {
        val text = element.toString()
        val failure = try {
            decode(text)
            null
        } catch (e: SerializationException) {
            e
        }
        val message = checkNotNull(failure) {
            "$name: expected strict decoding to reject, but it succeeded"
        }.message ?: ""
        assertTrue(
            "$name: the failure must name the offending path \"$path\", was: $message",
            message.contains(path),
        )
        assertTrue(
            "$name: the failure must carry the stable code \"$code\", was: $message",
            message.contains(code),
        )
    }

    /** The "card" member of the complete event payload of an SSE fixture. */
    private fun cardTextOf(sseFixture: String): String =
        Json.parseToJsonElement(dataOf(sseFixture, "complete"))
            .childAt("card")
            .toString()

    /** The data line of the first frame with [eventName] in an SSE fixture. */
    private fun dataOf(sseFixture: String, eventName: String): String {
        var name: String? = null
        for (raw in FixtureLoader.text(sseFixture).lines()) {
            val line = raw.trimEnd('\r')
            when {
                line.startsWith(":") -> Unit
                line.startsWith("event:") -> name = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    if (name == eventName) return line.removePrefix("data:").trim()
                    name = null
                }
            }
        }
        error("no $eventName event in $sseFixture")
    }
}