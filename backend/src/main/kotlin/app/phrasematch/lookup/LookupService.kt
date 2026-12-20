package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.RequestValidator
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.domain.ServedFrom
import app.phrasematch.provider.LookupProvider
import app.phrasematch.provider.ProviderRequest
import app.phrasematch.provider.ProviderResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import io.micrometer.core.instrument.MeterRegistry
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.ObjectProvider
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
 *    the moment the lookup starts, §6's six-second budget, tracked as elapsed
 *    time by [MonotonicDeadline] — passed to the port unchanged. Its preview
 *    is validated with [CardContentValidator.validatePreview] — the card
 *    contract's own field rules, read from the same schema the completed card is
 *    validated against, plus the rule that the preview's target is one the
 *    request selected — before it reaches the sink, because a preview is the
 *    client's first useful content, a malformed one is not content, and one the
 *    client would refuse is no preview at all. What that validation and the send
 *    decide is *recorded* before the callback unwinds the adapter's stack, so
 *    an adapter that wraps the exception it was handed cannot change the
 *    lookup's answer.
 * 4. A `Generated` result is validated with
 *    [CardContentValidator.validateGeneratedContent] before the store sees
 *    it, the submission — content, provenance, phrase and its [writeStamp]
 *    stamp — is prepared, and only then is the *same* monotonic deadline
 *    rechecked one final time, immediately before the transactional insert:
 *    the recheck that matters is the last one before the write, because
 *    reading the clock and assembling the submission are themselves work that
 *    can straddle the deadline. A provider that hands back a late success, and
 *    a lookup cancelled during that final preparation, therefore never get a
 *    payload into the database (architect note on T-006 and the PR 24 review;
 *    interruption, which the port surfaces as
 *    [app.phrasematch.provider.ProviderFailure.Timeout], is the same
 *    cancellation here). Persistence is one
 *    [CardStore.insertGeneratedCard] call: card and history together, stamped
 *    by [writeStamp] at that write boundary, with the store's key-conflict
 *    winner returned as the completed card.
 *
 * The reservation is released on every exit from the generation path —
 * success, contention of nothing (it is the contention *answer*), failure,
 * invalid output, a sink that throws mid-stream — through one `finally`, and
 * released *before* the path's terminal event is written: the generation path
 * records its decision as a [GenerationOutcome] while it holds the slot, the
 * `finally` gives the key and the slot back, and only then does
 * [deliverGenerationOutcome] send `complete` or `lookup_error`. A transport
 * parked on one lookup's terminal write therefore parks that request alone —
 * never another key's reservation, never a generation slot (PR 24 review
 * follow-up). No path holds a slot once its data decision is final.
 *
 * In [LookupMode.REVIEWED_ONLY] (#34) the flow stops after that first probe:
 * an authored reference card — a [SeedProvenance] card at revision 1 — is
 * served as the stored completion with no history write, and a miss, a
 * generated card, or a corrected seed ends in the coverage error. The
 * provider, the generation slots, and every storage write stay untouched;
 * everything else — the accepted frame, the terminal sends, and the sanitized
 * storage-failure answer — is the same machinery the default mode runs.
 *
 * Failures answer with the §4 stream codes and never persist a trace:
 * nothing invalid or failed reaches the store, so there is no partial card
 * or history to clean up. Messages are fixed, user-safe strings — no SQL,
 * stack trace, or provider response (§4). A failure at the two boundaries this
 * service calls across reaches it in two shapes, and both are answered rather
 * than allowed to escape an open stream: the unchecked failure a store or a
 * sink raises, and the checked [IOException] a store's JSON decoder or a
 * transport write raises, which Kotlin never obliged the caller to declare
 * (see [storageFailure] and [tryEmit]).
 */
@Component
class LookupService internal constructor(
    private val store: CardStore,
    private val provider: LookupProvider,
    private val providerTimeout: Duration,
    private val clock: Clock,
    private val nanoTime: () -> Long,
    private val mode: LookupMode = LookupMode.POC,
    private val telemetry: LookupTelemetry = LookupTelemetry.disabled(),
) {

    init {
        require(!providerTimeout.isNegative) { "provider timeout must not be negative, got $providerTimeout" }
    }

    /**
     * The Spring-wired form: real clock, §6's six-second provider budget, the
     * configured [LookupMode], and GH-149's outcome measurement against the
     * application's [MeterRegistry] — the Actuator auto-configuration's, which
     * records in-process under the approved access setting (#44: no HTTP
     * metrics surface until hosting is ready). An [ObjectProvider] keeps a
     * context that wires the service without registry infrastructure working:
     * the service gets [LookupTelemetry.disabled] instead of failing to start.
     */
    @Autowired
    constructor(
        store: CardStore,
        provider: LookupProvider,
        properties: LookupProperties,
        meterRegistry: ObjectProvider<MeterRegistry>,
    ) : this(
        store,
        provider,
        DEFAULT_PROVIDER_TIMEOUT,
        Clock.systemUTC(),
        { System.nanoTime() },
        properties.lookupMode,
        LookupTelemetry(meterRegistry.getIfAvailable()),
    )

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
     * lookup where it stands. A write that fails is a break whatever shape it
     * arrives in, checked or not, and no failure of this method escapes to the
     * caller: every outcome is a [LookupResult].
     */
    fun lookup(validated: RequestValidator.Result.Valid, sink: LookupEventSink): LookupResult {
        // GH-149: one duration sample per returned result, whatever path it
        // took — the elapsed time is measured on the same monotonic clock the
        // §6 budget runs on, and every exit from the lookup below reaches
        // this single recording point.
        val startedAt = nanoTime()
        val result = runLookup(validated, sink)
        telemetry.recordOutcome(result, Duration.ofNanos(nanoTime() - startedAt))
        return result
    }

    /** The lookup itself, one decision to every exit; [lookup] measures and records it. */
    private fun runLookup(validated: RequestValidator.Result.Valid, sink: LookupEventSink): LookupResult {
        val request = validated.request
        val key = validated.key
        val deadline = MonotonicDeadline(nanoTime(), providerTimeout.toNanos())

        if (!tryEmit(sink, LookupEvent.Accepted(UUID.randomUUID()))) {
            return LookupResult.Interrupted
        }

        // §5 step 1: check storage before acquiring a generation slot.
        val probe = try {
            store.findCard(key)
        } catch (e: RuntimeException) {
            return storageFailure(sink)
        } catch (e: IOException) {
            return storageFailure(sink)
        }

        // #34: reviewed-only decides on this one probe alone — an authored
        // reference card is the stored completion, everything else is the
        // coverage error, and neither the generation path nor a history write
        // runs at all.
        if (mode == LookupMode.REVIEWED_ONLY) {
            return reviewedOnlyOutcome(sink, probe)
        }

        if (probe != null) {
            val recorded = try {
                store.recordStoredLookup(key, request.phrase, writeStamp())
            } catch (e: RuntimeException) {
                return storageFailure(sink)
            } catch (e: IOException) {
                return storageFailure(sink)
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
            Admission.ACQUIRED -> {
                // The generation path decides its terminal outcome while it
                // holds the slot; this `finally` gives the key and the slot
                // back first, and only then is the outcome written, so a
                // transport parked on one lookup's terminal event cannot hold
                // another key's capacity (PR 24 review follow-up).
                val outcome = try {
                    generateWithinSlot(request, key, deadline, sink)
                } finally {
                    release(key)
                }
                deliverGenerationOutcome(outcome, sink)
            }
        }
    }

    /**
     * #34's reviewed-only decision on the pre-slot probe, the one storage read
     * a reviewed-only lookup makes. Only an authored reference card — a
     * [SeedProvenance] card at revision 1 — is served, and it is served the
     * way a stored hit is served ([completeThrough] with
     * [ServedFrom.STORED]) minus the history write: a reviewed-only read
     * records nothing. A miss, a generated card, or a corrected seed (a seed
     * whose revision has moved past 1) all end in the same non-retryable
     * coverage error, so the web slice sees one clear limit instead of a
     * per-case vocabulary. The terminal send and its failure handling are the
     * existing ones: a sink that refuses the terminal write reports
     * `terminalEventEmitted = false` over the same result.
     */
    private fun reviewedOnlyOutcome(sink: LookupEventSink, probe: Card?): LookupResult {
        val eligible = probe != null && probe.provenance == SeedProvenance && probe.revision == 1L
        return if (eligible) {
            completeThrough(sink, checkNotNull(probe), ServedFrom.STORED)
        } else {
            rejected(sink, LookupStreamErrorCode.UNSUPPORTED_PHRASE, REVIEWED_COVERAGE_MESSAGE)
        }
    }

    /**
     * The generation path, holding this key's reservation for its whole body
     * and *deciding* its terminal outcome without writing it: what the
     * recheck, the provider, the validators, and the store answered comes
     * back as a [GenerationOutcome], and the caller's `finally` releases the
     * slot before [deliverGenerationOutcome] turns that outcome into the
     * terminal event — including the sink-failure path that ends in
     * [GenerationOutcome.Interrupted], which gets no terminal event at all.
     * The one write that stays inside this body is the *preview*: mid-stream
     * content that must reach the client while the provider still runs, and
     * a preview write that fails is itself the decision this path records.
     */
    private fun generateWithinSlot(
        request: LookupRequest,
        key: LookupKey,
        deadline: MonotonicDeadline,
        sink: LookupEventSink,
    ): GenerationOutcome {
        // Architect note on T-005: recheck storage after acquiring the slot
        // and before calling the provider. recordStoredLookup is the recheck
        // and the history write at once, and its card is the canonical winner.
        val recheck = try {
            store.recordStoredLookup(key, request.phrase, writeStamp())
        } catch (e: RuntimeException) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.STORAGE_FAILURE)
        } catch (e: IOException) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.STORAGE_FAILURE)
        }
        if (recheck != null) {
            return GenerationOutcome.Completed(recheck, ServedFrom.STORED)
        }

        val stream = PreviewStreamState()
        if (cancellationReached(deadline)) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }

        // One provider attempt, and separately whatever its preview callback
        // recorded while the attempt ran. `null` result means the attempt never
        // returned: the adapter left the typed contract by throwing, whether
        // that is its own crash (`provider_unavailable`) or the callback's
        // verdict travelling inside an exception the adapter wrapped around it.
        // The recorded verdict is what [decideAfterProvider] reads first either
        // way, so a wrapper cannot overrule it; a checked [IOException] from an
        // adapter's own transport counts as one more way of not answering.
        val result: ProviderResult? = try {
            provider.generate(ProviderRequest(key, request.targetLanguages, deadline.expiresAtNanos)) { preview ->
                // The adapter calls this at most once, before its final
                // result; a second call is a contract breach, and a breach
                // here is provider output that did not hold its shape.
                if (stream.previewSeen) {
                    stream.previewRejected = true
                    throw PreviewContractViolationException()
                }
                stream.previewSeen = true
                if (CardContentValidator.validatePreview(preview, request.targetLanguages).isNotEmpty()) {
                    stream.previewRejected = true
                    throw PreviewContractViolationException()
                }
                if (!tryEmit(sink, LookupEvent.Preview(preview))) {
                    stream.streamBroken = true
                    throw StreamBreakException()
                }
            }
        } catch (e: RuntimeException) {
            null
        } catch (e: IOException) {
            null
        }
        return decideAfterProvider(stream, result, request, key, deadline)
    }

    /**
     * The decision one provider attempt ended on, taken from what the preview
     * callback recorded rather than from how the call reached this point: the
     * callback records its verdict before it unwinds the adapter's stack, so a
     * rejected preview or a broken send survives swallowing, wrapping, and a
     * crash on either side of the port.
     *
     * A broken send wins outright — the transport already refused one write, so
     * the lookup ends there and the service puts nothing else on it, which is
     * §4's interrupted lookup with nothing persisted. A rejected preview is
     * §4's non-retryable `invalid_provider_output`: output that did not hold its
     * shape, whether the adapter reported it, swallowed the refusal, or wrapped
     * it. An attempt that recorded nothing and never returned is the adapter's
     * own failure: retryable `provider_unavailable`. Only an attempt that both
     * answered and kept its preview contract reaches the persist. What each
     * verdict decides is returned, not sent: the terminal event waits until the
     * caller's `finally` has given the slot back.
     */
    private fun decideAfterProvider(
        stream: PreviewStreamState,
        result: ProviderResult?,
        request: LookupRequest,
        key: LookupKey,
        deadline: MonotonicDeadline,
    ): GenerationOutcome = when {
        stream.streamBroken -> GenerationOutcome.Interrupted
        stream.previewRejected -> GenerationOutcome.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
        result == null -> GenerationOutcome.Rejected(LookupStreamErrorCode.PROVIDER_UNAVAILABLE)
        else -> finishGeneration(result, request, key, deadline)
    }

    /**
     * §5 step 4 for one terminal provider result. A `Failed` is the typed
     * verdict and needs nothing else — nothing persists on any failure. A
     * `Generated` must clear the deadline and the content validator before
     * the store is called, and clear the deadline once more immediately
     * before the insert — after its submission, stamp included, is prepared —
     * because the deadline recheck that matters is the one closest to the
     * write: a provider may return a success the instant after its own
     * deadline passed, and validation, the clock read and the assembly of the
     * submission can straddle the deadline too. Only then do card and history
     * commit together, and the card the
     * store returns — a fresh insert or the winner of a key conflict — is
     * what the client completes with.
     */
    private fun finishGeneration(
        result: ProviderResult,
        request: LookupRequest,
        key: LookupKey,
        deadline: MonotonicDeadline,
    ): GenerationOutcome =
        when (result) {
            is ProviderResult.Failed -> GenerationOutcome.Rejected(result.failure.streamCode)
            is ProviderResult.Generated -> generatedOutcome(result, request, key, deadline)
        }

    /**
     * The `Generated` half above, named separately so its checks read as the
     * ordered sequence they are.
     *
     * The stamp is read while the submission is prepared — [GeneratedCard] says
     * the new card's `updated_at` and history's `looked_up_at` are one instant,
     * the instant the lookup completed, so the clock is read here, seconds of
     * provider work after the lookup started — and the cancellation recheck is
     * the last thing decided before the store is called. Reading that clock and
     * constructing the submission take time, and preparation is exactly where a
     * lookup can cross its own budget: a recheck that runs *before* them lets
     * work the recheck never saw reach the database, so the recheck that guards
     * the write has to sit after everything that precedes the write (PR 24
     * review round 1). A rejected preparation discards the stamp it read: it is
     * a value nothing wrote, which is why reading it early costs nothing.
     *
     * The completed card is whatever the store says won the key. When the
     * insert loses that conflict the outcome still reports `generated`: the
     * label describes the path this lookup ran and paid for (§6 measures the two
     * cohorts by path), while the card and the history row it wrote carry the
     * store's canonical winner. Every verdict here is recorded as a
     * [GenerationOutcome] for [deliverGenerationOutcome] to send. The
     * reservation remains held through the commit. The caller releases it
     * before delivering the terminal event.
     */
    private fun generatedOutcome(
        result: ProviderResult.Generated,
        request: LookupRequest,
        key: LookupKey,
        deadline: MonotonicDeadline,
    ): GenerationOutcome {
        if (cancellationReached(deadline)) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }
        if (CardContentValidator.validateGeneratedContent(result.content, key).isNotEmpty()) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT)
        }
        val submission = GeneratedCard(
            key = key,
            content = result.content,
            provenance = result.provenance,
            submittedPhrase = request.phrase,
            lookedUpAt = writeStamp(),
        )
        if (cancellationReached(deadline)) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT)
        }
        val card = try {
            store.insertGeneratedCard(submission)
        } catch (e: RuntimeException) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.STORAGE_FAILURE)
        } catch (e: IOException) {
            return GenerationOutcome.Rejected(LookupStreamErrorCode.STORAGE_FAILURE)
        }
        return GenerationOutcome.Completed(card, ServedFrom.GENERATED)
    }

    /**
     * Deliver the [outcome] the generation path recorded, once its `finally`
     * has released the reservation: [completeThrough] or [rejected] writes the
     * terminal event exactly as they always did — including what a failing
     * terminal write reports, `terminalEventEmitted = false` over a result the
     * data outcome still describes — and [GenerationOutcome.Interrupted]
     * returns [LookupResult.Interrupted] without putting anything else on the
     * transport that already refused a write.
     */
    private fun deliverGenerationOutcome(outcome: GenerationOutcome, sink: LookupEventSink): LookupResult =
        when (outcome) {
            is GenerationOutcome.Completed -> completeThrough(sink, outcome.card, outcome.servedFrom)
            is GenerationOutcome.Rejected -> rejected(sink, outcome.code)
            GenerationOutcome.Interrupted -> LookupResult.Interrupted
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
     * True when this lookup's work is over: its monotonic budget is spent, or
     * the calling thread was interrupted. The budget is [MonotonicDeadline]'s,
     * measured from the same [nanoTime] reading the provider port was handed,
     * so provider and service race exactly one deadline; interruption is
     * checked with it because the port ends an interrupted wait as
     * [app.phrasematch.provider.ProviderFailure.Timeout] and a caller
     * interrupted between provider and persist must not commit either.
     */
    private fun cancellationReached(deadline: MonotonicDeadline): Boolean =
        deadline.reachedAt(nanoTime()) || Thread.currentThread().isInterrupted

    /**
     * The clock a persistence step stamps its rows with, read at the step's own
     * write boundary. [GeneratedCard] binds a new card's `updated_at` and
     * history's `looked_up_at` to "the instant the lookup completed", and every
     * write the service issues is one call, so each takes its stamp as it is
     * issued rather than carrying one captured when the lookup started: on the
     * generation path those are seconds apart.
     */
    private fun writeStamp(): Instant = clock.instant()

    /**
     * §4's sanitized `storage_failure` answer to a failed [CardStore] exchange,
     * in whichever shape that failure arrived. A JDBC-backed store fails two
     * ways the caller has to be ready for: the unchecked exception it or Spring
     * raises, and a checked [IOException] — Jackson's JSON failures are
     * `IOException`s, and [app.phrasematch.storage.JdbcCardStore]'s row mapper
     * reads each stored card's content document through
     * [app.phrasematch.domain.DomainJson], whose refusals are among them.
     * [CardStore] declares no checked exception and Kotlin never enforces one,
     * and Spring translates only `SQLException`, so a stored row whose content no
     * longer satisfies the contract surfaces here as a plain `IOException` —
     * after `accepted` was already sent, where the only thing the service may do
     * is end the stream with the §4 code. Nothing a store failure wrote is
     * visible: each of those exchanges is one transaction that aborted.
     */
    private fun storageFailure(sink: LookupEventSink): LookupResult =
        rejected(sink, LookupStreamErrorCode.STORAGE_FAILURE)

    /**
     * Emit [event], reporting a broken sink instead of propagating it. A
     * transport sink fails a flush the way its transport fails: an SSE writer
     * whose client went away gets `IOException` (`Broken pipe` on a socket
     * write), a checked exception [LookupEventSink.emit] permits but Kotlin
     * does not force the caller to react to, and an unchecked failure of the
     * same kind is the same news. Both end the emitting, and neither is a
     * lookup failure of its own: §4 decides what the data does next, which is
     * what [completeThrough] and [LookupResult.Interrupted] report.
     */
    private fun tryEmit(sink: LookupEventSink, event: LookupEvent): Boolean =
        try {
            sink.emit(event)
            true
        } catch (e: RuntimeException) {
            false
        } catch (e: IOException) {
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

    /**
     * Emit the `lookup_error` terminal for [code] and report the rejection.
     * [message] defaults to the code's fixed §4 wording; #34's reviewed-only
     * coverage error is the one answer that carries its own, pinned wording
     * under the same code.
     */
    private fun rejected(
        sink: LookupEventSink,
        code: LookupStreamErrorCode,
        message: String = MESSAGES.getValue(code),
    ): LookupResult =
        LookupResult.Rejected(code, tryEmit(sink, LookupEvent.Error(LookupStreamError(code, message, code.retryable))))

    companion object {
        /** §6: provider work is limited to six seconds elapsed. */
        internal val DEFAULT_PROVIDER_TIMEOUT: Duration = Duration.ofSeconds(6)

        /** §6: two generation slots; a third cold key is refused, not queued. */
        internal const val MAX_CONCURRENT_GENERATIONS: Int = 2

        /**
         * #34: the exact coverage message a reviewed-only lookup answers a
         * miss, a generated card, or a corrected seed with, under §4's
         * `unsupported_phrase` code and its non-retryable behavior.
         */
        private const val REVIEWED_COVERAGE_MESSAGE: String = "No reviewed card is available for this phrase."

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

/**
 * The terminal decision an acquired generation path reached, *recorded* while
 * the key's reservation was still held and written only after that reservation
 * came back. The split from the public [LookupResult] is the point:
 * [LookupService.lookup] releases the slot in its `finally`, then
 * [deliverGenerationOutcome] turns this into the §4 terminal event and the
 * [LookupResult], so a transport parked on one lookup's terminal write keeps
 * neither this key reserved nor a generation slot occupied (PR 24 review
 * follow-up). Nothing here has been sent yet; whether the send succeeds is
 * what the delivered result's `terminalEventEmitted` reports.
 */
private sealed interface GenerationOutcome {
    /** A card won the key — freshly inserted, or found by the after-slot recheck. */
    data class Completed(val card: Card, val servedFrom: ServedFrom) : GenerationOutcome

    /** A §4 rejection this path decided: a deadline, provider, output, or storage failure. Contention and capacity are decided at admission, before any outcome exists. */
    data class Rejected(val code: LookupStreamErrorCode) : GenerationOutcome

    /** The preview write broke mid-provider: the lookup stops and no terminal event is sent. */
    data object Interrupted : GenerationOutcome
}

/** What one provider attempt's preview callback recorded. */
private class PreviewStreamState {
    var previewSeen: Boolean = false

    /** The preview was refused before the client saw it: §4's `invalid_provider_output`. */
    var previewRejected: Boolean = false

    /** A validated preview could not be sent: the stream is gone and nothing more is sent. */
    var streamBroken: Boolean = false
}

/**
 * One lookup's §6 provider budget, tracked as elapsed time on the monotonic
 * clock.
 *
 * The budget is spent, not passed: [reachedAt] asks whether the difference
 * between [startNanos] and the reading it is given has reached [budgetNanos],
 * rather than comparing that reading against [expiresAtNanos]. The difference
 * is the question §6 asks ("provider work is limited to six seconds elapsed"),
 * and it is the question [System.nanoTime] can answer — its values are signed
 * and arbitrary, only differences between two of them are meaningful, and
 * `now >= start + budget` compares two absolute readings. When a start reading
 * sits near the `Long` ceiling its deadline wraps to the far negative side
 * while `now` is still a huge positive, so a budget with every second of it
 * unused reads as long expired. A subtraction is unaffected: `now - start` is
 * the small positive difference it always was, on both sides of the wrap.
 *
 * [expiresAtNanos] is still what the provider port gets, because
 * [ProviderRequest] is specified as an absolute nanoTime reading (T-006) and
 * this service may not quietly re-specify a port it does not own; what it stops
 * doing is inheriting that wrap into its own rechecks.
 */
private class MonotonicDeadline(val startNanos: Long, val budgetNanos: Long) {
    /** The absolute reading [ProviderRequest.deadlineNanos] is given. */
    val expiresAtNanos: Long = startNanos + budgetNanos

    /** True once a reading [nowNanos] has spent the whole budget. */
    fun reachedAt(nowNanos: Long): Boolean = nowNanos - startNanos >= budgetNanos
}

/**
 * Thrown from the service's preview callback when the adapter's preview does
 * not satisfy §3. It exists to end the adapter's work at the point the contract
 * broke; the verdict it carries is already recorded in [PreviewStreamState], so
 * an adapter may pass it through, swallow it, or wrap it in its own exception
 * and the lookup still lands on `invalid_provider_output`.
 */
private class PreviewContractViolationException : RuntimeException("provider preview did not satisfy the §3 contract")

/**
 * Thrown from the service's preview callback when the event sink failed
 * mid-stream, unwinding the provider call so the lookup stops where the broken
 * transport says it stops. As with [PreviewContractViolationException], the
 * recording in [PreviewStreamState] is what decides, so an adapter that wraps
 * this ends the lookup too — without another send attempt on the transport that
 * already refused one.
 */
private class StreamBreakException : RuntimeException("the event sink failed mid-stream")
