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
 * Cyrillic is written as itself (the file is UTF-8); none of it uses `ё`, so no
 * NFC/NFD composition is in play.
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
     * `reasoning_content` are always present so every case proves they are ignored.
     */
    private fun envelopeBytes(content: String?, finish: String? = "stop", tokensJson: String? = "100"): ByteArray {
        val message = StringBuilder("\"role\":\"assistant\"")
        message.append(",\"reasoning_content\":").append(json.writeValueAsString("""{"unsupported":true,"reason":"ignored"}"""))
        if (content != null) message.append(",\"content\":").append(json.writeValueAsString(content))

        val choice = StringBuilder("\"index\":0,\"message\":{").append(message).append("}")
        if (finish != null) choice.append(",\"finish_reason\":").append(json.writeValueAsString(finish))

        val usage = StringBuilder("\"completion_tokens_details\":{\"reasoning_tokens\":5}")
        if (tokensJson != null) usage.insert(0, "\"completion_tokens\":$tokensJson,")

        val envelope =
            """{"id":"chatcmpl-1","model":"draft-1","timings":{"total_ms":42},""" +
                """"metrics":{"latency":0.1},"choices":[{$choice}],"usage":{$usage}}"""
        return envelope.toByteArray(StandardCharsets.UTF_8)
    }

    private fun decode(
        inner: String?,
        expectedSource: DraftLanguage = DraftLanguage.ENGLISH,
        tokenCap: Int = 16_000,
        finish: String? = "stop",
        tokensJson: String? = "100",
    ): DraftDecodeResult =
        DraftCardDecoder.decodeResponse(envelopeBytes(inner, finish, tokensJson), expectedSource, tokenCap)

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

    /** The canonical draft's compact text after [mutate], or as-is when [mutate] is null. */
    private fun draftText(mutate: ((ObjectNode) -> Unit)? = null): String {
        val node = draftNode()
        mutate?.invoke(node)
        return json.writeValueAsString(node)
    }

    private fun analogsWith(vararg entries: Pair<String, List<String>>) =
        json.writeValueAsString(draftNode(аналоги = entries.toList()))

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
    fun aMissingConsumedChoicePathIsInvalidUnlessACapSignalFires() {
        val noMessage = """{"choices":[{"finish_reason":"stop"}],"usage":{"completion_tokens":10}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(noMessage, DraftLanguage.ENGLISH, 16_000))
        val emptyChoices = """{"choices":[],"usage":{"completion_tokens":10}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.InvalidOutput, DraftCardDecoder.decodeResponse(emptyChoices, DraftLanguage.ENGLISH, 16_000))
        // A token at the cap still wins over a missing finish/content path.
        val capNoChoices = """{"usage":{"completion_tokens":16000}}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(DraftDecodeResult.OutputLimit, DraftCardDecoder.decodeResponse(capNoChoices, DraftLanguage.ENGLISH, 16_000))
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
        // Whitespace-only meaning passes the schema (minLength 1) yet has no sentence.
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
    fun cardJsonIsTheInnerObjectAloneSerializedCompactly() {
        val result = decode(englishDraftInner)
        val cardJson = (result as DraftDecodeResult.Card).cardJson
        assertFalse("finish_reason" in cardJson, "cardJson holds the inner object only")
        assertFalse("completion_tokens" in cardJson, "cardJson holds the inner object only")
        assertEquals(json.writeValueAsString(DomainJson.readDocument(englishDraftInner)), cardJson)
    }
}
