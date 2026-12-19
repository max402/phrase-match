package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.ObjectReader
import com.fasterxml.jackson.databind.ObjectWriter
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.networknt.schema.resource.DisallowSchemaLoader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.ByteBuffer
import java.text.BreakIterator
import java.util.Locale

/**
 * The three source labels the private draft format may carry, each with the
 * exact Russian spelling its `язык` field uses. The public
 * [app.phrasematch.domain.SourceLanguage] admits only `ru` for a lookup request,
 * but the draft schema itself spans all three labels — so a draft that answered
 * in a language the request never selected must still decode into a *named*
 * verdict ([DraftDecodeResult.InvalidOutput], via the source-match rule in
 * [DraftCardDecoder]) rather than blow up as a parse error. Keeping the three
 * labels here, parallel to [DraftDecodeResult] and independent of the wire enum,
 * is what lets the decoder distinguish "wrong language" from "malformed JSON."
 *
 * [label] is the exact, untrimmed spelling compared against `язык`: a padded or
 * mis-cased label is a mismatch, not a typo to forgive, exactly as the wire enum
 * treats a padded `" ru "`.
 */
internal enum class DraftLanguage(val label: String) {
    RUSSIAN("русский"),
    GERMAN("немецкий"),
    ENGLISH("английский"),
    ;
}

/**
 * The outcome of decoding one bounded non-streaming draft response, as four
 * distinct codes so a reviewer never has to guess why a draft was refused and a
 * caller can give each its own behavior:
 *
 * - [Card] — a complete, structurally and semantically valid draft, carried as
 *   the compact JSON of the validated inner object alone.
 * - [UnsupportedPhrase] — the model's clean "this is not a set phrase" verdict.
 *   Its `reason` is validated but deliberately *not* carried: nothing about the
 *   rejected input leaks back through the result or its string form.
 * - [OutputLimit] — the run hit its token ceiling: `finish_reason` was exactly
 *   `length`, or a usable completion-token count reached the cap. Decided before
 *   any content is parsed, so a truncated answer reads as a limit, not a parse
 *   failure.
 * - [InvalidOutput] — everything that could not become a draft: malformed
 *   UTF-8, a malformed or duplicated or trailing JSON layer, a missing or
 *   wrong-typed consumed field, a non-stop finish under the cap, a schema
 *   rejection, or a semantic rejection. Diagnostics are kept out here too.
 *
 * The three data objects carry no payload precisely so that no content text,
 * unsupported reason, or parser/schema message can reach a failure result or a
 * `toString()`, and [Card] overrides its own `toString()` for the same reason:
 * the accepted draft is reachable through [Card.cardJson], never by printing the
 * result it came in on.
 */
internal sealed interface DraftDecodeResult {
    /**
     * A valid draft, as the compact JSON of the validated inner object alone.
     *
     * [toString] is a constant: the draft's own text is the model's answer, and a
     * result logged in ordinary coordinator logging must not carry it — the
     * ticket's "contents stay out of results and string representations" covers
     * the accepted card as much as the refused ones. Callers that need the text
     * read [cardJson].
     */
    data class Card(val cardJson: String) : DraftDecodeResult {
        override fun toString(): String = "Card"
    }

    data object UnsupportedPhrase : DraftDecodeResult
    data object OutputLimit : DraftDecodeResult
    data object InvalidOutput : DraftDecodeResult
}

/**
 * Decodes the already-bounded body of one non-streaming draft generation into a
 * [DraftDecodeResult], without ever consulting the model's reasoning as an
 * answer. The runtime envelope contributes exactly three consumed paths —
 * `choices[0].finish_reason`, `usage.completion_tokens`, and
 * `choices[0].message.content` — and everything the runtime attaches alongside
 * them (`metrics`, `timings`, `reasoning_content`,
 * `usage.completion_tokens_details`, or any other field) is read past and never
 * turned into a value: an answer that lives only in `reasoning_content` is not an
 * answer, and metadata the decoder never reads must not be able to decide
 * anything — not even by being a number too wide to convert.
 *
 * ## Pipeline, in the order the acceptance criteria require
 *
 * 1. **Decode the bytes as UTF-8 with reporting**, so a sequence that is not
 *    valid UTF-8 fails here ([DraftDecodeResult.InvalidOutput]) rather than
 *    arriving as a replacement character the JSON layer would accept, or report
 *    for the wrong reason.
 * 2. **Scan the envelope** token by token with the strict parser ([envelopeFactory]):
 *    one complete JSON *object*, duplicate properties refused at every depth,
 *    nothing allowed after it. Every token is still visited, so the parser's own
 *    checks cover the ignored runtime metadata too; only the three consumed paths
 *    are ever read out, and each of them as *text* — `usage.completion_tokens` as
 *    the JSON number's own digits and exponent, never as a decimal.
 * 3. **Cap check before any content** (AC3): `finish_reason` exactly `length`, or
 *    `usage.completion_tokens` spelling a non-negative whole count that reaches
 *    [tokenCap] — decided from that count's digits and exponent, so
 *    `1e-2147483648` and `100e2147483647`, which `BigDecimal` cannot build or
 *    strip, answer the cap question instead of throwing. Either signal returns
 *    [DraftDecodeResult.OutputLimit], before the content is even looked at.
 * 4. **The strict stop path** (AC4): every result that is not capped must carry
 *    `finish_reason` exactly `stop`, a non-negative whole completion-token count,
 *    and a textual `message.content`; anything else is
 *    [DraftDecodeResult.InvalidOutput]. A non-stop finish under the cap lands here,
 *    and so does a missing or wrong-typed consumed field.
 * 5. **Decode the content** as a second strict complete JSON *object*: a fenced,
 *    trailing, duplicated, or malformed inner document is
 *    [DraftDecodeResult.InvalidOutput]. Fences are never stripped — the runtime puts
 *    bare JSON in `content`, so a fence is a malformed answer.
 * 6. **Validate against the schema** [DraftCardSchema] (AC1): the two disjoint
 *    branches, each forbidding nulls and additional properties. The schema's answer
 *    is taken as yes-or-no; its messages are diagnostics and stay out. An object
 *    matching the unsupported branch is [DraftDecodeResult.UnsupportedPhrase]; one
 *    matching the draft branch goes on to the semantic layer.
 * 7. **The three rules JSON Schema cannot state**, as a single yes/no: `язык`
 *    equals [expectedSource]'s label; every `аналоги` string splits on the literal
 *    ` / ` into 1–3 segments, none blank; `смысл` is exactly one sentence of 1–25
 *    words by the Russian-locale [BreakIterator]. Accept →
 *    [DraftDecodeResult.Card] carrying the compact JSON of the inner object, verbatim.
 *    Nothing else is re-checked: a required field, a null, a wrong type, an array's
 *    length, `культурный_код`'s emptiness and a non-Russian `дословно`'s non-blankness
 *    are the schema's guarantees, so a change to the draft shape moves one document
 *    rather than a document plus a mirror of it here.
 *
 * The prompt and review guidance — keep Russian wording, canonical phrasing, a
 * factually grounded origin, a short `unsupported` reason, and roughly 900
 * characters of draft text — is what the model is asked to honor and what a human
 * reviewer judges. This decoder enforces only the structural and semantic rules
 * above and imposes **no hard character-count ceiling**, so the ~900-character
 * target stays guidance and never becomes a rejection threshold (AC7).
 */
internal object DraftCardDecoder {
    /**
     * Decodes [body] — the response body, which the caller bounds and which this
     * decoder itself refuses above [MAX_ENVELOPE_BYTES] bytes — for the lookup
     * whose expected source language is [expectedSource], treating [tokenCap] as
     * the completion-token ceiling at or above which the run counts as capped.
     */
    fun decodeResponse(body: ByteArray, expectedSource: DraftLanguage, tokenCap: Int): DraftDecodeResult {
        // The envelope parser's name-length and nesting caps are sized to MAX_ENVELOPE_BYTES,
        // so a body above that bound is refused here, before it could meet those caps.
        if (body.size > MAX_ENVELOPE_BYTES) return DraftDecodeResult.InvalidOutput
        val text = decodeUtf8OrNull(body) ?: return DraftDecodeResult.InvalidOutput
        val envelope = readEnvelope(text) ?: return DraftDecodeResult.InvalidOutput

        // AC3 — both cap signals are decided before the content is touched.
        if (envelope.finishReason == FINISH_LENGTH) return DraftDecodeResult.OutputLimit
        val reportedTokens = TokenCount.ofOrNull(envelope.tokensRaw)
        if (reportedTokens != null && reportedTokens.atOrAbove(tokenCap)) return DraftDecodeResult.OutputLimit

        // AC4 — every non-capped result must be a clean stop with all three consumed fields.
        if (envelope.finishReason != FINISH_STOP) return DraftDecodeResult.InvalidOutput
        if (reportedTokens == null) return DraftDecodeResult.InvalidOutput
        val content = envelope.contentText ?: return DraftDecodeResult.InvalidOutput

        val draft = readDraft(content) ?: return DraftDecodeResult.InvalidOutput

        // AC1 — the two disjoint branches, run through the Draft 2020-12 schema before any semantic rule.
        if (!DraftCardSchema.isValid(draft)) return DraftDecodeResult.InvalidOutput

        return when {
            isUnsupportedVerdict(draft) -> DraftDecodeResult.UnsupportedPhrase
            draftAcceptable(draft, expectedSource) -> DraftDecodeResult.Card(compactWriter.writeValueAsString(draft))
            else -> DraftDecodeResult.InvalidOutput
        }
    }

    // ── envelope scan ───────────────────────────────────────────────────────

    /** The three consumed envelope paths, each captured as the text it arrived as. */
    private class EnvelopeFacts {
        /** `choices[0].finish_reason`, when it is a JSON string; any other shape leaves it null. */
        var finishReason: String? = null

        /** `choices[0].message.content`, when it is a JSON string. */
        var contentText: String? = null

        /** `usage.completion_tokens` as a JSON number's own text; absent or non-numeric leaves it null. */
        var tokensRaw: String? = null
    }

    /**
     * The envelope as [EnvelopeFacts], or null when [text] is not exactly one
     * complete, duplicate-free JSON *object*. The parser walks the whole outer
     * document — every token is requested, so its duplicate detection and the
     * document's structure are validated inside the ignored metadata as well —
     * and nothing but the three consumed paths is ever converted: a runtime
     * metric spelled `1e-2147483648` is a token to step over, not a decimal to
     * build, which is why a value no `BigDecimal` can hold cannot fail the read
     * or outrank a cap signal.
     */
    private fun readEnvelope(text: String): EnvelopeFacts? =
        try {
            envelopeFactory.createParser(text).use { parser -> scanEnvelope(parser) }
        } catch (@Suppress("SwallowedException") notOneDocument: JacksonException) {
            null
        }

    private fun scanEnvelope(parser: JsonParser): EnvelopeFacts? {
        if (parser.nextToken() != JsonToken.START_OBJECT) return null
        val facts = EnvelopeFacts()
        parser.scanObject { field ->
            when (field) {
                "choices" -> scanChoices(parser, facts)
                "usage" -> parser.scanObject { usageField ->
                    if (usageField == "completion_tokens" && parser.currentToken().isNumeric) {
                        facts.tokensRaw = parser.text
                    }
                }
            }
        }
        return if (parser.nextToken() == null) facts else null
    }

    private fun scanChoices(parser: JsonParser, facts: EnvelopeFacts) {
        if (parser.currentToken() != JsonToken.START_ARRAY || parser.nextToken() == JsonToken.END_ARRAY) return
        parser.scanObject { field ->
            when (field) {
                "finish_reason" -> if (parser.currentToken() == JsonToken.VALUE_STRING) {
                    facts.finishReason = parser.text
                }
                "message" -> parser.scanObject { messageField ->
                    if (messageField == "content" && parser.currentToken() == JsonToken.VALUE_STRING) {
                        facts.contentText = parser.text
                    }
                }
            }
        }
        parser.skipChildren()
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            parser.skipChildren()
        }
    }

    /** Visits direct properties from their value tokens and skips any unconsumed containers. */
    private inline fun JsonParser.scanObject(readField: (String) -> Unit) {
        if (currentToken() != JsonToken.START_OBJECT) return
        while (nextToken() == JsonToken.FIELD_NAME) {
            val field = currentName()
            nextToken()
            readField(field)
            skipChildren()
        }
    }

    // ── branch routing and the semantic layer ───────────────────────────────

    /**
     * Whether the schema-valid [draft] took the unsupported branch — decided by
     * `unsupported` alone, because the schema admits exactly one of the two
     * branches, keeps their property sets apart, and forbids nulls, so the key is
     * either that branch's boolean or absent from a nine-field draft.
     */
    private fun isUnsupportedVerdict(draft: JsonNode): Boolean = draft.has("unsupported")

    /**
     * Whether a schema-valid [draft] is a sound draft for [expectedSource]: its
     * `язык` spells [expectedSource]'s label, every `аналоги` string splits into
     * acceptable segments, and its `смысл` reads as one sentence of an allowed
     * number of words. Answered as one yes/no because the only thing a caller
     * does with it is decide between [DraftDecodeResult.Card] and
     * [DraftDecodeResult.InvalidOutput]; the schema already guarantees every other
     * property, type and length, so repeating those here would only be a second
     * place to keep in step with the schema.
     */
    private fun draftAcceptable(draft: JsonNode, expectedSource: DraftLanguage): Boolean =
        draft.textValueOrNull("язык") == expectedSource.label &&
            analogSegmentsAcceptable(draft["аналоги"]) &&
            meaningAcceptable(draft.textValueOrNull("смысл").orEmpty())

    private fun JsonNode.textValueOrNull(field: String): String? = get(field)?.takeIf { it.isTextual }?.textValue()

    /**
     * The `аналоги` rule the schema cannot state: every entry — each already a
     * 1–2 item array of non-blank strings per the schema — splits on the literal
     * ` / ` into 1–3 segments, none of them blank. The split keeps empty
     * segments, so a ` / ` at either edge is a blank segment and a failure.
     */
    private fun analogSegmentsAcceptable(analogs: JsonNode?): Boolean {
        if (analogs == null) return false
        for (entries in analogs.elements()) {
            for (item in entries.elements()) {
                if (!item.textValue().segmentSetAcceptable()) return false
            }
        }
        return true
    }

    /** True when the literal [ANALOG_DELIMITER] splits this into 1–3 segments, none blank. */
    private fun String.segmentSetAcceptable(): Boolean {
        val segments = split(ANALOG_DELIMITER)
        return segments.size in 1..3 && segments.none { it.isBlankText() }
    }

    /**
     * `смысл` must read as one sentence of 1–25 words, measured by the
     * Russian-locale [BreakIterator]. Whitespace-only sentence pieces are ignored
     * so trailing or leading blanks never form a second sentence, and only word
     * pieces carrying a Unicode letter or digit are counted — so brackets and
     * terminal punctuation (the contract's own examples read `… ( … ).`) are
     * never mistaken for words, and `.` inside `…` never inflates the count.
     */
    private fun meaningAcceptable(meaning: String): Boolean {
        val sentences = BreakIterator.getSentenceInstance(RUSSIAN_LOCALE).segmentsOf(meaning).countNot { it.isBlankText() }
        if (sentences != 1) return false
        val words = BreakIterator.getWordInstance(RUSSIAN_LOCALE).segmentsOf(meaning).count { it.hasLetterOrDigit() }
        return words in 1..MAX_MEANING_WORDS
    }

    /**
     * The schema's `$defs/nonBlank` definition read from the other side: this text
     * is blank exactly when it holds no character outside the set that definition's
     * pattern enumerates — every character Java and Kotlin report as whitespace or
     * as a Unicode space ([Character.isWhitespace] union [Character.isSpaceChar]).
     * The ASCII-only `\s` shorthand would call U+00A0 and U+202F content; both
     * layers here call them blank, so an `unsupported` reason or an analog segment
     * made only of them fails in the schema and in these rules alike.
     */
    private fun String.isBlankText(): Boolean =
        codePoints().allMatch { Character.isWhitespace(it) || Character.isSpaceChar(it) }

    // ── primitives ──────────────────────────────────────────────────────────

    /** [body] as UTF-8 text, or null when it is not valid UTF-8 (report, never replace). */
    private fun decodeUtf8OrNull(body: ByteArray): String? {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(body)).toString()
        } catch (@Suppress("SwallowedException") malformed: CharacterCodingException) {
            null
        }
    }

    /** The boundaries [iterator] cuts [text] into, empty segments preserved. */
    private fun BreakIterator.segmentsOf(text: String): List<String> {
        setText(text)
        val out = mutableListOf<String>()
        var start = first()
        while (true) {
            val end = next()
            if (end == BreakIterator.DONE) break
            out += text.substring(start, end)
            start = end
        }
        return out
    }

    /** The count of elements for which [predicate] is false. */
    private inline fun <T> Iterable<T>.countNot(predicate: (T) -> Boolean): Int = count { !predicate(it) }

    private fun String.hasLetterOrDigit(): Boolean = codePoints().anyMatch { Character.isLetterOrDigit(it) }

    // ── the cap read ────────────────────────────────────────────────────────

    /**
     * A reported completion-token count, read from the JSON text it arrived as and
     * never from a decimal conversion. `1e-2147483648` is not a number
     * `BigDecimal` can build (its string reader throws on the exponent) and
     * `100e2147483647` is not one it can strip (its `stripTrailingZeros`
     * overflows), yet both are simple facts about digits and an exponent — which
     * is all the cap check ever needs.
     *
     * [significant] is the value's digits with every leading and trailing zero
     * removed. An empty [significant] is zero. A non-negative [pointExponent]
     * gives the number of implied trailing zeros, clamped outside the range
     * needed to decide wholeness and compare with an Int cap.
     */
    private class TokenCount private constructor(val significant: String, val pointExponent: Long) {
        companion object {
            private val ZERO = TokenCount("", 0L)

            /**
             * [raw] — a `usage.completion_tokens` number token's own JSON text — as a
             * count, or null when it spells no non-negative whole one: no number at
             * all, a negative value, or a fraction the exponent cannot absorb.
             */
            fun ofOrNull(raw: String?): TokenCount? {
                if (raw == null) return null
                val unsigned = raw.removePrefix("-")
                val exponentAt = unsigned.indexOfFirst { it == 'e' || it == 'E' }
                val mantissa = if (exponentAt < 0) unsigned else unsigned.substring(0, exponentAt)
                val fraction = mantissa.substringAfter('.', missingDelimiterValue = "")
                val digits = mantissa.substringBefore('.') + fraction
                // 0, -0, 0.0 and 0e-99999999999999 alike: zero is whole and non-negative.
                if (digits.all { it == '0' }) return ZERO
                if (unsigned.length != raw.length) return null // a negative count reports no count
                // Beyond this bound, a nonzero value is fractional or exceeds every Int cap.
                val exponentBound = digits.length.toLong() + 10L
                val exponentText = if (exponentAt < 0) "0" else unsigned.substring(exponentAt + 1)
                val exponent = exponentText.toLongOrNull()?.coerceIn(-exponentBound, exponentBound)
                    ?: if (exponentText.startsWith('-')) -exponentBound else exponentBound
                val withoutTrailingZeros = digits.trimEnd('0')
                val trailingZeroCount = digits.length - withoutTrailingZeros.length
                val significant = withoutTrailingZeros.trimStart('0')
                val shift = fraction.length.toLong() - trailingZeroCount
                val pointExponent = exponent - shift
                return if (pointExponent < 0) null else TokenCount(significant, pointExponent)
            }
        }

        /** True when this count is at or above [tokenCap]: digit count first, digits only on a tie. */
        fun atOrAbove(tokenCap: Int): Boolean {
            if (tokenCap <= 0) return true // every reported count is non-negative
            if (significant.isEmpty()) return false // zero sits below every positive cap
            val capDigits = tokenCap.toString() // a positive cap's own digits, never its sign
            val digitCount = significant.length.toLong() + pointExponent
            val capDigitCount = capDigits.length.toLong()
            if (digitCount != capDigitCount) return digitCount > capDigitCount
            // Same length: compare at equal length, spelling out the count's implied low-order
            // zeros. significant is never longer than capDigits once the digit counts tie.
            return significant + "0".repeat(capDigits.length - significant.length) >= capDigits
        }
    }

    // ── the one mapper, configured once ─────────────────────────────────────

    /**
     * The single mapper this decoder reads and writes with, built and fully
     * configured before anything can borrow it, so a decode allocates no mapper of
     * its own: [envelopeFactory] scans the envelope, [documentReader] reads the inner
     * object, [compactWriter] writes the accepted card.
     *
     * It adds exactly what decoding needs to [DomainJson.newMapper]'s strictness —
     * duplicate detection at the parser (so a repeated property is refused whether
     * a tree builder reads it or this decoder's scan walks past it), the tree's own
     * duplicate check, and refusal of any trailing token — and drops one thing:
     * exact-decimal floats. This decoder reads trees, never wire values, and the
     * draft format has no number-typed field at all, so pinning decimals could only
     * ever *fail* here — a float token with a wild exponent is not a number
     * `BigDecimal` can build. Reading floats as doubles instead keeps the inner read
     * total, and a wrong-typed number is still refused: the schema types every one of
     * the nine fields, and a double is not a string.
     */
    private val strictMapper: ObjectMapper = DomainJson.newMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .disable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    /**
     * The envelope parser's own bounds, set to [MAX_ENVELOPE_BYTES] — the body cap
     * [decodeResponse] enforces — instead of Jackson's defaults, because no name
     * or nesting level inside a body of that size can exceed the body itself: a
     * 1,001-deep array under `metrics` or a 50,001-character ignored key is then
     * a fact about ignored metadata, not a parser rejection that outranks a cap
     * signal. The caps stay real (they are the byte bound, not unbounded): they
     * just no longer bite below it. Number length is unlimited for the same reason
     * the scan never converts numerics, and the default string-value cap already
     * sits far above the body bound.
     *
     * Field-name canonicalization is off on this factory only. Jackson interns every
     * distinct property name into a shared symbol table and, with its symbol-hash
     * overflow guard on, throws a [com.fasterxml.jackson.core.exc.StreamConstraintsException]
     * once enough distinct names collide — a limit set by the *count* of distinct
     * names, not their byte length, so a body well under [MAX_ENVELOPE_BYTES] can still
     * be rejected for the shape of its ignored metadata before a cap signal is read.
     * Dropping canonicalization removes that name-count wall. Strict duplicate
     * detection is untouched: the parser compares decoded property names by value, so
     * a key spelled literally and the same key spelled with `𐈀`-style Unicode escapes
     * still collide and are refused (see `DraftCardDecoderTest`). The inner reader
     * keeps the mapper's own canonicalized factory, where a tree never lets a
     * near-collision decide anything.
     */
    private val envelopeFactory = strictMapper.factory.copy()
        .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
        .setStreamReadConstraints(
            strictMapper.factory.streamReadConstraints().rebuild()
                .maxNumberLength(Int.MAX_VALUE)
                .maxNestingDepth(MAX_ENVELOPE_BYTES)
                .maxNameLength(MAX_ENVELOPE_BYTES)
                .build(),
        )

    /** Reads one complete, duplicate-free JSON document as a tree: the inner draft. */
    private val documentReader: ObjectReader = strictMapper.readerFor(JsonNode::class.java)

    /**
     * Writes the accepted inner object alone as compact JSON: no fences, no
     * indentation, and no reformatting of any accepted value — which is what
     * "preserve accepted text" and "the validated inner object alone" mean.
     */
    private val compactWriter: ObjectWriter = strictMapper.writer()

    /**
     * The inner draft as a tree, or null when [content] is not a single complete,
     * duplicate-free JSON document — the one shape both JSON layers must have.
     * Reading with a reader is what makes trailing tokens an error even for a tree,
     * so `{…}{…}` and a fenced `…` never pass; a number the draft format has no room
     * for arrives as a harmless wrong-typed node and the schema refuses it.
     */
    private fun readDraft(content: String): JsonNode? =
        try {
            documentReader.readValue(content, JsonNode::class.java)
        } catch (@Suppress("SwallowedException") notOneDocument: JacksonException) {
            null
        }

    /** Byte ceiling for one envelope body: [decodeResponse] refuses larger inputs, and the envelope parser's name-length and nesting caps are sized to it. */
    private const val MAX_ENVELOPE_BYTES = 1_048_576

    private const val FINISH_STOP = "stop"
    private const val FINISH_LENGTH = "length"

    private const val ANALOG_DELIMITER = " / "
    private const val MAX_MEANING_WORDS = 25

    private val RUSSIAN_LOCALE = Locale.forLanguageTag("ru")
}

/**
 * The Draft 2020-12 document for the private draft format, compiled once. The
 * packaged classpath copy is the only definition; every `$ref` in it is an
 * internal pointer, and remote resolution is denied without a connection — the
 * same loader sealing [app.phrasematch.domain.CardContentSchema] uses, so a stray
 * external `$ref` is refused rather than fetched.
 *
 * The decoder only ever asks [isValid], so the library's violation messages are
 * collected and dropped: they are diagnostics, and the ticket keeps diagnostics out
 * of failure results. The English-locale config rides along so that any message the
 * library does collect reads the same on every host. `DraftCardDecoderTest` reaches
 * through [isValid] to pin the branches themselves, the way `CardValidationTest`
 * reaches into [app.phrasematch.domain.CardContentSchema]'s compiled document.
 */
internal object DraftCardSchema {
    /** The `$id` of the packaged document, which is also the only IRI the loader will answer. */
    const val IRI: String = "https://schema.phrasematch.local/draft/draft-card.schema.json"

    /** Classpath location of the packaged document (under `backend/src/main/resources/draft/`). */
    const val CLASSPATH: String = "draft/draft-card.schema.json"

    private val schema: JsonSchema by lazy { compile() }

    /** True when [draft] matches exactly one of the two approved branches. */
    internal fun isValid(draft: JsonNode): Boolean = schema.validate(draft).isEmpty()

    private fun compile(): JsonSchema {
        val document = DomainJson.mapper.readTree(resourceText(CLASSPATH))
        val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
            builder.schemaLoaders { loaders ->
                loaders.schemas { iri -> if (iri == IRI) resourceText(CLASSPATH) else null }
                // A null from the allowlist loader falls through to the factory's URI loader in 1.5.9,
                // which would open a connection; this loader never answers null, so it seals the chain
                // against every remote $ref.
                loaders.add(DisallowSchemaLoader.getInstance())
            }
        }
        val config = SchemaValidatorsConfig.builder().locale(Locale.ENGLISH).build()
        return factory.getSchema(document, config)
    }

    private fun resourceText(resource: String): String {
        val stream = DraftCardSchema::class.java.getClassLoader().getResourceAsStream(resource)
            ?: throw IllegalStateException(
                "missing classpath resource $resource — backend/src/main/resources/draft packages it onto the classpath",
            )
        return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }
}
