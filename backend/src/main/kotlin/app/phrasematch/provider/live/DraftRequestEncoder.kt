package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import com.fasterxml.jackson.core.JsonProcessingException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * The deterministic request encoder of the draft path (T-018): one
 * [DraftConfig] and one [LookupRequest] in, the exact bytes of the
 * non-streaming chat-completions body out. No transport, no clock, no I/O —
 * the same inputs always produce the same [MAX_BODY_BYTES]-bounded payload,
 * which is what makes the encoded request testable down to its last byte.
 *
 * The body is exactly five fields (D1): `model`, two `messages`,
 * `stream=false`, `max_tokens=16000`, and
 * `chat_template_kwargs={"enable_thinking":true}` — the approved 16,000-token
 * cap counts reasoning and answer tokens together, so reasoning must be on.
 * The system message is the verbatim configured prompt, two LF characters,
 * and the fixed unsupported-expression suffix; the user message is the
 * [DomainJson] serialization of the original [LookupRequest], so the phrase
 * reaches the model exactly as submitted, spaces included.
 *
 * Both the prompt limit and this body limit are measured in UTF-8 bytes
 * (AC3): the encoded text stops at the first byte past [MAX_BODY_BYTES], and
 * [encode] returns `null` — "the request exceeds 65,536 bytes" — rather than
 * trimming anything. The encoded payload appears in no string representation
 * here (AC4): the object's `toString` is the default one and the body itself
 * is only ever handed to the transport as bytes.
 */
internal object DraftRequestEncoder {

    /** The D1 per-attempt completion-token cap, reasoning and answer alike. */
    private const val MAX_TOKENS = 16_000

    /** The D1 request body limit: 64 KiB, measured in UTF-8 bytes. */
    const val MAX_BODY_BYTES = 65_536

    /**
     * The fixed suffix appended to every system prompt: the model's contract
     * for input generation cannot serve. Pinned verbatim (T-018) — the model
     * answers with exactly this JSON object and nothing else when it cannot
     * help.
     */
    private const val UNSUPPORTED_SUFFIX =
        "Если выражение не поддерживается, верни только JSON-объект " +
            "{\"unsupported\":true,\"reason\":\"<краткая причина по-русски>\"}. " +
            "Не добавляй других полей или текста."

    /**
     * Encodes [request] against [config], or returns `null` when the encoded
     * body would exceed [MAX_BODY_BYTES] UTF-8 bytes: 65,536 bytes encodes
     * to bytes, 65,537 to `null`. The embedded request serialization is
     * capped at the same limit, and either serialization that reaches
     * byte 65,537 refuses the request (AC3).
     */
    fun encode(config: DraftConfig, request: LookupRequest): ByteArray? {
        val userContent = serializeCapped(request)?.toString(Charsets.UTF_8) ?: return null
        val body = DomainJson.mapper.createObjectNode()
        body.put("model", config.model)
        val messages = body.putArray("messages")
        messages.addObject()
            .put("role", "system")
            .put("content", config.prompt + "\n\n" + UNSUPPORTED_SUFFIX)
        messages.addObject()
            .put("role", "user")
            .put("content", userContent)
        body.put("stream", false)
        body.put("max_tokens", MAX_TOKENS)
        body.putObject("chat_template_kwargs").put("enable_thinking", true)
        return serializeCapped(body)
    }

    /**
     * Serializes [value] to UTF-8 bytes by streaming Jackson's character
     * output through a UTF-8 writer into a capped byte sink, so an oversized
     * input costs at most [MAX_BODY_BYTES] of memory and encoding work — the
     * sink refuses the write that would carry it past the limit and
     * serialization stops there, without ever materializing the full document
     * (AC3). Returns `null` when the limit is reached.
     */
    private fun serializeCapped(value: Any): ByteArray? {
        val sink = CappedUtf8Sink(MAX_BODY_BYTES)
        try {
            val writer = OutputStreamWriter(sink, Charsets.UTF_8)
            val generator = DomainJson.mapper.createGenerator(writer)
            DomainJson.mapper.writeValue(generator, value)
            generator.flush()
            writer.flush()
        } catch (overflow: BodyLimitReached) {
            // The refusal surfaces unwrapped when it escapes on the explicit
            // flush; either way it means "the limit was reached".
            return null
        } catch (wrapped: JsonProcessingException) {
            // Jackson wraps whatever the stream throws mid-serialization; only
            // the sink's own refusal becomes a null — any other failure
            // still propagates.
            val reached = generateSequence<Throwable>(wrapped) { it.cause }.any { it === BodyLimitReached }
            if (!reached) throw wrapped
            return null
        }
        return sink.toByteArray()
    }

    /** A byte sink that throws the moment a write would carry it past its limit. */
    private class CappedUtf8Sink(private val limit: Int) : OutputStream() {
        private val bytes = ByteArrayOutputStream()

        fun toByteArray(): ByteArray = bytes.toByteArray()

        override fun write(single: Int) {
            if (bytes.size() + 1 > limit) throw BodyLimitReached
            bytes.write(single)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (bytes.size() + len > limit) throw BodyLimitReached
            bytes.write(b, off, len)
        }
    }

    /** The internal signal that a serialization reached the byte limit. Carries no values (AC4). */
    private object BodyLimitReached : RuntimeException()
}