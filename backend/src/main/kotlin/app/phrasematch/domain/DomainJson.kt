package app.phrasematch.domain

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.type.LogicalType
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.time.Instant

/**
 * The one strict JSON configuration every PhraseMatch wire type reads and
 * writes with, so "reject unknown request properties" (§4), "exactly one
 * JSON document per body or `data:` line", "reject wrong type", and the
 * canonical-UTC timestamp form are the same behavior in storage, provider,
 * HTTP, and tests.
 *
 * What it pins down:
 * - unknown properties are errors, never ignored;
 * - scalars do not coerce across types: a number or boolean where a string
 *   is expected is invalid input, and `"1"` is not an integer;
 * - enums accept only contract spellings, never numeric ordinals;
 * - `Instant` values are read and written only in the [CanonicalUtc] form
 *   (a custom (de)serializer pair, not a Jackson default date setting);
 * - [readDocument] refuses trailing tokens, which is what makes "the data
 *   line must hold one JSON object" enforceable.
 *
 * Kotlin data classes with wire-exact field names need no `@JsonProperty`
 * here; the contract spellings live in the types themselves.
 */
object DomainJson {
    val mapper: ObjectMapper = newMapper()

    /** A fresh copy with the same configuration, for callers that need their own instance. */
    fun newMapper(): ObjectMapper = baseMapper().registerKotlinModule().also { applyContractRules(it) }

    private fun baseMapper(): ObjectMapper = ObjectMapper()

    private fun applyContractRules(mapper: ObjectMapper) {
        mapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        mapper.enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        // §4 rejects wrong-typed input; Jackson's default coercion quietly
        // accepts `123` where a string and `"1"` where a number belong.
        for (shape in listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
            mapper.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail)
        }
        mapper.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail)

        mapper.registerModule(
            SimpleModule("PhraseMatchWire")
                .addSerializer(Instant::class.java, CanonicalInstantSerializer)
                .addDeserializer(Instant::class.java, CanonicalInstantDeserializer),
        )
    }

    /** Parses exactly one JSON document from [text]; trailing tokens are an error. */
    fun readDocument(text: String): JsonNode = mapper.reader().readValue(text, JsonNode::class.java)

    private object CanonicalInstantSerializer : JsonSerializer<Instant>() {
        override fun serialize(value: Instant, gen: JsonGenerator, serializers: SerializerProvider) {
            gen.writeString(CanonicalUtc.format(value))
        }
    }

    private object CanonicalInstantDeserializer : JsonDeserializer<Instant>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Instant =
            CanonicalUtc.parse(p.text)
    }
}
