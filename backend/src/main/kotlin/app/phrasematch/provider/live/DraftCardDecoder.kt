package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.networknt.schema.resource.DisallowSchemaLoader
import java.math.BigDecimal
import java.math.RoundingMode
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

    companion object {
        /** The label → language lookup, so a source label never decodes as a fuzzy match. */
        private val byLabel: Map<String, DraftLanguage> = entries.associateBy { it.label }

        /** The language spelled exactly by [candidate], or null when no language spells itself so. */
        fun fromLabel(candidate: String): DraftLanguage? = byLabel[candidate]
    }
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
 * `toString()`.
 */
internal sealed interface DraftDecodeResult {
    data class Card(val cardJson: String) : DraftDecodeResult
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
 * `usage.completion_tokens_details`, or any other field) is read as an inert
 * tree and never inspected: a tree has no notion of an unknown property, so
 * "allow runtime metadata outside the consumed fields" needs no relaxation. An
 * answer that lives only in `reasoning_content` is not an answer.
 *
 * ## Pipeline, in the order the acceptance criteria require
 *
 * 1. **Decode the bytes as UTF-8 with reporting**, so a sequence that is not
 *    valid UTF-8 fails here ([DraftDecodeResult.InvalidOutput]) rather than
 *    arriving as a replacement character the JSON layer would accept, or report
 *    for the wrong reason.
 * 2. **Parse the envelope** with a strict local mapper ([strictMapper]): one
 *    complete JSON *object*, duplicate properties refused, trailing tokens
 *    refused. Extra runtime fields are allowed by the tree read; a duplicate of
 *    any of them is still refused.
 * 3. **Cap check before any content** (AC3): `finish_reason` exactly `length`,
 *    or `usage.completion_tokens` a *usable* count (a JSON integer, non-negative,
 *    with no fractional part — `1.0` counts, `"1"` and `1.5` do not) at least
 *    [tokenCap]; either one returns [DraftDecodeResult.OutputLimit]. This runs
 *    before the content is even looked at.
 * 4. **The strict stop path** (AC4, AC2): every result that is not capped must
 *    carry `finish_reason` exactly `stop`, a usable completion-token count, and
 *    a textual `message.content`; anything else is [DraftDecodeResult.InvalidOutput].
 *    A non-stop finish under the cap lands here, and so does a missing or
 *    wrong-typed consumed field.
 * 5. **Decode the content** as a second strict complete JSON *object*: a fenced,
 *    trailing, duplicated, or malformed inner document is
 *    [DraftDecodeResult.InvalidOutput]. Fences are never stripped — the runtime puts
 *    bare JSON in `content`, so a fence is a malformed answer.
 * 6. **Validate against the schema** [DraftCardSchema] (AC1): the two disjoint
 *    branches, each forbidding nulls and additional properties. An object
 *    matching the unsupported branch is [DraftDecodeResult.UnsupportedPhrase]; one
 *    matching the draft branch goes on to the semantic layer.
 * 7. **The semantic layer JSON Schema cannot express**: `язык` equals
 *    [expectedSource]'s label; every `аналоги` string splits on the literal
 *    ` / ` into 1–3 segments, each non-blank; `смысл` is exactly one sentence
 *    and 1–25 words by the Russian-locale [BreakIterator]. Accept →
 *    [DraftDecodeResult.Card] carrying the compact JSON of the inner object, verbatim.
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
     * Decodes [body] — the already-bounded response body — for the lookup whose
     * expected source language is [expectedSource], treating [tokenCap] as the
     * completion-token ceiling at or above which the run counts as capped.
     */
    fun decodeResponse(body: ByteArray, expectedSource: DraftLanguage, tokenCap: Int): DraftDecodeResult {
        val text = decodeUtf8OrNull(body) ?: return DraftDecodeResult.InvalidOutput
        val envelope = strictMapper().readDocumentOrNull(text) ?: return DraftDecodeResult.InvalidOutput
        if (!envelope.isObject) return DraftDecodeResult.InvalidOutput

        val finishReason = envelope.childOrNull("choices")?.childOrNull(0)?.path("finish_reason")
        val completionTokens = envelope.childOrNull("usage")?.childOrNull("completion_tokens")

        // AC3 — both cap signals are decided before the content is touched.
        if (finishReason.isExactText("length")) return DraftDecodeResult.OutputLimit
        val usableTokens = completionTokens.usableCount()
        if (usableTokens != null && !usableTokens.belowCap(tokenCap)) return DraftDecodeResult.OutputLimit

        // AC4 — every non-capped result must be a clean stop with all three consumed fields.
        if (!finishReason.isExactText("stop")) return DraftDecodeResult.InvalidOutput
        if (usableTokens == null) return DraftDecodeResult.InvalidOutput
        val content = envelope.childOrNull("choices")?.childOrNull(0)?.childOrNull("message")?.childOrNull("content")
        if (content == null || !content.isTextual) return DraftDecodeResult.InvalidOutput

        val draft = strictMapper().readDocumentOrNull(content.textValue()) ?: return DraftDecodeResult.InvalidOutput
        if (!draft.isObject) return DraftDecodeResult.InvalidOutput

        // AC1 — the two disjoint branches, run through the Draft 2020-12 schema before any semantic rule.
        if (DraftCardSchema.violations(draft).isNotEmpty()) return DraftDecodeResult.InvalidOutput

        return when (branchOf(draft)) {
            Branch.UNSUPPORTED -> DraftDecodeResult.UnsupportedPhrase
            Branch.DRAFT ->
                if (draftViolations(draft, expectedSource).isEmpty()) {
                    DraftDecodeResult.Card(compactJson(draft))
                } else {
                    DraftDecodeResult.InvalidOutput
                }
        }
    }

    // ── envelope field reads ────────────────────────────────────────────────

    /** True when this node is exactly the JSON string [expected] — never a trimmed match. */
    private fun JsonNode?.isExactText(expected: String): Boolean = this != null && isTextual && textValue() == expected

    /** The child named [field], or null when it is absent (a JSON null node counts as absent too). */
    private fun JsonNode.childOrNull(field: String): JsonNode? = get(field)?.orNullNodeToNull()

    /** The child at array [index], or null when this node is not an array or has no element there. */
    private fun JsonNode.childOrNull(index: Int): JsonNode? = if (isArray) get(index)?.orNullNodeToNull() else null

    private fun JsonNode.orNullNodeToNull(): JsonNode? = if (isNull) null else this

    /**
     * The completion-token count the cap check and the strict path may read —
     * its exact value, or null when the node is not a usable count. A usable
     * count is a JSON integer token (`1` and `1.0`, never `"1"`, `1.5`, or a
     * boolean) that is non-negative with no fractional part. Absent, null,
     * textual, negative, or fractional are not usable. Whether a node *is* a
     * usable count and whether it *reaches the cap* are separate questions:
     * this answers only the first, so the cap check and the strict path can
     * differ on the second for the same node.
     */
    private fun JsonNode?.usableCount(): BigDecimal? {
        if (this == null || !isNumber) return null
        val value = decimalValue() ?: return null
        if (value.signum() < 0) return null
        // Integrality is decided by the value's *minimal* scale, never by
        // expanding it: stripTrailingZeros is exact and cheap, and a number with
        // a huge negative scale — `1e1000000000` — is integral once its scale is
        // at most zero, with no need to materialize a billion digits.
        return if (value.stripTrailingZeros().scale() <= 0) value else null
    }

    /**
     * True when this count is strictly below [tokenCap]. The comparison is done
     * by decimal magnitude first so a number written with a wild exponent —
     * `1e1000000000`, which `BigDecimal` keeps as one digit at a huge scale —
     * is settled without expanding it; only after the magnitudes match are the
     * digits compared, and a draft token count whose magnitude does match an
     * [Int] cap is small enough to compare directly.
     */
    private fun BigDecimal.belowCap(tokenCap: Int): Boolean {
        val cap = BigDecimal.valueOf(tokenCap.toLong())
        val magnitude = precision() - scale()
        if (magnitude > MAX_LONG_MAGNITUDE) return magnitudeGreaterThanOrEqual(cap) == false
        return this < cap
    }

    /** This count's comparison to [cap] by decimal magnitude, without ever materializing an expanded value. */
    private fun BigDecimal.magnitudeGreaterThanOrEqual(cap: BigDecimal): Boolean {
        val thisExp = precision() - scale() - 1L
        val capExp = cap.precision() - cap.scale() - 1L
        if (thisExp != capExp) return thisExp > capExp
        val minScale = minOf(scale(), cap.scale())
        return setScale(minScale, RoundingMode.UNNECESSARY).compareTo(cap.setScale(minScale, RoundingMode.UNNECESSARY)) >= 0
    }

    // ── content decode ──────────────────────────────────────────────────────

    private enum class Branch { UNSUPPORTED, DRAFT }

    /**
     * Which schema branch [draft] took. The schema guarantees exactly one of the
     * two matches before this runs, and the branches share no property, so the
     * presence of `unsupported` is a complete test.
     */
    private fun branchOf(draft: JsonNode): Branch = if (draft.has("unsupported")) Branch.UNSUPPORTED else Branch.DRAFT

    /**
     * Compact JSON for the inner object [draft] alone — no fences, no
     * indentation, and no reformatting of any accepted value, which is what
     * "preserve accepted text" and "the validated inner object alone" mean.
     */
    private fun compactJson(draft: JsonNode): String = strictMapper().writeValueAsString(draft)

    // ── semantic layer (the rules JSON Schema cannot express) ───────────────

    /**
     * Every semantic complaint about a schema-valid draft [draft], empty when it
     * is a sound draft for [expectedSource]. Reported by field path so the rules
     * read like the schema's, though only emptiness is ever tested: a non-empty
     * list is [DraftDecodeResult.InvalidOutput] and the messages themselves never
     * surface, honoring "diagnostics stay out."
     */
    private fun draftViolations(draft: JsonNode, expectedSource: DraftLanguage): List<String> {
        val violations = mutableListOf<String>()
        val language = draft["язык"]?.takeIf { it.isTextual }?.let { DraftLanguage.fromLabel(it.textValue()) }
        if (language == null) {
            violations += "язык: not a source label the draft schema admits"
        } else if (language != expectedSource) {
            violations += "язык: must be ${expectedSource.label}, the language of the lookup"
        }

        for ((path, value) in listOf(
            "выражение" to draft.textValueOrNull("выражение"),
            "происхождение" to draft.textValueOrNull("происхождение"),
        )) {
            if (value.isNullOrBlank()) violations += "$path: must be a non-blank string"
        }

        // дословно: exactly empty for a Russian draft, non-blank otherwise. The schema pins the Russian
        // side to "" and only constrains non-blank-ness of the other labels down here.
        val literal = draft.textValueOrNull("дословно")
        val languageFound = language
        if (languageFound != null) {
            val sourceLabel = languageFound.label
            if (languageFound == DraftLanguage.RUSSIAN) {
                if (!literal.isNullOrEmpty()) violations += "дословно: must be empty for a Russian draft"
            } else if (literal.isNullOrBlank()) {
                violations += "дословно: must not be blank for a $sourceLabel draft"
            }
        }

        for ((path, items) in listOf(
            "смысловые_узлы" to draft["смысловые_узлы"],
            "теги" to draft["теги"],
        )) {
            items?.elementsList()?.forEachIndexed { index, item ->
                if (!item.isTextual || item.textValue().isBlank()) {
                    violations += "$path[$index]: must be a non-blank string"
                }
            }
        }

        violations += analogViolations(draft["аналоги"], language)
        violations += meaningViolations(draft.textValueOrNull("смысл").orEmpty())
        return violations
    }

    private fun JsonNode.textValueOrNull(field: String): String? = get(field)?.takeIf { it.isTextual }?.textValue()

    /** An array's children as a materialized list, so they can be indexed in violation messages. */
    private fun JsonNode.elementsList(): List<JsonNode> = elements().asSequence().toList()

    /**
     * The `аналоги` rules: the object must name exactly the two source labels
     * [language] is not — the schema already pins that key set, so this reads as
     * parity — and every entry (itself a 1–2 item array the schema already
     * shaped) splits on the literal ` / ` into 1–3 segments, each holding
     * something other than whitespace. The split keeps empty segments, so a ` / `
     * at either edge is a blank segment and a failure.
     */
    private fun analogViolations(analogs: JsonNode?, language: DraftLanguage?): List<String> {
        if (analogs == null || !analogs.isObject || language == null) return emptyList()
        val expected = DraftLanguage.entries.map { it.label }.filterNot { it == language.label }.sorted()
        val actual = analogs.fieldNames().asSequence().toList().sorted()
        if (actual != expected) {
            return listOf("аналоги: must carry exactly the two other source labels")
        }
        val violations = mutableListOf<String>()
        for (label in expected) {
            analogs[label]?.elementsList()?.forEachIndexed { index, item ->
                if (!item.isTextual) {
                    violations += "аналоги.$label[$index]: must be a string"
                } else {
                    val segments = item.textValue().split(ANALOG_DELIMITER)
                    if (segments.size !in 1..3 || segments.any { it.isBlank() }) {
                        violations += "аналоги.$label[$index]: must split into 1-3 non-blank segments"
                    }
                }
            }
        }
        return violations
    }

    /**
     * `смысл` must read as one sentence of 1–25 words, measured by the
     * Russian-locale [BreakIterator]. Whitespace-only sentence pieces are ignored
     * so trailing or leading blanks never form a second sentence, and only word
     * pieces carrying a Unicode letter or digit are counted — so brackets and
     * terminal punctuation (the contract's own examples read `… ( … ).`) are
     * never mistaken for words, and `.` inside `…` never inflates the count.
     */
    private fun meaningViolations(meaning: String): List<String> {
        val sentences = BreakIterator.getSentenceInstance(RUSSIAN_LOCALE).segmentsOf(meaning).countNot { it.isBlank() }
        if (sentences != 1) return listOf("смысл: must be exactly one sentence")
        val words = BreakIterator.getWordInstance(RUSSIAN_LOCALE).segmentsOf(meaning).count { it.hasLetterOrDigit() }
        if (words !in 1..MAX_MEANING_WORDS) return listOf("смысл: must carry 1-$MAX_MEANING_WORDS words")
        return emptyList()
    }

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

    /**
     * Parse [text] as exactly one JSON tree with the strict mapper, or return
     * null when it is not a single complete, duplicate-free JSON document — the
     * one shape both JSON layers must have. Reading with `reader()` (as
     * [DomainJson.readDocument] does) is what makes trailing tokens an error
     * even for a tree, so `{…}{…}` and a fenced `…` never pass.
     */
    private fun ObjectMapper.readDocumentOrNull(text: String): JsonNode? =
        try {
            reader().readValue(text, JsonNode::class.java)
        } catch (@Suppress("SwallowedException") notOneDocument: JacksonException) {
            null
        }

    /**
     * A mapper fresh for each parse, holding only what decoding requires: exact
     * decimal numbers, strict duplicate detection at the parser *and* the tree,
     * and refusal of any trailing token — so "one JSON document per layer" and
     * "no property repeated in an object" hold identically for the envelope and
     * the inner content. Built from [DomainJson.newMapper], which already pins
     * numbers to the decimal their text spells; nothing here needs coercion or a
     * wire enum, since both layers are read as trees.
     */
    private fun strictMapper(): ObjectMapper =
        DomainJson.newMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    private const val ANALOG_DELIMITER = " / "
    private const val MAX_MEANING_WORDS = 25

    /** Decimal digits in the widest value a `Long` holds — the guard that keeps an absurd exponent compact. */
    private const val MAX_LONG_MAGNITUDE = 19

    private val RUSSIAN_LOCALE = Locale.forLanguageTag("ru")
}

/**
 * The Draft 2020-12 document for the private draft format, compiled once. The
 * packaged classpath copy is the only definition; every `$ref` in it is an
 * internal pointer, and remote resolution is denied without a connection — the
 * same loader sealing [app.phrasematch.domain.CardContentSchema] uses, so a
 * stray external `$ref` is refused rather than fetched. English violation text
 * on any host locale keeps this layer's diagnostics stable.
 */
private object DraftCardSchema {
    /** The `$id` of the packaged document, which is also the only IRI the loader will answer. */
    const val IRI: String = "https://schema.phrasematch.local/draft/draft-card.schema.json"

    /** Classpath location of the packaged document (under `backend/src/main/resources/draft/`). */
    const val CLASSPATH: String = "draft/draft-card.schema.json"

    private val schema: JsonSchema by lazy { compile() }

    /** JSON-Pointer violations of [draft], empty when it matches exactly one of the two branches. */
    fun violations(draft: JsonNode): List<String> =
        schema.validate(draft)
            .map { message ->
                val location = message.instanceLocation.toString()
                "$location: ${message.message.removePrefix("$location: ")}"
            }
            .sorted()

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
