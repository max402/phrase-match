package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import com.fasterxml.jackson.core.JsonProcessingException
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetEncoder
import java.nio.charset.CodingErrorAction
import java.util.Arrays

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
     * output through a writer whose UTF-8 encoder fills a destination buffer
     * capped at [MAX_BODY_BYTES] + 1 bytes, so an oversized input costs at
     * most that much memory and encoding work: the cutoff is enforced inside
     * the encoder itself, before any batch of encoded bytes can reach a
     * downstream sink (AC3). The extra byte is the sentinel — a serialization
     * that fills the buffer to byte 65,537, or whose next code point no
     * longer fits, is refused. Returns `null` in either case, without ever
     * materializing the full document.
     */
    private fun serializeCapped(value: Any): ByteArray? {
        val writer = CappedUtf8Writer(MAX_BODY_BYTES + 1)
        try {
            val generator = DomainJson.mapper.createGenerator(writer)
            DomainJson.mapper.writeValue(generator, value)
            generator.flush()
            writer.close()
        } catch (overflow: BodyLimitReached) {
            // The refusal surfaces unwrapped when it escapes on the explicit
            // close; either way it means "the limit was reached".
            return null
        } catch (wrapped: JsonProcessingException) {
            // Jackson wraps whatever the writer throws mid-serialization; only
            // the writer's own refusal becomes a null — any other failure
            // still propagates.
            val reached = generateSequence<Throwable>(wrapped) { it.cause }.any { it === BodyLimitReached }
            if (!reached) throw wrapped
            return null
        }
        return writer.toBytesOrNull()
    }

    /**
     * A character sink whose UTF-8 encoder writes into a destination buffer of
     * fixed capacity, so the encoding cutoff is enforced in the encoder's own
     * output buffer rather than after a writer batch has been produced.
     * [toBytesOrNull] refuses when the buffer filled to its capacity: the
     * sentinel byte — byte 65,537, one past [MAX_BODY_BYTES] — was written,
     * which is exactly the 65,537-byte refusal the contract requires.
     */
    private class CappedUtf8Writer(private val capacity: Int) : Writer() {
        private val buffer = ByteBuffer.allocate(capacity)

        // The same replacement semantics the previous OutputStreamWriter had:
        // a coding failure inside the payload is not the limit's business.
        private val encoder: CharsetEncoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

        private var closed = false

        /** The encoded bytes, or `null` when the sentinel byte was written. */
        fun toBytesOrNull(): ByteArray? =
            if (buffer.position() >= capacity) null else Arrays.copyOf(buffer.array(), buffer.position())

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            check(!closed) { "the capped writer is closed" }
            val end = off + len
            var start = off
            while (start < end) {
                val input = CharBuffer.wrap(cbuf, start, end - start)
                val result = encoder.encode(input, buffer, false)
                if (result.isError) {
                    // Unreachable while the actions are REPLACE, but a coding
                    // failure here is a real error, not a limit refusal.
                    result.throwException()
                }
                if (input.position() >= input.limit()) {
                    // The whole batch is encoded; take the next one.
                    break
                }
                // The encoder left characters behind: the destination buffer
                // cannot fit the next code point — the sentinel byte is in, or
                // the code point straddles the cap. Either way the
                // serialization is over the limit, and nothing beyond it is
                // encoded.
                throw BodyLimitReached
            }
        }

        override fun flush() {
            // The writer buffers nothing of its own: Jackson flushes its
            // character buffer into this writer before flushing it, and the
            // encoder holds at most an incomplete trailing code point, which
            // close() completes.
        }

        override fun close() {
            if (closed) return
            closed = true
            // Complete the encoding: this is the call that lets the encoder's
            // flush run (its state machine only accepts flush after an
            // end-of-input encode), so any held trailing code point lands in
            // the capped buffer — or the cap refuses it.
            val result = encoder.encode(CharBuffer.allocate(0), buffer, true)
            if (result.isError) {
                result.throwException()
            }
            if (result.isOverflow) {
                throw BodyLimitReached
            }
            val flushed = encoder.flush(buffer)
            if (flushed.isError) {
                flushed.throwException()
            }
            if (flushed.isOverflow) {
                throw BodyLimitReached
            }
        }
    }

    /** The internal signal that a serialization reached the byte limit. Carries no values (AC4). */
    private object BodyLimitReached : RuntimeException()
}