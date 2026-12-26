package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.live.BoundedDraftResponseSubscriber
import app.phrasematch.provider.live.DraftConfig
import app.phrasematch.provider.live.DraftRequestEncoder
import app.phrasematch.provider.live.DraftResponseTooLargeException
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * GH-168: the ordinary live knowledge-generation adapter — the durable job
 * path's [KnowledgeGenerationProvider] for the approved vendor runtime, the
 * D1 Flash Next deployment behind an OpenAI-compatible chat-completions
 * endpoint (`docs/plan/decisions-for-maxim.md`, decision 2026-12-13).
 *
 * ## What is approved, and where it is enforced
 *
 * - **Request fields.** The body is [DraftRequestEncoder]'s exact D1 payload
 *   — `model`, the two `messages` (the configured system prompt with the
 *   pinned unsupported-expression suffix, and the user message carrying the
 *   job's lookup request), `stream=false`, `max_tokens=16000`, and
 *   `chat_template_kwargs.enable_thinking=true`. The user message holds
 *   exactly the job's canonical phrase, its source language and its selected
 *   target languages: [KnowledgeGenerationRequest] carries no history, and
 *   this adapter adds none.
 * - **Credentials.** The bearer key rides the `Authorization` header and
 *   never the JSON body; the endpoint and the key stay out of every result.
 * - **Bounded response.** A 2xx body is buffered by
 *   [BoundedDraftResponseSubscriber] up to 1 MiB — the D1 response limit —
 *   and a non-2xx body is dropped as it arrives, never retained.
 * - **Timeout.** The D1 per-attempt deadline, ten minutes, spent as elapsed
 *   time on the monotonic clock: one start reading, and every later verdict
 *   subtracts it from a fresh reading. An expired budget or an interrupted
 *   wait is [KnowledgeGenerationFailure.Timeout] with the interrupt flag put
 *   back for the caller.
 * - **One outbound attempt.** The provider's correlation and idempotency
 *   contract is the job contract's (§1 settled default 4, #152's Default A):
 *   no provider deduplicates calls, so none is required here — a fresh client
 *   per attempt, redirects followed never, no authenticator, and no
 *   application-level retry. One [generate] call sends exactly one POST, and
 *   an unknown outcome after the send is the job's to settle (§7 row 3), not
 *   a second call's.
 *
 * ## Typed failures
 *
 * The port's failure vocabulary is closed at three verdicts, so the mapping
 * is: the model's clean `{"unsupported":true,…}` answer is
 * [KnowledgeGenerationFailure.UnsupportedPhrase]; a spent budget or an
 * interrupted wait is [KnowledgeGenerationFailure.Timeout]; and everything
 * that produced no readable answer — an unreachable endpoint, a non-2xx or
 * redirect status, an oversized body, an answer that is not the card
 * contract — is [KnowledgeGenerationFailure.Unavailable]. The last mapping
 * is the simplest reading of the port: #166 gives
 * [LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT] to the *pipeline*, for a
 * [KnowledgeGenerationResult.Generated] whose content fails the card
 * contract's schema validation, and an answer this adapter cannot even read
 * never becomes a `Generated`. Reporting it as the retryable "no usable
 * generation arrived" verdict keeps §7's two-attempt budget the bound on its
 * cost; schema-valid content with a wrong phrase, ordering or duplicate
 * still reaches the pipeline as a `Generated` and dies there as invalid
 * output, which is the pipeline's verdict to give.
 *
 * ## Selection
 *
 * Nothing selects this adapter by itself: [KnowledgeProviderConfiguration]
 * registers it — as the primary [KnowledgeGenerationProvider] — only when
 * the ordinary-live development configuration is set, and a start with that
 * configuration unset keeps serving misses through
 * [FixtureKnowledgeGenerationProvider] (the ticket's AC3, and the owner's
 * Default A: ordinary live calls stay off unless a developer opts in).
 */
internal class LiveKnowledgeGenerationProvider(
    private val config: DraftConfig,
    private val nanoTime: () -> Long = System::nanoTime,
    private val timeout: Duration = Duration.ofMinutes(10),
) : KnowledgeGenerationProvider {

    /**
     * One bounded ordinary-live attempt on the calling thread: the job's
     * canonical key encoded as the D1 request, sent once, and answered with
     * the generated card content and its provenance, one preview built from
     * the answer's first German variant, or one typed failure. Blocking and
     * single-attempt: it returns as soon as the endpoint answers — and no
     * later than its budget.
     */
    override fun generate(
        request: KnowledgeGenerationRequest,
        onPreview: (LookupPreview) -> Unit,
    ): KnowledgeGenerationResult {
        // The job's canonical key is what the provider is asked for: the
        // normalized phrase under the job's source language, plus the
        // request's target selection in the submitted order. Nothing else —
        // the request carries no history, and none is invented here.
        val lookupRequest = LookupRequest(
            phrase = request.key.normalizedPhrase,
            sourceLanguage = request.key.sourceLanguage,
            targetLanguages = request.targetLanguages,
        )
        // The budget's single start reading, before encoding — the same
        // elapsed-time discipline the draft path's adapter keeps: a
        // difference of two signed readings, never an absolute deadline.
        val startNanos = nanoTime()
        // A null body means the encoded request passed the D1 64 KiB cap.
        // The port has no request-size verdict; the attempt simply never
        // leaves, and the retryable unavailable failure is what §7's
        // budget can bound.
        val body = DraftRequestEncoder.encode(config, lookupRequest)
            ?: return settle(startNanos, KnowledgeGenerationResult.Failed(KnowledgeGenerationFailure.Unavailable))

        val subscriber = BoundedDraftResponseSubscriber(MAX_RESPONSE_BYTES)
        // A fresh client per attempt: no pooled exchange or connection is
        // reused, and the shutdown below releases the transport this attempt
        // opened. Redirects are never followed and no authenticator is set,
        // so nothing in the transport can turn one POST into a second.
        val client = newClient()
        var exchange: CompletableFuture<HttpResponse<ByteArray>>? = null
        return try {
            val post = postRequest(body)
            // Count transport setup in the budget before submitting any work.
            if (Thread.currentThread().isInterrupted) {
                return settle(startNanos, TIMEOUT)
            }
            if (nanoTime() - startNanos >= timeout.toNanos()) {
                return settle(startNanos, TIMEOUT)
            }
            val future = client.sendAsync(post, bodyHandler(subscriber))
            exchange = future
            settle(startNanos, await(future, subscriber, startNanos, onPreview))
        } finally {
            // Cleanup runs whatever the outcome was: cancel the body
            // (releasing buffered bytes and a subscription that registers
            // later), cancel the exchange, and stop the transport. Each is a
            // no-op once its subject is already done.
            subscriber.cancel()
            exchange?.cancel(true)
            client.shutdownNow()
        }
    }

    /**
     * The transport this attempt may use: [HttpClient.Redirect.NEVER] so a
     * 3xx is an outcome rather than a second POST, and a direct connection
     * so no system proxy property can reroute the LAN endpoint.
     */
    private fun newClient(): HttpClient =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .build()

    /** The one POST: the encoded body, the bearer key, and JSON on both sides. */
    private fun postRequest(body: ByteArray): HttpRequest =
        HttpRequest.newBuilder(config.completionsUri)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", JSON_MEDIA_TYPE)
            .header("Accept", JSON_MEDIA_TYPE)
            .build()

    /**
     * The subscriber choice that keeps a refused attempt body-free: only a
     * 2xx body is buffered, up to [MAX_RESPONSE_BYTES]; a 429, any other
     * non-2xx, or a redirect is answered without a single response byte
     * being retained.
     */
    private fun bodyHandler(subscriber: BoundedDraftResponseSubscriber): HttpResponse.BodyHandler<ByteArray> =
        HttpResponse.BodyHandler { responseInfo ->
            if (responseInfo.statusCode() in 200..299) {
                subscriber
            } else {
                HttpResponse.BodySubscribers.replacing(EMPTY_BODY)
            }
        }

    /**
     * Waits for [future] within the budget that is left, and reports what the
     * endpoint's answer means. A budget that is already spent never starts a
     * wait; a wait that ends because its own timeout fired reports
     * [KnowledgeGenerationFailure.Timeout], and an interrupt is put back on
     * the caller before it is reported. Every value here is only a candidate:
     * [settle] has the last word.
     */
    private fun await(
        future: CompletableFuture<HttpResponse<ByteArray>>,
        subscriber: BoundedDraftResponseSubscriber,
        startNanos: Long,
        onPreview: (LookupPreview) -> Unit,
    ): KnowledgeGenerationResult {
        val remainingNanos = timeout.toNanos() - (nanoTime() - startNanos)
        if (remainingNanos <= 0L) {
            return TIMEOUT
        }
        return try {
            verdictFor(future.get(remainingNanos, TimeUnit.NANOSECONDS), subscriber, onPreview)
        } catch (@Suppress("SwallowedException") expired: TimeoutException) {
            TIMEOUT
        } catch (@Suppress("SwallowedException") interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            TIMEOUT
        } catch (@Suppress("SwallowedException") failed: ExecutionException) {
            UNAVAILABLE
        } catch (@Suppress("SwallowedException") cancelled: CancellationException) {
            UNAVAILABLE
        }
    }

    /**
     * What a completed exchange means: an oversized 2xx body the subscriber
     * published on its own future first (the cap refusal outranks the
     * transport error the JDK surfaces alongside it), any non-2xx — a
     * redirect included — is an endpoint that did not serve the attempt, and
     * a 2xx body that fit is the answer to decode.
     */
    private fun verdictFor(
        response: HttpResponse<ByteArray>,
        subscriber: BoundedDraftResponseSubscriber,
        onPreview: (LookupPreview) -> Unit,
    ): KnowledgeGenerationResult =
        when {
            responseOverflowed(subscriber) -> UNAVAILABLE
            response.statusCode() !in 200..299 -> UNAVAILABLE
            else -> decode(response.body(), onPreview)
        }

    /**
     * The answer's verdicts. The envelope contributes exactly the two
     * consumed paths — `choices[0].finish_reason` and
     * `choices[0].message.content` — and every other member the runtime
     * attaches (`usage`, `metrics`, `reasoning_content`, …) is read past:
     * an answer that lives only in reasoning is not an answer, and the D1
     * token cap is enforced by the request's own `max_tokens`, with a
     * truncated run answering `finish_reason: "length"` and so never
     * reaching content. A clean `stop` whose content is the contract's
     * unsupported verdict is [KnowledgeGenerationFailure.UnsupportedPhrase];
     * content that parses as the card contract becomes the generated result,
     * with one preview from its first German variant when it carries one;
     * anything else is an answer that did not hold its shape, and per the
     * class contract it is the typed unavailable failure.
     */
    private fun decode(body: ByteArray, onPreview: (LookupPreview) -> Unit): KnowledgeGenerationResult {
        val text = decodeUtf8OrNull(body) ?: return UNAVAILABLE
        val envelope = try {
            DomainJson.readDocument(text)
        } catch (@Suppress("SwallowedException") notOneDocument: JacksonException) {
            return UNAVAILABLE
        }
        val choice = envelope.path("choices").firstOrNull() ?: return UNAVAILABLE
        if (choice.path("finish_reason").textValueOrNull() != FINISH_STOP) return UNAVAILABLE
        val content = choice.path("message").path("content").textValueOrNull() ?: return UNAVAILABLE

        val answer = try {
            DomainJson.readDocument(content)
        } catch (@Suppress("SwallowedException") notOneDocument: JacksonException) {
            return UNAVAILABLE
        }
        // The model's clean "this is not a set phrase" verdict, in the shape
        // the pinned suffix in the system prompt names. The reason is
        // validated by nobody here and carried by no result.
        val unsupported = answer.get("unsupported")
        if (unsupported != null && unsupported.isBoolean && unsupported.booleanValue()) {
            return KnowledgeGenerationResult.Failed(KnowledgeGenerationFailure.UnsupportedPhrase)
        }

        val generated = try {
            DomainJson.mapper.readValue(content, CardContent::class.java)
        } catch (@Suppress("SwallowedException") notCardContract: JacksonException) {
            return UNAVAILABLE
        }

        // One preview, built from the answer's first German variant when it
        // carries one — the same rule the fixture adapter's preview follows.
        // The pipeline validates it against the request's target languages
        // before it accepts it; a zero-preview answer is within the port's
        // contract.
        val german = generated.targets.firstOrNull { it.language == TargetLanguage.DE }
        val variant = german?.variants?.firstOrNull()
        if (variant != null) {
            onPreview(
                LookupPreview(
                    meaning = generated.meaning,
                    language = TargetLanguage.DE,
                    variant = variant,
                ),
            )
        }
        return KnowledgeGenerationResult.Generated(generated, provenance())
    }

    /**
     * Whether the body future's own outcome is the cap refusal: `getNow`
     * reports a failed future as a [CompletionException], and the
     * subscriber's refusal is what it publishes before it cancels its own
     * subscription, so the cause chain is where the verdict lives.
     */
    private fun responseOverflowed(subscriber: BoundedDraftResponseSubscriber): Boolean =
        try {
            subscriber.getBody().toCompletableFuture().getNow(EMPTY_BODY)
            false
        } catch (@Suppress("SwallowedException") failed: CompletionException) {
            generateSequence<Throwable>(failed.cause ?: failed) { it.cause }
                .any { it is DraftResponseTooLargeException }
        } catch (@Suppress("SwallowedException") cancelled: CancellationException) {
            false
        }

    /**
     * The last word on every outcome: interruption first, then expiry, and
     * only then the candidate the transport or the decoder produced. An
     * attempt whose answer arrived too late to mean anything ends as
     * [KnowledgeGenerationFailure.Timeout].
     */
    private fun settle(startNanos: Long, candidate: KnowledgeGenerationResult): KnowledgeGenerationResult =
        when {
            Thread.currentThread().isInterrupted -> TIMEOUT
            nanoTime() - startNanos >= timeout.toNanos() -> TIMEOUT
            else -> candidate
        }

    /** The run this generation came from: the approved runtime label plus the two configured names. */
    private fun provenance(): GeneratedProvenance = GeneratedProvenance(
        provider = RUNTIME,
        model = config.model,
        promptVersion = config.promptVersion,
    )

    /** This node as its JSON text, or null when it is absent or not a string. */
    private fun JsonNode.textValueOrNull(): String? =
        if (isTextual) textValue() else null

    /** [body] as UTF-8 text, or null when it is not valid UTF-8 (report, never replace). */
    private fun decodeUtf8OrNull(body: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(body)).toString()
        } catch (@Suppress("SwallowedException") malformed: CharacterCodingException) {
            null
        }
    }

    companion object {

        /** The runtime label a live generation reports: the owner's Mac Studio LAN runtime (D1). */
        private const val RUNTIME = "mac-studio"

        /** The D1 response limit: 1 MiB, which is also the cap the body subscriber reads up to. */
        private const val MAX_RESPONSE_BYTES = 1_048_576

        private const val FINISH_STOP = "stop"

        private const val JSON_MEDIA_TYPE = "application/json"

        /** What a non-2xx body is replaced with: the empty array, never the bytes. */
        private val EMPTY_BODY = ByteArray(0)

        private val TIMEOUT = KnowledgeGenerationResult.Failed(KnowledgeGenerationFailure.Timeout)
        private val UNAVAILABLE = KnowledgeGenerationResult.Failed(KnowledgeGenerationFailure.Unavailable)
    }
}