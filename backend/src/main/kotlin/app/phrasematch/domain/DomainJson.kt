package app.phrasematch.domain

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.type.LogicalType
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * The one strict JSON configuration every PhraseMatch wire type reads and
 * writes with, so "reject unknown request properties" (§4), "exactly one
 * JSON document per body or `data:` line", "reject wrong type", and the
 * canonical-UTC timestamp form are the same behavior in storage, provider,
 * HTTP, and tests.
 *
 * What it pins down:
 * - unknown properties are errors, never ignored;
 * - required wire fields are required: a missing creator property or a `null`
 *   for a non-null Kotlin field is invalid input, not a default — §4's error
 *   envelope always carries `code`, `message`, `retryable`, and a history page
 *   always carries `nextBefore` (explicitly `null` at the end of history);
 * - scalars do not coerce across types: a number or boolean where a string
 *   is expected is invalid input, `"1"` is not an integer, and `retryable` is
 *   a JSON boolean — `null`, `0` and `"false"` are wrong-typed input;
 * - an integer is a contract integer: a JSON number with no fractional part, so
 *   `revision: 1.5` is a rejection rather than the `1` Jackson's stock `long`
 *   reader truncates it to, while `1.0` stays a valid revision because that is
 *   exactly what the schema's `integer` type admits;
 * - a JSON number enters a tree as the exact decimal its text spells, never as
 *   the nearest `double`: `1.0000000000000001` is still not `1` and
 *   `9007199254740993.0` is still not `9007199254740992` once [readDocument]
 *   has built the node, so a document validated as a tree and decoded onward
 *   carries the number it was submitted with rather than one the tree factory
 *   rounded into it (the same exactness [ContractIntegerDeserializer] reads from
 *   the parser directly, so both paths answer alike for every number);
 * - wire enums accept only their exact contract labels: Jackson's built-in
 *   enum lookup trims the incoming text before matching — so `" ru "` and
 *   `[" de ","en"]` would decode as valid selections — and no feature turns
 *   that trimming off, so each wire enum gets its own deserializer;
 * - UUIDs are contract UUID strings: the dashed hex form of the contract's
 *   `UUID_PATTERN`, never Jackson's accepted Base64 encoding;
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
        mapper.enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        mapper.enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        // A JSON number keeps the decimal its text spells. Jackson's default
        // tree factory reads a float token as the nearest `double`, which rounds
        // `1.0000000000000001` to `1.0` and `9007199254740993.0` to
        // `9007199254740992.0` before any contract rule looks at them — so a card
        // decoded from a [readDocument] tree would have passed the integer rule on
        // `1` and reported a revision one less than the document's, exactly the
        // silent value change [ContractIntegerDeserializer] exists to refuse.
        mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

        // §4 rejects wrong-typed input; Jackson's default coercion quietly
        // accepts `123` where a string and `"1"` where a number belong.
        for (shape in listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
            mapper.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail)
        }
        mapper.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail)

        // `retryable` is a JSON boolean in the contract's envelopes: null is
        // refused by FAIL_ON_NULL_FOR_PRIMITIVES, and these refusals keep
        // `"true"`, `0` and `1.5` from coercing into a boolean either.
        for (shape in listOf(CoercionInputShape.String, CoercionInputShape.Integer, CoercionInputShape.Float)) {
            mapper.coercionConfigFor(LogicalType.Boolean).setCoercion(shape, CoercionAction.Fail)
        }

        val wireModule = SimpleModule("PhraseMatchWire")
            .addSerializer(Instant::class.java, CanonicalInstantSerializer)
            .addDeserializer(Instant::class.java, CanonicalInstantDeserializer)
            .addDeserializer(UUID::class.java, CanonicalUuidDeserializer)
            // A Kotlin `Long` wire field compiles to a primitive `long`, so both
            // spellings get the reader: whichever type Jackson resolves for the
            // property, the contract's integer rule applies.
            .addDeserializer(Long::class.javaPrimitiveType!!, ContractIntegerDeserializer)
            .addDeserializer(Long::class.javaObjectType, ContractIntegerDeserializer)
        // The label maps are built from each enum's own `wireValue` — the same
        // spelling `@JsonProperty` makes Jackson write — so the accepted set
        // cannot drift from the emitted one.
        wireModule.wireEnum(SourceLanguage::class.java, SourceLanguage.entries.associateBy { it.wireValue })
        wireModule.wireEnum(TargetLanguage::class.java, TargetLanguage.entries.associateBy { it.wireValue })
        wireModule.wireEnum(OriginStatus::class.java, OriginStatus.entries.associateBy { it.wireValue })
        wireModule.wireEnum(ServedFrom::class.java, ServedFrom.entries.associateBy { it.wireValue })
        wireModule.wireEnum(ApiErrorCode::class.java, ApiErrorCode.entries.associateBy { it.wireValue })
        wireModule.wireEnum(LookupStreamErrorCode::class.java, LookupStreamErrorCode.entries.associateBy { it.wireValue })
        mapper.registerModule(wireModule)
    }

    /**
     * Parses exactly one JSON document from [text]: trailing tokens are an error,
     * and every number is the exact decimal its text spelled, so a tree built here
     * carries no rounding of its own into the validation or the decode after it.
     */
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

    /**
     * The contract's integer type — `card.schema.json` makes `revision`
     * `{"type":"integer","minimum":1}` — means "a number with no fractional
     * part", which is a different question from "which JSON token is this":
     * `1`, `1.0` and `2e1` are all valid revisions there, and only a nonzero
     * fraction such as `1.5` is not. Jackson's stock `long` reader accepts
     * `1.5` and truncates it to `1`, so a card could be read back with a
     * revision it never had; this reader rejects such input before [Card] is
     * constructed.
     *
     * Exact decimal text (JsonParser's `getDecimalValue`) decides, not a binary
     * float: a double would round away the digits that make a value
     * non-integral, and a number past `Long.MAX_VALUE` is reported instead of
     * wrapped into a wrong long by truncation. Magnitude is therefore capped by
     * the JVM, not by the contract: the schema puts no maximum on `revision`, so
     * a value too wide for a `Long` is a JVM-side rejection.
     *
     * Magnitude is settled by comparison and only then by conversion, because a
     * `BigDecimal` comparison reads the precision and scale a number already
     * carries while decimal arithmetic on it writes its digits out. A document
     * may spell a revision with an exponent — `1e1000000000`, which `BigDecimal`
     * keeps compactly as the digit `1` at scale `-1000000000` — and a decimal
     * test on it would materialise a billion digits before discovering the
     * revision does not fit a `Long`. [longValueExact] then does the conversion
     * and the fractional test in one step: it throws for a nonzero fraction as
     * well as for an out-of-range magnitude, and the comparison has already
     * refused the out-of-range case, so a throw here can only mean the number
     * carried a fraction.
     */
    private object ContractIntegerDeserializer : JsonDeserializer<Long>() {
        private val LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE)
        private val LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE)

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long {
            val token = p.currentToken()
            if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT) {
                throw MismatchedInputException.from(
                    p,
                    java.lang.Long::class.java,
                    "a contract integer must be a JSON number, found $token",
                )
            }
            val value = p.decimalValue
            // A magnitude a `Long` cannot hold, refused from its precision and
            // scale — no digit of it is ever written out.
            if (value.compareTo(LONG_MIN) < 0 || value.compareTo(LONG_MAX) > 0) {
                throw MismatchedInputException.from(
                    p,
                    java.lang.Long::class.java,
                    "${p.text} is a number too wide for a Long revision",
                )
            }
            return try {
                value.longValueExact()
            } catch (fraction: ArithmeticException) {
                throw MismatchedInputException.from(
                    p,
                    java.lang.Long::class.java,
                    "${p.text} is not an integer: the contract's integer type accepts a number " +
                        "with no fractional part and never truncates one",
                )
            }
        }

        // An explicit JSON null reaches getNullValue rather than deserialize; a
        // contract integer has no null value, and the inherited default would
        // hand the Kotlin creator a null for a non-null `Long`.
        override fun getNullValue(ctxt: DeserializationContext): Long =
            throw MismatchedInputException.from(
                ctxt.parser,
                java.lang.Long::class.java,
                "a contract integer must be a JSON number; null is not one",
            )
    }

    /** Registers [ExactWireEnumDeserializer] for one wire enum type. */
    private fun <T> SimpleModule.wireEnum(contractClass: Class<T>, labels: Map<String, T>) {
        addDeserializer(contractClass, ExactWireEnumDeserializer(contractClass, labels))
    }

    /**
     * A deserializer for one wire enum that accepts exactly the contract
     * labels and nothing else — the built-in one trims the submitted text
     * first, which would let `" ru "` or `[" de ","en"]` through as valid
     * language selections (§4 says invalid selection, so a padded label is a
     * rejection, not a typo to forgive). Wrong JSON types are refused too,
     * which `FAIL_ON_NUMBERS_FOR_ENUMS` did for numbers until this
     * deserializer replaced the built-in one.
     */
    private class ExactWireEnumDeserializer<T>(
        private val contractClass: Class<T>,
        private val byLabel: Map<String, T>,
    ) : JsonDeserializer<T>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T =
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                throw MismatchedInputException.from(
                    p,
                    contractClass,
                    "${contractClass.simpleName} must be a contract label string, found ${p.currentToken()}",
                )
            } else {
                byLabel[p.text]
                    ?: throw MismatchedInputException.from(
                        p,
                        contractClass,
                        "\"${p.text}\" is not a contract value of ${contractClass.simpleName}; " +
                            "expected one of ${byLabel.keys.sorted()}",
                    )
            }

        // Jackson routes an explicit JSON null to getNullValue instead of
        // deserialize; a contract enum has no null value, so null is refused
        // here too rather than injected as a Kotlin null.
        override fun getNullValue(ctxt: DeserializationContext): T =
            throw MismatchedInputException.from(
                ctxt.parser,
                contractClass,
                "${contractClass.simpleName} must be a contract label string; null is not one",
            )
    }

    /**
     * The contract's `UUID_PATTERN`: eight dashed groups of hex digits, either
     * case, nothing else. Jackson's built-in UUID reader also decodes Base64
     * (16 raw bytes as a string) and would happily invent a different UUID for
     * `"ZYSJsn822AWKAmxfHpu0Jw=="`, so the dashed form is enforced here —
     * `Card.id` and `LookupAccepted.requestId` are contract strings (§4).
     */
    private val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private object CanonicalUuidDeserializer : JsonDeserializer<UUID>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UUID {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                throw MismatchedInputException.from(p, UUID::class.java, "a UUID must be a JSON string, found ${p.currentToken()}")
            }
            if (!CANONICAL_UUID.matches(p.text)) {
                throw MismatchedInputException.from(
                    p,
                    UUID::class.java,
                    "\"${p.text}\" is not a UUID string in the contract's dashed hex form (padded or Base64 text is not one)",
                )
            }
            return UUID.fromString(p.text)
        }
    }
}
