package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest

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
     * to bytes, 65,537 to `null`.
     */
    fun encode(config: DraftConfig, request: LookupRequest): ByteArray? {
        val body = DomainJson.mapper.createObjectNode()
        body.put("model", config.model)
        val messages = body.putArray("messages")
        messages.addObject()
            .put("role", "system")
            .put("content", config.prompt + "\n\n" + UNSUPPORTED_SUFFIX)
        messages.addObject()
            .put("role", "user")
            .put("content", DomainJson.mapper.writeValueAsString(request))
        body.put("stream", false)
        body.put("max_tokens", MAX_TOKENS)
        body.putObject("chat_template_kwargs").put("enable_thinking", true)

        val text = DomainJson.mapper.writeValueAsString(body)
        val bytes = text.toByteArray(Charsets.UTF_8)
        return if (bytes.size > MAX_BODY_BYTES) null else bytes
    }
}