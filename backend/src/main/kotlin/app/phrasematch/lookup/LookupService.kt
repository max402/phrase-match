package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.domain.RequestValidator
import app.phrasematch.domain.ServedFrom
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.LookupProvider
import app.phrasematch.provider.ProviderRequest
import app.phrasematch.provider.ProviderResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/**
 * The cache-first lookup orchestration of poc-plan §5, between the HTTP
 * route that validated the request and the store and provider that answer
 * it. One [lookup] call runs one lookup to exactly one decision and emits
 * the §4 events for it through the caller's sink; the result reports what
 * happened to the data, whether or not the stream survived to say so.
 *
 * The order is §5's, step by step, with the two review notes riding on it:
 *
 * 1. [RequestValidator] has already checked the request and derived its key
 *    — this service takes the validated pair, never raw input. It probes
 *    storage *before* acquiring a generation slot (§5 step 1); a stored
 *    answer is recorded with [CardStore.recordStoredLookup], which reads the
 *    card and appends the history row in one transaction, so a stored hit is
 *    one history entry and zero provider calls.
 * 2. On a miss the key is reserved within this process, nonblocking: an
 *    already-reserved key gets `lookup_in_progress`, and generation is bound
 *    to [MAX_CONCURRENT_GENERATIONS] distinct keys at a time — the third
 *    simultaneous distinct miss gets `busy` rather than queueing (§5 step 2,
 *    §6 "refuse overload rather than accumulate unbounded work"). After the
 *    slot is acquired, storage is rechecked and the provider is not called
 *    if a card appeared in the meantime; the card [CardStore] returns is the
 *    canonical winner (architect note on T-005).
 * 3. The provider runs under one monotonic deadline — [providerTimeout] from
 *    the moment the lookup starts, §6's six-second budget — passed to the
 *    port unchanged. Its preview is validated against the §3 field rules
 *    before it reaches the sink, because a preview is the client's first
 *    useful content and a malformed one is not content.
 * 4. A `Generated` result is validated with
 *    [CardContentValidator.validateGeneratedContent] before the store sees
 *    it, and the *same* monotonic deadline is rechecked before persisting —
 *    including immediately before the transactional insert — so a provider
 *    that hands back a late success never gets a late payload into the
 *    database (architect note on T-006; interruption, which the port surfaces
 *    as [app.phrasematch.provider.ProviderFailure.Timeout], is the same
 *    cancellation here). Persistence is one
 *    [CardStore.insertGeneratedCard] call: card and history together, with
 *    the store's key-conflict winner returned as the completed card.
 *
 * The reservation is released on every exit from the generation path —
 * success, contention of nothing (it is the contention *answer*), failure,
 * invalid output, a sink that throws mid-stream — through one `finally`. No
 * path holds a slot.
 *
 * Failures answer with the §4 stream codes and never persist a trace:
 * nothing invalid or failed reaches the store, so there is no partial card
 * or history to clean up. Messages are fixed, user-safe strings — no SQL,
 * stack trace, or provider response (§4).
 */
@Component
class LookupService internal constructor(
    private val store: CardStore,
    private val provider: LookupProvider,
    private val providerTimeout: Duration,
    private val clock: Clock,
    private val nanoTime: () -> Long,
) {

    init {
        require(!providerTimeout.isNegative) { "provider timeout must not be negative, got $providerTimeout" }
    }

    /** The Spring-wired form: real clock, §6's six-second provider budget. */
    @Autowired
    constructor(store: CardStore, provider: LookupProvider) :
        this(store, provider, DEFAULT_PROVIDER_TIMEOUT, Clock.systemUTC(), { System.nanoTime() })

    /** Guards [reservedKeys]; held only for the O(1) admission check, never across the provider call. */
    private val generationGuard = Any()

    /** The keys this process is generating for right now — the §5 step 2 reservations. */
    private val reservedKeys = HashSet<LookupKey>()

    /**
     * Run one validated lookup to its terminal event. [validated] carries
     * the request and its canonical key as [RequestValidator] derived them;
     * the submitted phrase goes to history exactly as typed (§3), and the
     * key does the matching. Events go to [sink] in §4 order:
     * accepted, then at most one validated preview (miss only), then exactly
     * one terminal event — unless the sink itself breaks, which ends the
     * lookup where it stands.
     */
    fun lookup(validated: RequestValidator.Result.Valid, sink: LookupEventSink): LookupResult {
        val request = validated.request
        val key = validated.key
        val lookedUpAt = clock.instant()
        val deadlineNanos = nanoTime() + providerTimeout.toNanos()

        if (!tryEmit(sink, LookupEvent.Accepted(UUID.randomUUID()))) {
            return LookupResult.Interrupted
        }

        // §5 step 1: check storage before acquiring a generation slot.
        val probe = try {
            store.findCard(key)
        } catch (e: RuntimeException) {
            return rejected(sink, LookupStreamErrorCode.STORAGE_FAILURE)
        }
        if (probe != null) {
            val recorded = try {
                store.recordStoredLookup(key, request.phrase, lookedUpAt)
            } catch (e: RuntimeException) {
                return rejected(sink, LookupStreamErrorCode.STORAGE_FAILURE)
            }
            if (recorded != null) {
                return completeThrough(sink, recorded, ServedFrom.STORED)
            }
        }

        // §5 step 2: reserve the key. Admission never waits — a loser is an
        // answer, not a queue.
        return when (admit(key)) {
            Admission.IN_PROGRESS -> rejected(sink, LookupStreamErrorCode.LOOKUP_IN_PROGRESS)
            Admission.FULL -> rejected(sink, LookupStreamErrorCode.BUSY)
            Admission.ACQUIRED ->
                try {
                    generateWithinSlot(request, key, lookedUpAt, deadlineNanos, sink)
                } finally {
                    release(key)
                }
        }
    }

    /**
     * The generation path, holding this key's reservation for its whole
     * body. The caller's `finally` releases the slot on every exit,
     * including the sink-failure paths that end in [LookupResult.Interrupted].
     */
    private fun generateWithinSlot(
        request: LookupRequest,
        key: LookupKey,
        lookedUpAt: Instant,
        deadlineNanos: Long,
        sink: LookupEventSink,
    ): LookupResult {
        // Architect note on T-005: recheck storage after acquiring the slot
        // and before calling the provider. recordStoredLookup is the recheck
        // and the history write at once, and its card is the canonical winner.
        val recheck = try {
            store.recordStoredLookup(key, request.phrase, lookedUpAt)
        } catch (e: RuntimeException) {
            return rejected(sink, LookupStreamErrorCode.STORAGE_FAILURE)
        }
        if (recheck != null) {
            return completeThrough(sink, recheck, ServedFrom.STORED)
        }

        val stream = PreviewStreamState()
        if (cancellationReached(deadlineNanos)) {
            return rejected(sink, LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }

        return try {
            val result = provider.generate(ProviderRequest(key, request.targetLanguages, deadlineNanos)) { preview ->
                // The adapter calls this at most once, before its final
                // result; a second call is a contract breach, and a breach
                // here is provider output that did not hold its shape.
                if (stream.previewSeen) {
                    stream.previewRejected = true
                    throw PreviewContractViolationException()
                }
                stream.previewSeen = true
                if (previewViolations(preview, request.targetLanguages).isNotEmpty()) {
                    stream.previewRejected = true
                    throw PreviewContractViolationException()
                }
                if (!tryEmit(sink, LookupEvent.Preview(preview))) {
                    stream.streamBroken = true
                    throw StreamBreakException()
                }
            }
            // Adapters that swallow a throw from the preview callback still
            // land on the recorded verdict: whichever way the break or the
            // rejection surfaced, it already decided this lookup.
            when {
                stream.previewRejected -> rejected(sink, LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
                stream.streamBroken -> LookupResult.Interrupted
                else -> finishGeneration(result, request, key, lookedUpAt, deadlineNanos, sink)
            }
        } catch (e: PreviewContractViolationException) {
            rejected(sink, LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
        } catch (e: StreamBreakException) {
            if (stream.previewRejected) {
                rejected(sink, LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
            } else {
                LookupResult.Interrupted
            }
        } catch (e: RuntimeException) {
            // An adapter that leaves the typed contract at all is treated as
            // one that is not answering: retryable, and nothing persisted.
            rejected(sink, LookupStreamErrorCode.PROVIDER_UNAVAILABLE)
        }
    }

    /**
     * §5 step 4 for one terminal provider result. A `Failed` is the typed
     * verdict and needs nothing else — nothing persists on any failure. A
     * `Generated` must clear the deadline and the content validator before
     * the store is called, and clear the deadline once more immediately
     * before the insert, because the deadline recheck that matters is the one
     * closest to the write: a provider may return a success the instant after
     * its own deadline passed, and validation time can straddle the deadline
     * too. Only then do card and history commit together, and the card the
     * store returns — a fresh insert or the winner of a key conflict — is
     * what the client completes with.
     */
    private fun finishGeneration(
        result: ProviderResult,
        request: LookupRequest,
        key: LookupKey,
        lookedUpAt: Instant,
        deadlineNanos: Long,
        sink: LookupEventSink,
    ): LookupResult =
        when (result) {
            is ProviderResult.Failed -> rejected(sink, result.failure.streamCode)
            is ProviderResult.Generated -> generatedOutcome(result, request, key, lookedUpAt, deadlineNanos, sink)
        }

    /** The `Generated` half above, named separately so its checks read as the ordered sequence they are. */
    private fun generatedOutcome(
        result: ProviderResult.Generated,
        request: LookupRequest,
        key: LookupKey,
        lookedUpAt: Instant,
        deadlineNanos: Long,
        sink: LookupEventSink,
    ): LookupResult {
        if (cancellationReached(deadlineNanos)) {
            return rejected(sink, LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }
        if (CardContentValidator.validateGeneratedContent(result.content, key).isNotEmpty()) {
            return rejected(sink, LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
        }
        if (cancellationReached(deadlineNanos)) {
            return rejected(sink, LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }
        val card = try {
            store.insertGeneratedCard(
                GeneratedCard(key, result.content, result.provenance, request.phrase, lookedUpAt),
            )
        } catch (e: RuntimeException) {
            return rejected(sink, LookupStreamErrorCode.STORAGE_FAILURE)
        }
        return completeThrough(sink, card, ServedFrom.GENERATED)
    }

    /** Nonblocking §5 step 2 admission: reserve [key], or report why it cannot run now. */
    private fun admit(key: LookupKey): Admission =
        synchronized(generationGuard) {
            when {
                key in reservedKeys -> Admission.IN_PROGRESS
                reservedKeys.size >= MAX_CONCURRENT_GENERATIONS -> Admission.FULL
                else -> {
                    reservedKeys += key
                    Admission.ACQUIRED
                }
            }
        }

    /** Give up [key]'s reservation; called exactly once per acquired admission. */
    private fun release(key: LookupKey) {
        synchronized(generationGuard) {
            reservedKeys -= key
        }
    }

    /**
     * True when this lookup's work is over: its monotonic deadline passed, or
     * the calling thread was interrupted. [System.nanoTime] is the same clock
     * [ProviderRequest.deadlineNanos] was computed against, so provider and
     * service race exactly one deadline; interruption is checked with it
     * because the port ends an interrupted wait as
     * [app.phrasematch.provider.ProviderFailure.Timeout] and a caller
     * interrupted between provider and persist must not commit either.
     */
    private fun cancellationReached(deadlineNanos: Long): Boolean =
        nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted

    /** Emit [event], reporting a broken sink instead of propagating it. */
    private fun tryEmit(sink: LookupEventSink, event: LookupEvent): Boolean =
        try {
            sink.emit(event)
            true
        } catch (e: RuntimeException) {
            false
        }

    /** Emit the `complete` terminal and describe the outcome by what served it. */
    private fun completeThrough(sink: LookupEventSink, card: Card, servedFrom: ServedFrom): LookupResult {
        val emitted = tryEmit(sink, LookupEvent.Complete(LookupComplete(card, servedFrom)))
        return when (servedFrom) {
            ServedFrom.STORED -> LookupResult.StoredHit(card, emitted)
            ServedFrom.GENERATED -> LookupResult.GeneratedHit(card, emitted)
        }
    }

    /** Emit the `lookup_error` terminal for [code] and report the rejection. */
    private fun rejected(sink: LookupEventSink, code: LookupStreamErrorCode): LookupResult =
        LookupResult.Rejected(code, tryEmit(sink, LookupEvent.Error(streamError(code))))

    private fun streamError(code: LookupStreamErrorCode): LookupStreamError =
        LookupStreamError(code, MESSAGES.getValue(code), code.retryable)

    /**
     * The §3 rules a preview must satisfy before the client ever sees it:
     * the same field types, limits, and single-line text rules as the card
     * content it previews, and a target the request actually asked for.
     */
    private fun previewViolations(preview: LookupPreview, targetLanguages: List<TargetLanguage>): List<String> {
        val violations = mutableListOf<String>()
        if (preview.language !in targetLanguages) {
            violations += "language: must be one of the target languages the request selected"
        }
        val fields = listOf(
            TripleOf("meaning", preview.meaning, MAX_NOTE_CODE_POINTS),
            TripleOf("variant.phrase", preview.variant.phrase, MAX_PHRASE_CODE_POINTS),
            TripleOf("variant.register", preview.variant.register, MAX_REGISTER_CODE_POINTS),
            TripleOf("variant.closenessNote", preview.variant.closenessNote, MAX_NOTE_CODE_POINTS),
            TripleOf("variant.example", preview.variant.example, MAX_NOTE_CODE_POINTS),
        )
        for (field in fields) {
            val length = PhraseNormalization.codePointLength(field.value)
            when {
                length == 0 || length > field.maxCodePoints ->
                    violations += "${field.path}: must contain 1-${field.maxCodePoints} characters, got $length"
                PhraseNormalization.hasControlCharacter(field.value) ->
                    violations += "${field.path}: contains control characters"
                PhraseNormalization.normalize(field.value).isEmpty() ->
                    violations += "${field.path}: empty after normalization"
            }
        }
        return violations.toList()
    }

    companion object {
        /** §6: provider work is limited to six seconds elapsed. */
        internal val DEFAULT_PROVIDER_TIMEOUT: Duration = Duration.ofSeconds(6)

        /** §6: two generation slots; a third cold key is refused, not queued. */
        internal const val MAX_CONCURRENT_GENERATIONS: Int = 2

        // The §3 field limits a preview mirrors (note, phrase, register).
        private const val MAX_NOTE_CODE_POINTS = 400
        private const val MAX_PHRASE_CODE_POINTS = 160
        private const val MAX_REGISTER_CODE_POINTS = 60

        /** §4: user-safe messages — never SQL, stack traces, or provider responses. */
        private val MESSAGES = mapOf(
            LookupStreamErrorCode.UNSUPPORTED_PHRASE to
                "Phrase is not in the seed data — no provider output was available for it.",
            LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT to "Model output did not satisfy the card contract.",
            LookupStreamErrorCode.LOOKUP_IN_PROGRESS to "A lookup for this phrase is already in progress.",
            LookupStreamErrorCode.BUSY to "Generation capacity is full — try again shortly.",
            LookupStreamErrorCode.PROVIDER_TIMEOUT to "Provider generation timed out.",
            LookupStreamErrorCode.PROVIDER_UNAVAILABLE to "The provider is unavailable.",
            LookupStreamErrorCode.STORAGE_FAILURE to "Storage failed to record the lookup.",
        )
    }
}

/** What §5 step 2 admission decided about one key. */
private enum class Admission { ACQUIRED, IN_PROGRESS, FULL }

/** What one provider attempt's preview callback recorded. */
private class PreviewStreamState {
    var previewSeen: Boolean = false
    var previewRejected: Boolean = false
    var streamBroken: Boolean = false
}

/**
 * Thrown from the service's preview callback when the adapter's preview does
 * not satisfy §3. It crosses the provider port as the service's own verdict
 * on output that arrived malformed; adapters pass it through, and adapters
 * that swallow it are still caught by the recorded flag.
 */
private class PreviewContractViolationException : RuntimeException("provider preview did not satisfy the §3 contract")

/**
 * Thrown from the service's preview callback when the event sink failed
 * mid-stream, unwinding the provider call so the lookup stops where the
 * broken transport says it stops.
 */
private class StreamBreakException : RuntimeException("the event sink failed mid-stream")

/** One preview field paired with its §3 ceiling, for the uniform field check. */
private class TripleOf(val path: String, val value: String, val maxCodePoints: Int)
