package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

/**
 * T-018's pinned suite for [DraftCardDecoder]: the decoder must accept exactly
 * the approved draft and unsupported branches, refuse every malformed or
 * truncated shape the ACs name, and keep all diagnostic text out of failure
 * results. It runs entirely offline — no HTTP, no model — by feeding the
 * decoder synthetic bounded response bodies and reading its typed verdicts.
 *
 * Bodies are built through [DomainJson] so the JSON the decoder reads is exactly
 * what a runtime would put in `choices[0].message.content`: the inner draft is
 * serialized to a compact string and embedded as a properly escaped JSON string
 * field, so the decoder's *second* strict parse sees a real inner document.
 * Spliced token counts and `metrics` contents are spliced as *raw JSON text*, so
 * a case can hand the decoder `1e-2147483648` — a number no `BigDecimal` can
 * build — and the draft fields can be replaced by raw numbers the same way.
 * Cyrillic is written as itself (the file is UTF-8); none of it uses `ё`, so no
 * NFC/NFD composition is in play.
 *
 * One case reads the compiled schema document through [DraftCardSchema] instead
 * of through the decoder, the way `CardValidationTest` reads the contract
 * document, so a rule the schema owns is pinned at that layer as well as at the
 * layer that uses it.
 */
class DraftCardDecoderTest {

    private val json = DomainJson.mapper

    // ── the canonical approved draft (the ticket Example, verbatim) ──────────

    private val englishDraftInner =
        """{"язык":"английский","выражение":"kick the bucket","дословно":"пнуть ведро",""" +
            """"смысл":"Умереть (шутливо или грубовато).","происхождение":"неизвестно",""" +
            """"культурный_код":"","аналоги":{"русский":["Сыграть в ящик / Отбросить коньки"],""" +
            """"немецкий":["den Löffel abgeben / ins Gras beißen"]},""" +
            """"смысловые_узлы":["Смерть","Ирония"],"теги":["Разговорное","Эвфемизм"]}"""

    private val unsupportedInner = """{"unsupported":true,"reason":"Это не устойчивое выражение."}"""

    // ── builders ────────────────────────────────────────────────────────────

    /**
     * A bounded non-streaming envelope body whose `choices[0].message.content`
     * holds [content] verbatim (null omits the field), with `finish_reason`
     * [finish] (null omits it) and `usage.completion_tokens` spliced from
     * [tokensJson] — raw JSON text, so a caller passes `15999`, `"15999"`,
     * `15999.5`, `1e100`, or null to omit. Runtime metadata and a valid-JSON
     * `reasoning_content` are always present so every case proves they are
     * ignored, and [metricsJson] replaces the `metrics` object's contents with raw
     * JSON text, so a caller can put `1e-2147483648` — a number `BigDecimal`
     * cannot build — where a runtime would put a latency.
     */
    private fun envelopeBytes(
        content: String?,
        finish: String? = "stop",
        tokensJson: String? = "100",
        metricsJson: String = "\"latency\":0.1",
    ): ByteArray {
        val message = StringBuilder("\"role\":\"assistant\"")
        message.append(",\"reasoning_content\":").append(json.writeValueAsString("""{"unsupported":true,"reason":"ignored"}"""))
        if (content != null) message.append(",\"content\":").append(json.writeValueAsString(content))

        val choice = StringBuilder("\"index\":0,\"message\":{").append(message).append("}")
        if (finish != null) choice.append(",\"finish_reason\":").append(json.writeValueAsString(finish))

        val usage = StringBuilder("\"completion_tokens_details\":{\"reasoning_tokens\":5}")
        if (tokensJson != null) usage.insert(0, "\"completion_tokens\":$tokensJson,")

        val envelope =
            """{"id":"chatcmpl-1","model":"draft-1","timings":{"total_ms":42},""" +
                """"metrics":{$metricsJson},"choices":[{$choice}],"usage":{$usage}}"""
        return envelope.toByteArray(StandardCharsets.UTF_8)
    }

    private fun decode(
        inner: String?,
        expectedSource: DraftLanguage = DraftLanguage.ENGLISH,
        tokenCap: Int = 16_000,
        finish: String? = "stop",
        tokensJson: String? = "100",
        metricsJson: String = "\"latency\":0.1",
    ): DraftDecodeResult =
        DraftCardDecoder.decodeResponse(envelopeBytes(inner, finish, tokensJson, metricsJson), expectedSource, tokenCap)

    /** The canonical approved draft as an [ObjectNode], with per-field overrides. */
    private fun draftNode(
        язык: String = "английский",
        выражение: String = "kick the bucket",
        дословно: String? = "пнуть ведро",
        смысл: String = "Умереть (шутливо или грубовато).",
        происхождение: String = "неизвестно",
        культурный_код: String? = "",
        аналоги: List<Pair<String, List<String>>> = listOf(
            "русский" to listOf("Сыграть в ящик / Отбросить коньки"),
            "немецкий" to listOf("den Löffel abgeben / ins Gras beißen"),
        ),
        смысловые_узлы: List<String> = listOf("Смерть", "Ирония"),
        теги: List<String> = listOf("Разговорное", "Эвфемизм"),
    ): ObjectNode {
        val node = json.createObjectNode()
        node.put("язык", язык)
        node.put("выражение", выражение)
        if (дословно == null) node.putNull("дословно") else node.put("дословно", дословно)
        node.put("смысл", смысл)
        node.put("происхождение", происхождение)
        if (культурный_код == null) node.putNull("культурный_код") else node.put("культурный_код", культурный_код)
        val analogs = node.putObject("аналоги")
        for ((label, items) in аналоги) {
            val array = analogs.putArray(label)
            items.forEach { array.add(it) }
        }
        node.putArray("смысловые_узлы").also { array -> смысловые_узлы.forEach { array.add(it) } }
        node.putArray("теги").also { array -> теги.forEach { array.add(it) } }
        return node
    }

    /** [depth] nested JSON arrays as raw JSON text, e.g. depth 2 is `[[]]`. */
    private fun nestedArrays(depth: Int): String = "[".repeat(depth) + "]".repeat(depth)

    /** The canonical draft's compact text after [mutate], or as-is when [mutate] is null. */
    private fun draftText(mutate: ((ObjectNode) -> Unit)? = null): String {
        val node = draftNode()
        mutate?.invoke(node)
        return json.writeValueAsString(node)
    }

    private fun analogsWith(vararg entries: Pair<String, List<String>>) =
        json.writeValueAsString(draftNode(аналоги = entries.toList()))

    /** The analog sets a German and a Russian draft must carry. */
    private val germanAnalogs = listOf(
        "русский" to listOf("Сыграть в ящик / Отбросить коньки"),
        "английский" to listOf("kick the bucket"),
    )

    private val russianAnalogs = listOf(
        "немецкий" to listOf("den Löffel abgeben / ins Gras beißen"),
        "английский" to listOf("kick the bucket / kick the habit"),
    )

    /** The unsupported branch's object, with [reason] as its `reason`. */
    private fun unsupportedVerdict(reason: String): ObjectNode =
        json.createObjectNode().put("unsupported", true).put("reason", reason)

    // The canonical draft with one field replaced by the raw JSON text [valueJson] —
    // raw, so a caller can put a number a tree read cannot build where a string was.

    private fun withLiteral(valueJson: String) =
        englishDraftInner.replace("\"дословно\":\"пнуть ведро\"", "\"дословно\":$valueJson")

    private fun withExpression(valueJson: String) =
        englishDraftInner.replace("\"выражение\":\"kick the bucket\"", "\"выражение\":$valueJson")

    private fun withFirstTag(valueJson: String) =
        englishDraftInner.replace("\"теги\":[\"Разговорное\",\"Эвфемизм\"]", "\"теги\":[$valueJson,\"Эвфемизм\"]")

    private fun withRussianAnalog(valueJson: String) =
        englishDraftInner.replace(
            "\"аналоги\":{\"русский\":[\"Сыграть в ящик / Отбросить коньки\"],\"немецкий\":[\"den Löffel abgeben / ins Gras beißen\"]}",
            "\"аналоги\":{\"русский\":[$valueJson],\"немецкий\":[\"a\"]}",
        )

    /** The code points `$defs/nonBlank` treats as blank: control blanks and every Unicode space. */
    private val blankCodePoints = listOf(
        0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x001C, 0x001F, 0x0020,
        0x00A0, 0x1680, 0x2000, 0x2007, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000,
    )

    /** A one-character string of [codePoint], as the decoder's own text would hold it. */
    private fun blankOf(codePoint: Int): String = String(Character.toChars(codePoint))

    /** `U+XXXX`, so an assertion names the character it is about. */
    private fun nameOf(codePoint: Int): String = "U+%04X".format(codePoint)

    // ── AC1: the schema accepts exactly the two approved branches ───────────

    @Test
    fun everySourceLabelDraftDecodesToACardAndRoundTripsTheInnerObjectVerbatim() {
        val english = draftNode() to DraftLanguage.ENGLISH
        val russian = draftNode(
            язык = "русский",
            дословно = "",
            аналоги = listOf("немецкий" to listOf("den Löffel abgeben / ins Gras beißen"), "английский" to listOf("kick the bucket / kick the habit")),
        ) to DraftLanguage.RUSSIAN
        val german = draftNode(
            язык = "немецкий",
            аналоги = listOf("русский" to listOf("Сыграть в ящик / Отбросить коньки"), "английский" to listOf("kick the bucket")),
        ) to DraftLanguage.GERMAN

        for ((node, source) in listOf(english, russian, german)) {
            val inner = json.writeValueAsString(node)
            val result = decode(inner, expectedSource = source)
            assertTrue(result is DraftDecodeResult.Card, "$source: expected Card, got $result")
            val cardJson = (result as DraftDecodeResult.Card).cardJson
            assertEquals(DomainJson.readDocument(inner), DomainJson.readDocument(cardJson), "$source: cardJson must be the accepted inner object verbatim")
            assertFalse("\n" in cardJson, "cardJson must be compact, no newlines: $cardJson")
            assertFalse(cardJson.startsWith("{ "), "cardJson must not be indented: $cardJson")
        }
    }

    @Test
    fun validUnsupportedObjectIsUnsupportedPhraseWithoutCarryingItsReason() {
        // AC5 — the reason is validated but never returned, under any expected source.
        for (source in DraftLanguage.entries) {
            assertEquals(DraftDecodeResult.UnsupportedPhrase, decode(unsupportedInner, expectedSource = source), source.label)
        }
    }

    @Test
    fun onlyTheTwoApprovedBranchesValidateAndEverythingElseIsInvalid() {
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"язык":"английский"}"""), "half a draft matches neither branch")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"unsupported":false,"reason":"r"}"""), "unsupported must be true")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"unsupported":true,"reason":""}"""), "reason must not be empty")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"unsupported":true,"reason":"   "}"""), "reason must not be blank")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"unsupported":"true","reason":"r"}"""), "unsupported must be a boolean")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("""{"unsupported":true,"reason":"r","extra":1}"""), "no extra key in the unsupported object")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("{}"), "an empty object matches neither branch")
    }

    @Test
    fun theSchemaDocumentItselfAdmitsExactlyTheTwoBranchesIncludingTheirBlankRules() {
        // AC1, read off the packaged document rather than only through the decoder:
        // every blank the `$defs/nonBlank` pattern enumerates is refused wherever a
        // non-blank string is required, and nothing else about the two branches moves.
        for (codePoint in blankCodePoints) {
            val blank = blankOf(codePoint)
            val label = nameOf(codePoint)
            assertFalse(DraftCardSchema.isValid(draftNode(дословно = blank)), "английский дословно $label")
            assertFalse(
                DraftCardSchema.isValid(draftNode(язык = "немецкий", дословно = blank, аналоги = germanAnalogs)),
                "немецкий дословно $label",
            )
            assertFalse(DraftCardSchema.isValid(draftNode(выражение = blank)), "выражение $label")
            assertFalse(DraftCardSchema.isValid(draftNode(смысл = blank)), "смысл $label")
            assertFalse(DraftCardSchema.isValid(draftNode(происхождение = blank)), "происхождение $label")
            assertFalse(DraftCardSchema.isValid(draftNode(смысловые_узлы = listOf("Смерть", blank))), "смысловые_узлы item $label")
            assertFalse(DraftCardSchema.isValid(draftNode(теги = listOf("Разговорное", blank))), "теги item $label")
            assertFalse(DraftCardSchema.isValid(unsupportedVerdict(blank)), "unsupported reason $label")
        }

        assertTrue(DraftCardSchema.isValid(draftNode()), "the approved draft branch")
        assertTrue(DraftCardSchema.isValid(unsupportedVerdict("Это не устойчивое выражение.")), "the approved unsupported branch")
        assertTrue(DraftCardSchema.isValid(draftNode(культурный_код = "")), "культурный_код may be empty")
        assertTrue(DraftCardSchema.isValid(draftNode(культурный_код = "   ")), "культурный_код may hold only blanks")
        assertTrue(DraftCardSchema.isValid(draftNode(дословно = " пнуть ведро")), "a blank ahead of content is still content")
        assertTrue(
            DraftCardSchema.isValid(draftNode(язык = "русский", дословно = "", аналоги = russianAnalogs)),
            "a русский draft pins дословно to exactly empty",
        )
        assertFalse(
            DraftCardSchema.isValid(draftNode(язык = "русский", дословно = "пнуть ведро", аналоги = russianAnalogs)),
            "a русский draft with a filled дословно matches neither branch",
        )
    }

    @Test
    fun aWhitespaceOnlyUnsupportedReasonOrLiteralIsRefusedThroughTheDecoderAlike() {
        // AC1/AC5, through the wire: the schema's blank set is the decoder's, so a reason
        // or a дословно made only of U+00A0, U+202F, U+3000 or a control blank is no verdict
        // and no literal — which the ASCII-only `\s` shorthand used to read as content.
        for (codePoint in blankCodePoints) {
            val reason = json.writeValueAsString(blankOf(codePoint))
            val label = nameOf(codePoint)
            assertEquals(
                DraftDecodeResult.InvalidOutput,
                decode("""{"unsupported":true,"reason":$reason}"""),
                "unsupported reason $label must not become a verdict",
            )
            assertEquals(
                DraftDecodeResult.InvalidOutput,
                decode(withLiteral(reason)),
                "дословно $label must not become a literal",
            )
        }
        // The analog rule reads the same set: a nonbreaking space is not a segment of an analog.
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            decode(analogsWith("русский" to listOf("eins / ${blankOf(0x00A0)}"), "немецкий" to listOf("a / b"))),
            "a nonbreaking-space segment is blank",
        )
        // A verdict with real content is still a verdict, and дословно with content ahead of a
        // blank is still a literal.
        assertEquals(DraftDecodeResult.UnsupportedPhrase, decode(unsupportedInner))
        assertTrue(decode(withLiteral(json.writeValueAsString(" пнуть ведро"))) is DraftDecodeResult.Card)
    }

    // ── AC2: source label must match expectedSource ─────────────────────────

    @Test
    fun draftLanguageDisagreeingWithExpectedSourceIsInvalidOutput() {
        // AC2 — the exact ticket example: the English draft against a Russian expectation.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, expectedSource = DraftLanguage.RUSSIAN))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, expectedSource = DraftLanguage.GERMAN))
        val russianDraft = json.writeValueAsString(
            draftNode(язык = "русский", дословно = "", аналоги = listOf("немецкий" to listOf("den Löffel abgeben"), "английский" to listOf("kick the bucket"))),
        )
        assertEquals(DraftDecodeResult.InvalidOutput, decode(russianDraft, expectedSource = DraftLanguage.ENGLISH))
    }

    @Test
    fun russianDraftMustHaveAnEmptyLiteralAndOthersANonBlankOne() {
        val russianValid = draftNode(
            язык = "русский",
            дословно = "",
            аналоги = listOf("немецкий" to listOf("den Löffel abgeben"), "английский" to listOf("kick the bucket")),
        )
        assertTrue(decode(json.writeValueAsString(russianValid), DraftLanguage.RUSSIAN) is DraftDecodeResult.Card, "valid Russian draft with empty дословно")

        // A Russian draft with a filled дословно is refused (the schema pins it to "").
        russianValid.put("дословно", "буквально")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(json.writeValueAsString(russianValid), DraftLanguage.RUSSIAN), "filled дословно for a Russian draft")

        // A non-Russian draft with an empty or whitespace-only дословно is refused.
        val germanEmpty = draftNode(
            язык = "немецкий",
            дословно = "",
            аналоги = listOf("русский" to listOf("Сыграть в ящик"), "английский" to listOf("kick the bucket")),
        )
        assertEquals(DraftDecodeResult.InvalidOutput, decode(json.writeValueAsString(germanEmpty), DraftLanguage.GERMAN), "empty дословно is invalid for a non-Russian draft")

        val englishBlank = draftNode(язык = "английский", дословно = "   ")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(json.writeValueAsString(englishBlank), DraftLanguage.ENGLISH), "whitespace-only дословно is blank for a non-Russian draft")
    }

    // ── required fields, nulls, wrong types ─────────────────────────────────

    @Test
    fun everyRequiredDraftFieldMustBePresent() {
        for (field in listOf(
            "язык", "выражение", "дословно", "смысл", "происхождение",
            "культурный_код", "аналоги", "смысловые_узлы", "теги",
        )) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.remove(field) }), "missing $field must be InvalidOutput")
        }
    }

    @Test
    fun nullInAnyRequiredFieldIsInvalidOutput() {
        for (field in listOf("выражение", "смысл", "происхождение", "культурный_код", "аналоги", "смысловые_узлы", "теги")) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.putNull(field) }), "$field: null must be InvalidOutput")
        }
        // A null дословно is rejected even for a Russian draft, whose дословно is pinned to "".
        val russian = draftNode(язык = "русский", дословно = "", аналоги = listOf("немецкий" to listOf("den Löffel abgeben"), "английский" to listOf("kick the bucket")))
        russian.putNull("дословно")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(json.writeValueAsString(russian), DraftLanguage.RUSSIAN))
    }

    @Test
    fun wrongTypedFieldsAreInvalidOutput() {
        val mutations: List<(ObjectNode) -> Unit> = listOf(
            { it.put("теги", "Разговорное") },
            { it.remove("смысловые_узлы"); it.put("смысловые_узлы", "Смерть,Ирония") },
            { it.put("выражение", 5) },
            { it.put("культурный_код", 0) },
            { it.remove("аналоги"); it.put("аналоги", "русский,немецкий") },
            { it.putArray("теги").add(1).add(2) },
            { it.putObject("аналоги").putArray("русский").add(1).add(2) },
        )
        for ((index, mutate) in mutations.withIndex()) {
            val node = draftNode().also(mutate)
            assertEquals(DraftDecodeResult.InvalidOutput, decode(json.writeValueAsString(node)), "wrong-type case $index must be InvalidOutput")
        }
    }

    // ── AC6 + malformed layers, duplicates, fences, trailing ────────────────

    @Test
    fun unexpectedKeyIsAllowedInTheEnvelopeButNotInDraftContent() {
        // The envelope already carries id/model/timings/metrics/reasoning in every case, yet is accepted;
        // one more unconsumed choice field changes nothing.
        val base = String(envelopeBytes(englishDraftInner), StandardCharsets.UTF_8)
            .replaceFirst("\"index\":0,", "\"index\":0,\"logprobs\":null,")
            .toByteArray(StandardCharsets.UTF_8)
        assertTrue(
            DraftCardDecoder.decodeResponse(base, DraftLanguage.ENGLISH, 16_000) is DraftDecodeResult.Card,
            "unconsumed envelope fields must not affect decoding",
        )
        // A key outside the nine in the draft content is a shape change.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("лишнее", 1) }))
    }

    @Test
    fun duplicatePropertiesAreRefusedAtBothJsonLayers() {
        // Envelope: a repeated finish_reason next to itself.
        val duplicatedEnvelope = (
            """{"choices":[{"message":{"content":${json.writeValueAsString(unsupportedInner)}},""" +
                """"finish_reason":"stop","finish_reason":"stop"}],"usage":{"completion_tokens":10}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(duplicatedEnvelope, DraftLanguage.ENGLISH, 16_000))

        // Content: a repeated key inside the inner document.
        val duplicatedContent = unsupportedInner.dropLast(1) + ",\"unsupported\":true}"
        assertEquals(DraftDecodeResult.InvalidOutput, decode(duplicatedContent))

        // Ignored metadata is scanned too, so a repeat inside it is refused rather than skipped over.
        val duplicatedMetrics = decode(englishDraftInner, metricsJson = "\"latency\":0.1,\"latency\":0.2")
        assertEquals(DraftDecodeResult.InvalidOutput, duplicatedMetrics, "a duplicate in metrics is still a duplicate")
    }

    @Test
    fun numbersNoDecimalCanHoldAreSteppedOverInTheEnvelopeAndRefusedInTheDraft() {
        // AC3, AC4, AC6 — `1e-2147483648` is not a number BigDecimal can build and
        // `100e2147483647` is not one it can strip, so neither may be *converted* on the
        // way past it: ignored metadata is stepped over as tokens, which keeps a clean
        // stop a Card, keeps finish=length the cap signal it is, and keeps a second
        // document after the envelope an InvalidOutput instead of a throw.
        val wildMetadata = listOf(
            "\"latency\":1e-2147483648",
            "\"latency\":0e-2147483648",
            "\"latency\":100e2147483647",
            "\"latency\":1e+2147483647",
            "\"latency\":-1e-2147483648",
            "\"latency\":12345678901234567890123456789012345678901234567890",
            "\"latency\":" + "9".repeat(1_001),
        )
        for (metrics in wildMetadata) {
            assertTrue(
                decode(englishDraftInner, metricsJson = metrics) is DraftDecodeResult.Card,
                "$metrics must not decide anything about a clean stop under cap",
            )
            assertEquals(
                DraftDecodeResult.OutputLimit,
                decode(englishDraftInner, finish = "length", metricsJson = metrics),
                "$metrics with finish=length",
            )
        }

        val trailingAfterWildMetadata = (
            String(envelopeBytes(englishDraftInner, metricsJson = "\"latency\":1e-2147483648"), StandardCharsets.UTF_8) +
                """{"usage":{"completion_tokens":1}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            DraftCardDecoder.decodeResponse(trailingAfterWildMetadata, DraftLanguage.ENGLISH, 16_000),
            "a second document after the envelope is refused whatever the ignored metadata holds",
        )

        // Inside the draft a number has no branch to fit, whatever its magnitude: the schema
        // types all nine fields, so the wrong type is the answer, not a failed conversion.
        val numbers = listOf("1e-2147483648", "0e-2147483648", "100e2147483647", "1e+2147483647", "5", "5.0", "-1e-2147483648")
        for (number in numbers) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(withLiteral(number)), "дословно=$number")
            assertEquals(DraftDecodeResult.InvalidOutput, decode(withExpression(number)), "выражение=$number")
            assertEquals(DraftDecodeResult.InvalidOutput, decode(withFirstTag(number)), "теги item=$number")
            assertEquals(DraftDecodeResult.InvalidOutput, decode(withRussianAnalog(number)), "аналоги item=$number")
        }
    }

    @Test
    fun fencesAndTrailingContentMakeTheInnerDocumentNotASingleJsonObject() {
        assertEquals(DraftDecodeResult.InvalidOutput, decode("```json\n$englishDraftInner\n```"), "a fenced draft is not bare JSON")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("$englishDraftInner\n```"), "a trailing fence is not a single document")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("$englishDraftInner trailing"), "trailing tokens are refused")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner + englishDraftInner), "two documents are refused")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner.removeSuffix("}")), "a truncated object is refused")
        assertTrue(decode("$englishDraftInner   ") is DraftDecodeResult.Card, "trailing whitespace is not a trailing token")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("[1,2]"), "the inner document must be an object")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("null"), "the inner document must be an object")
        assertEquals(DraftDecodeResult.InvalidOutput, decode("42"), "the inner document must be an object")
    }

    @Test
    fun malformedUtf8InBodyIsInvalidOutput() {
        // AC6 — malformed UTF-8 is refused before any JSON is parsed.
        val truncated = byteArrayOf('{'.code.toByte(), 0xE4.toByte(), 0xB8.toByte(), 'a'.code.toByte())
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(truncated, DraftLanguage.ENGLISH, 16_000))
        val neverValid = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte())
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(neverValid, DraftLanguage.ENGLISH, 16_000))
        // A stray continuation byte appended to an otherwise valid body.
        val spliced = envelopeBytes(unsupportedInner) + 0x80.toByte()
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(spliced, DraftLanguage.ENGLISH, 16_000))
    }

    // ── reasoning_content is never the answer ───────────────────────────────

    @Test
    fun validJsonOnlyInReasoningContentIsIgnored() {
        // content omitted; reasoning_content holds a perfectly good draft, and is never consulted.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(null))
        val contentIsNumber = (
            """{"choices":[{"message":{"content":42,"reasoning_content":${json.writeValueAsString(unsupportedInner)}},""" +
                """"finish_reason":"stop"}],"usage":{"completion_tokens":10}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(contentIsNumber, DraftLanguage.ENGLISH, 16_000))
    }

    // ── AC3 / AC4: cap and finish precedence, decided before content ────────

    @Test
    fun bothCapSignalsReturnOutputLimitBeforeContentValidation() {
        // AC3 — finish_reason == length caps the run on its own, whatever the content or tokens say.
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "length", tokensJson = "10"))
        assertEquals(DraftDecodeResult.OutputLimit, decode("not json at all", finish = "length", tokensJson = "10"))
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "length", tokensJson = "\"x\""))

        // completion_tokens at or over the cap caps the run, even with a clean stop or a non-stop finish.
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "stop", tokensJson = "16000"))
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "stop", tokensJson = "16000.0"))
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "stop", tokensJson = "20000"))
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "stop", tokensJson = "1e100"))
        assertEquals(DraftDecodeResult.OutputLimit, decode("not json", finish = "stop", tokensJson = "16000"))
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "content_filter", tokensJson = "16000"))
        // One below the cap with a clean stop is not capped.
        assertTrue(decode(englishDraftInner, finish = "stop", tokensJson = "15999") is DraftDecodeResult.Card)
    }

    @Test
    fun deepAndLongIgnoredMetadataWithinTheBodyCapNeverChangeTheVerdict() {
        // T-018 — the envelope parser's nesting and name caps sit at the body bound, not at
        // Jackson's defaults of 1,000 levels and 50,000 characters: 1,001 nested arrays under
        // `metrics` and a 50,001-character ignored key decide nothing, exactly like the wild
        // numbers do — both cap signals still cap, an under-cap unsupported answer still reads
        // as unsupported, and a clean stop under cap still cards.
        val deepMetrics = "\"latency\":0.1,\"tree\":${nestedArrays(1_001)}"
        val longKeyMetrics = "\"latency\":0.1,\"${"k".repeat(50_001)}\":true"
        for (metrics in listOf(deepMetrics, longKeyMetrics)) {
            val name = if (metrics == deepMetrics) "1,001 nested arrays" else "50,001-character key"
            assertEquals(
                DraftDecodeResult.OutputLimit,
                decode(englishDraftInner, finish = "length", tokensJson = "10", metricsJson = metrics),
                "$name with finish=length",
            )
            assertEquals(
                DraftDecodeResult.OutputLimit,
                decode(englishDraftInner, tokensJson = "16000", metricsJson = metrics),
                "$name with completion_tokens at cap",
            )
            assertEquals(DraftDecodeResult.UnsupportedPhrase, decode(unsupportedInner, metricsJson = metrics), "$name with an under-cap unsupported answer")
            assertTrue(decode(englishDraftInner, metricsJson = metrics) is DraftDecodeResult.Card, "$name must not disturb a clean stop under cap")
        }
    }

    @Test
    fun malformedUtf8DuplicatesAndTrailingStayInvalidWhenTheIgnoredMetadataIsDeep() {
        // AC3's controls, re-run against a body whose ignored metadata exercises the raised
        // nesting cap: stepping past deep metadata keeps full-document syntax validation,
        // strict duplicate detection and the one-document rule intact inside it.
        val deep = nestedArrays(1_001)
        val deepMetrics = "\"latency\":0.1,\"tree\":$deep"
        val base = envelopeBytes(englishDraftInner, metricsJson = deepMetrics)
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            DraftCardDecoder.decodeResponse(base + 0x80.toByte(), DraftLanguage.ENGLISH, 16_000),
            "malformed UTF-8 after a deep-metadata envelope is still refused",
        )
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            decode(englishDraftInner, metricsJson = "$deepMetrics,\"latency\":0.1,\"latency\":0.2"),
            "a duplicate next to deep metadata is still a duplicate",
        )
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            decode(englishDraftInner, metricsJson = "\"latency\":0.1,\"tree\":[\"x\"[$deep"),
            "malformed JSON inside deep metadata is still malformed",
        )
        val trailingAfterDeep = (
            String(base, StandardCharsets.UTF_8) + """{"usage":{"completion_tokens":1}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            DraftCardDecoder.decodeResponse(trailingAfterDeep, DraftLanguage.ENGLISH, 16_000),
            "a second document after a deep-metadata envelope is refused",
        )

        // A duplicate whose two spellings agree only once JSON `\uXXXX` escapes are decoded —
        // one key in literal Cyrillic, the same key with one letter spelled as a `\uXXXX`
        // escape — proves the envelope parser keeps refusing repeated properties even with its
        // field-name canonicalization disabled: detection compares decoded names, not raw bytes
        // or interned symbols. finish=length does not outrank it, because the complete outer
        // document is validated before either cap signal is read.
        val escapedDuplicate = "\"метрики\":1,\"мет\\u0440ики\":2"
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            decode(englishDraftInner, finish = "length", tokensJson = "10", metricsJson = escapedDuplicate),
            "a duplicate that only matches after Unicode-escape decoding is still a duplicate",
        )
    }

    @Test
    fun bodiesAboveTheEnvelopeByteCapAreRefusedWhileDeepNestingInsideItStillReachesTheCapSignals() {
        // The envelope parser's caps are sized to the 1,048,576-byte body bound the decoder
        // enforces: a body above it is refused outright, while a within-bound body whose
        // ignored metadata nests deep enough to use the raised cap still answers both cap
        // signals with OutputLimit instead of exiting at the parser.
        val huge = envelopeBytes(englishDraftInner, finish = "length", tokensJson = "10", metricsJson = "\"latency\":0.1,\"tree\":${nestedArrays(600_000)}")
        assertTrue(huge.size > 1_048_576, "the control body must exceed the envelope byte cap, got ${huge.size}")
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            DraftCardDecoder.decodeResponse(huge, DraftLanguage.ENGLISH, 16_000),
            "a body above the byte cap is refused even with finish=length",
        )

        val deepMetrics = "\"latency\":0.1,\"tree\":${nestedArrays(500_000)}"
        val deepLength = envelopeBytes(englishDraftInner, finish = "length", tokensJson = "10", metricsJson = deepMetrics)
        val deepTokens = envelopeBytes(englishDraftInner, tokensJson = "16000", metricsJson = deepMetrics)
        assertTrue(deepLength.size <= 1_048_576, "the deep case must stay within the envelope byte cap, got ${deepLength.size}")
        assertEquals(
            DraftDecodeResult.OutputLimit,
            DraftCardDecoder.decodeResponse(deepLength, DraftLanguage.ENGLISH, 16_000),
            "500,000 nested arrays with finish=length",
        )
        assertEquals(
            DraftDecodeResult.OutputLimit,
            DraftCardDecoder.decodeResponse(deepTokens, DraftLanguage.ENGLISH, 16_000),
            "500,000 nested arrays with completion_tokens at cap",
        )
    }

    @Test
    fun nonStopFinishBelowTheCapIsInvalidOutput() {
        // AC4 — a clean-under-cap run must be a stop.
        for (finish in listOf("content_filter", "tool_calls", "null", "")) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = finish, tokensJson = "10"), "finish=$finish")
        }
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = null, tokensJson = "10"), "a missing finish_reason is invalid")
        val finishIsNumber = (
            """{"choices":[{"message":{"content":${json.writeValueAsString(englishDraftInner)}},""" +
                """"finish_reason":0}],"usage":{"completion_tokens":10}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(finishIsNumber, DraftLanguage.ENGLISH, 16_000))
    }

    @Test
    fun completionTokensMustBeANonNegativeIntegralCountBelowCap() {
        for (tokensJson in listOf("\"15999\"", "\"16000\"", "1.5", "-1", "-0.5", "1e100.5")) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = "stop", tokensJson = tokensJson), "tokens=$tokensJson")
        }
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = "stop", tokensJson = null), "absent completion_tokens is invalid")
        val tokensNull = (
            """{"choices":[{"message":{"content":${json.writeValueAsString(englishDraftInner)}},""" +
                """"finish_reason":"stop"}],"usage":{"completion_tokens":null}}"""
            ).toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(tokensNull, DraftLanguage.ENGLISH, 16_000))
        // A huge but usable count with a wild exponent still reads as capped, resolved without expanding it.
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "stop", tokensJson = "1E999999999"))
    }

    @Test
    fun theCapReadsACountFromItsOwnDigitsAndExponentInsteadOfConvertingIt() {
        // AC3 — the cap question is digits and an exponent, so the two spellings a decimal
        // conversion cannot even produce answer it like any other: `100e2147483647` and
        // `1e+2147483647` are far over the cap, `1.6e4` is exactly 16000, `1e4` is 1000,
        // `1.5999e4` is 15999, and `0e-2147483648` is zero.
        val hugeExponent = "9".repeat(1_001)
        val atOrAboveCap = listOf(
            "100e2147483647", "1e+2147483647", "1E999999999", "1.6e4", "16e3", "160e2", "0.16e5",
            "9".repeat(1_001), "1e+$hugeExponent",
        )
        for (tokensJson in atOrAboveCap) {
            assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, tokensJson = tokensJson), "tokens=$tokensJson")
            assertEquals(
                DraftDecodeResult.OutputLimit,
                decode(englishDraftInner, finish = "content_filter", tokensJson = tokensJson),
                "tokens=$tokensJson with a non-stop finish",
            )
        }
        for (tokensJson in listOf("1e4", "1.5999e4", "0.15999e5", "0e-2147483648", "-0", "0.0", "0", "15999", "15999.0")) {
            assertTrue(
                decode(englishDraftInner, tokensJson = tokensJson) is DraftDecodeResult.Card,
                "tokens=$tokensJson is a whole count below the cap",
            )
        }
        // AC4 — a zero that a decimal read reports as an overflow is still a usable count, so a
        // non-stop finish under the cap stays InvalidOutput rather than becoming a throw.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = "content_filter", tokensJson = "0e-2147483648"))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, finish = "tool_calls", tokensJson = "1e-2147483648"))
        // AC3 — finish=length wins before any count is read, usable or not.
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, finish = "length", tokensJson = "1e-2147483648"))
        // A fraction the exponent cannot absorb is no count at all, however it is spelled.
        for (tokensJson in listOf("1e-1", "1.5e-1", "15e-1", "15999.99", "1e-2147483648", "0.5", "0.015e2", "1e-$hugeExponent")) {
            assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, tokensJson = tokensJson), "tokens=$tokensJson")
        }
        // A whole count the exponent moves left of the point is still whole: 15e1 is 150, 150e-1 is 15.
        assertTrue(decode(englishDraftInner, tokensJson = "15e1") is DraftDecodeResult.Card, "15e1 is 150")
        assertTrue(decode(englishDraftInner, tokensJson = "150e-1") is DraftDecodeResult.Card, "150e-1 is 15")
        // A cap of zero caps every run that reports a count, and a cap of zero with no count is not a cap.
        assertEquals(DraftDecodeResult.OutputLimit, decode(englishDraftInner, tokenCap = 0, tokensJson = "0"), "zero cap, zero count")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(englishDraftInner, tokenCap = 0, tokensJson = null), "zero cap, no count")
    }

    @Test
    fun aMissingConsumedChoicePathIsInvalidUnlessACapSignalFires() {
        val noMessage = """{"choices":[{"finish_reason":"stop"}],"usage":{"completion_tokens":10}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(noMessage, DraftLanguage.ENGLISH, 16_000))
        val emptyChoices = """{"choices":[],"usage":{"completion_tokens":10}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(emptyChoices, DraftLanguage.ENGLISH, 16_000))
        // A token at the cap still wins over a missing finish/content path.
        val capNoChoices = """{"usage":{"completion_tokens":16000}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.OutputLimit, DraftCardDecoder.decodeResponse(capNoChoices, DraftLanguage.ENGLISH, 16_000))
    }

    @Test
    fun onlyTheExactEnvelopeStructureCanSupplyConsumedFields() {
        val content = json.writeValueAsString(unsupportedInner)
        val message = """"message":{"content":$content}"""
        val usage = """"usage":{"completion_tokens":10}"""
        val stopChoice = """{"finish_reason":"stop",$message}"""
        fun decodeEnvelope(envelope: String): DraftDecodeResult =
            DraftCardDecoder.decodeResponse(envelope.toByteArray(StandardCharsets.UTF_8), DraftLanguage.ENGLISH, 16_000)

        val invalidEnvelopes = listOf(
            """{"choices":{"0":$stopChoice},$usage}""",
            """{"choices":[null,$stopChoice],$usage}""",
            """{"choices":[{$message}],$usage,"choices/0/finish_reason":"stop"}""",
            """{"choices":[{"finish_reason":"stop"}],$usage,"choices/0/message/content":$content}""",
            """{"choices":[$stopChoice],"usage/completion_tokens":10}""",
        )
        for (envelope in invalidEnvelopes) {
            assertEquals(DraftDecodeResult.InvalidOutput, decodeEnvelope(envelope), envelope)
        }
        assertEquals(
            DraftDecodeResult.OutputLimit,
            decodeEnvelope("""{"choices":[{"finish_reason":"length",$message}],$usage,"choices/0/finish_reason":"stop"}"""),
        )
        assertEquals(
            DraftDecodeResult.InvalidOutput,
            decodeEnvelope("""{"choices":[{"finish_reason":"content_filter",$message}],$usage,"choices/0/finish_reason":"length"}"""),
        )
    }

    // ── analog exact sets and delimiter boundaries ──────────────────────────

    @Test
    fun analogsMustCarryExactlyTheTwoOtherSourceLabels() {
        // For English the set is {русский, немецкий}; the draft's own label does not belong.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("a / b"), "английский" to listOf("c / d"))))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("a / b"))), "must carry both other labels")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("французский" to listOf("a"), "немецкий" to listOf("c"))), "a label outside the three is a wrong property")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("a"), "немецкий" to listOf("c"), "английский" to listOf("e"))), "three properties exceeds maxProperties")
    }

    @Test
    fun analogStringMustSplitIntoOneToThreeNonBlankSegments() {
        // A three-segment analog passes; a single segment passes.
        assertTrue(decode(analogsWith("русский" to listOf("eins / zwei / drei"), "немецкий" to listOf("a / b"))) is DraftDecodeResult.Card)
        assertTrue(decode(analogsWith("русский" to listOf("eins"), "немецкий" to listOf("a / b"))) is DraftDecodeResult.Card)
        // A delimiter at either edge leaves a blank segment, and a blank middle segment fails.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("eins / "), "немецкий" to listOf("a / b"))))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf(" / eins"), "немецкий" to listOf("a / b"))))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("eins /   / drei"), "немецкий" to listOf("a / b"))))
        // Four segments exceeds the bound.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("eins / zwei / drei / vier"), "немецкий" to listOf("a / b"))))
        // Three array items, or an empty array, fail the 1-2 bound before the segment rule.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("a", "b", "c"), "немецкий" to listOf("d"))))
        assertEquals(DraftDecodeResult.InvalidOutput, decode(analogsWith("русский" to listOf("a / b"), "немецкий" to emptyList<String>())))
    }

    // ── смысл sentence and word boundaries ──────────────────────────────────

    @Test
    fun meaningMustBeExactlyOneSentence() {
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("смысл", "Первое предложение. Второе предложение.") }), "two sentences")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("смысл", "Одно! Два? Три.") }), "three sentences")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("смысл", "   ") }), "a blank meaning has no sentence")
        assertTrue(decode(draftText { it.put("смысл", "\n  Умереть.  \n") }) is DraftDecodeResult.Card, "surrounding whitespace is still one sentence")
    }

    @Test
    fun meaningWordCountIsBoundedToOneToTwentyFiveWords() {
        fun words(count: Int) = (1..count).joinToString(" ") { "слово" }
        assertTrue(decode(draftText { it.put("смысл", words(1)) }) is DraftDecodeResult.Card, "one word is a valid meaning")
        assertTrue(decode(draftText { it.put("смысл", words(25)) }) is DraftDecodeResult.Card, "25 words is the upper bound")
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("смысл", words(26)) }), "26 words exceeds the bound")
        // Punctuation and ellipsis carry no letter or digit, so they yield zero words.
        assertEquals(DraftDecodeResult.InvalidOutput, decode(draftText { it.put("смысл", "( ... ).") }))
    }

    // ── AC7: no hard character-count ceiling on a valid draft ───────────────

    @Test
    fun aLongButWellFormedDraftIsStillACard() {
        // AC7 — ~1800 characters of cultural code is far past the ~900-character guidance, yet accepted.
        val long = draftNode(
            культурный_код = "код ".repeat(600),
            происхождение = "предположительно восходит к " + "долгим рассказам ".repeat(120) + ".",
        )
        val result = decode(json.writeValueAsString(long))
        assertTrue(result is DraftDecodeResult.Card, "no character-count rule may refuse a well-formed draft: $result")
    }

    // ── failure results carry no payload ────────────────────────────────────

    @Test
    fun failureResultsCarryNoContentReasonOrDiagnosticsInTheirStringForm() {
        val invalid = decode(draftText { it.put("смысл", "Первое. Второе.") })
        assertEquals("InvalidOutput", invalid.toString())
        assertFalse("Первое" in invalid.toString(), "no content text in a failure's string form")

        val unsupported = decode(unsupportedInner)
        assertEquals("UnsupportedPhrase", unsupported.toString())
        assertFalse("устойчивое" in unsupported.toString(), "the unsupported reason must not appear")

        assertEquals("OutputLimit", decode(englishDraftInner, finish = "length").toString())
    }

    @Test
    fun aCardPrintsAsCardAndKeepsItsJsonInOneField() {
        // The accepted draft is the model's answer: naming the verdict must not print it,
        // so a coordinator logging a result logs the verdict and not the card.
        val result = decode(englishDraftInner)
        assertTrue(result is DraftDecodeResult.Card, "expected a Card")
        assertEquals("Card", result.toString())
        assertFalse("kick the bucket" in result.toString(), "the draft stays out of the result's string form")
        val card = result as DraftDecodeResult.Card
        assertTrue("kick the bucket" in card.cardJson, "cardJson still carries the accepted object")
        assertEquals(card, decode(englishDraftInner), "equality still compares the card itself")
    }

    @Test
    fun cardJsonIsTheInnerObjectAloneSerializedCompactly() {
        val result = decode(englishDraftInner)
        val cardJson = (result as DraftDecodeResult.Card).cardJson
        assertFalse("finish_reason" in cardJson, "cardJson holds the inner object only")
        assertFalse("completion_tokens" in cardJson, "cardJson holds the inner object only")
        assertEquals(json.writeValueAsString(DomainJson.readDocument(englishDraftInner)), cardJson)
    }
}
