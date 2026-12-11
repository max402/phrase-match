package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.RequestValidator
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.provider.FixtureLookupProvider
import app.phrasematch.provider.LookupProvider
import app.phrasematch.provider.PreviewSink
import app.phrasematch.provider.ProviderFailure
import app.phrasematch.provider.ProviderRequest
import app.phrasematch.provider.ProviderResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext

/**
 * T-007's pinned suite for the lookup orchestration. Everything runs without
 * Docker, network, or wall-clock races: the store is a [RecordingStore] that
 * mirrors JdbcCardStore's three operations (read-without-writing, card+history
 * in one step, key-conflict winner), the provider is a scripted double with
 * per-key [Gate] latches, and every timing decision goes through a
 * [NanoClock] the test advances by hand — so "the deadline was rechecked" and
 * "the success was late" are assertions on a value, not on a sleep.
 *
 * Event ordering is asserted through one shared [log]: the sink and the store
 * append tokens to the same list, so "preview before commit, complete after
 * commit" is a single ordered list, and "nothing persisted" is a log without
 * `insert` — no timing argument needed.
 *
 * Concurrency is gated, not raced: a gated provider blocks inside
 * [LookupProvider.generate] while the calling thread holds the reservation,
 * and the test releases the gate only after it has observed the contended
 * answer. Latches bound every wait, so a broken interaction fails with a
 * message instead of hanging.
 */
class LookupServiceTest {

    // ── deterministic fixtures and helpers ─────────────────────────────────

    private val mapper = DomainJson.mapper

    private val fixtureContent: CardContent by lazy {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream(FixtureLookupProvider.FIXTURE_RESOURCE)) {
            "${FixtureLookupProvider.FIXTURE_RESOURCE} is not on the test classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        mapper.convertValue(DomainJson.readDocument(text), CardContent::class.java)
    }

    /** The fake fixture's canonical key — the cold-lookup subject of §8. */
    private val fixtureKey: LookupKey
        get() = LookupKey.of(SourceLanguage.RU, fixtureContent.source.phrase)

    private fun keyOf(phrase: String): LookupKey = LookupKey.of(SourceLanguage.RU, phrase)

    private fun validRequest(phrase: String): RequestValidator.Result.Valid {
        val result = RequestValidator.validate(
            LookupRequest(phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN)),
        )
        return checkNotNull(result as? RequestValidator.Result.Valid) {
            "the test phrase '$phrase' must validate, got $result"
        }
    }

    /** Generated content for any key: the fixture document re-sourced to that key. */
    private fun generatedContentFor(key: LookupKey): CardContent {
        val content = fixtureContent.copy(source = CardSource(key.normalizedPhrase, key.sourceLanguage))
        check(CardContentValidator.validateGeneratedContent(content, key).isEmpty()) {
            "the test double's content must be valid generated output for $key"
        }
        return content
    }

    private fun validPreview(): LookupPreview =
        LookupPreview(
            meaning = fixtureContent.meaning,
            language = TargetLanguage.DE,
            variant = fixtureContent.targets.first().variants.first(),
        )

    private fun seededCard(key: LookupKey, displayPhrase: String): Card =
        Card(
            id = UUID.randomUUID(),
            revision = 3,
            updatedAt = FIXTURE_INSTANT,
            provenance = SeedProvenance,
            content = fixtureContent.copy(source = CardSource(displayPhrase, key.sourceLanguage)),
        )

    private fun service(
        store: CardStore,
        provider: LookupProvider,
        providerTimeout: Duration = LookupService.DEFAULT_PROVIDER_TIMEOUT,
        nanoTime: () -> Long = NanoClock(),
    ): LookupService = LookupService(store, provider, providerTimeout, FIXED_CLOCK, nanoTime)

    // ── recording doubles ───────────────────────────────────────────────────

    /**
     * A [CardStore] with [JdbcCardStore]'s semantics: [findCard] reads without
     * writing; [recordStoredLookup] and [insertGeneratedCard] write card and
     * history as one synchronized step (the double's stand-in for one
     * transaction); an insert onto an occupied key keeps the stored card and
     * records history against that winner. Failure switches throw before any
     * write, standing in for a database failure mid-call.
     */
    private class RecordingStore(private val log: MutableList<String>) : CardStore {
        private val cardsByKey = HashMap<LookupKey, Card>()
        val history = mutableListOf<HistoryRow>()

        /** Fires once, on the first [findCard] miss, to simulate a card appearing. */
        var afterFindMissHook: (() -> Unit)? = null

        /** Fires inside the insert step before the winner is decided — a racing commit. */
        var beforeInsertHook: (() -> Unit)? = null

        var failFind: Boolean = false
        var failRecordStored: Boolean = false
        var failInsert: Boolean = false

        fun seed(key: LookupKey, card: Card) {
            synchronized(this) { cardsByKey[key] = card }
        }

        fun cardFor(key: LookupKey): Card? = synchronized(this) { cardsByKey[key] }

        override fun findCard(key: LookupKey): Card? = synchronized(this) {
            if (failFind) throw IllegalStateException("db down")
            val card = cardsByKey[key]
            if (card == null) {
                afterFindMissHook?.invoke()
                afterFindMissHook = null
            }
            card
        }

        override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
            synchronized(this) {
                if (failRecordStored) throw IllegalStateException("db down")
                val card = cardsByKey[key] ?: return null
                history += HistoryRow(card.id, submittedPhrase, lookedUpAt)
                log += "recordStored"
                card
            }

        override fun insertGeneratedCard(submission: GeneratedCard): Card = synchronized(this) {
            if (failInsert) throw IllegalStateException("db down")
            beforeInsertHook?.invoke()
            beforeInsertHook = null
            val winner = cardsByKey[submission.key] ?: Card(
                id = UUID.randomUUID(),
                revision = 1,
                updatedAt = submission.lookedUpAt,
                provenance = submission.provenance,
                content = submission.content,
            ).also { cardsByKey[submission.key] = it }
            history += HistoryRow(winner.id, submission.submittedPhrase, submission.lookedUpAt)
            log += "insert"
            winner
        }
    }

    private data class HistoryRow(val cardId: UUID, val phrase: String, val lookedUpAt: Instant)

    /** A contended moment: the test observes [started], then opens the gate. */
    private class Gate {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    /** A provider that does exactly its script, optionally blocking at a gate first. */
    private class ScriptedProvider(
        var script: (ProviderRequest, PreviewSink) -> ProviderResult = {
            _, _ -> ProviderResult.Failed(ProviderFailure.UnsupportedPhrase)
        },
    ) : LookupProvider {
        val requests: MutableList<ProviderRequest> = Collections.synchronizedList(mutableListOf())
        private val gates = ConcurrentHashMap<String, Gate>()

        /** Registers the gate this key's provider call will wait on. */
        fun gateFor(key: LookupKey): Gate = gates.getOrPut(key.normalizedPhrase) { Gate() }

        override fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult {
            requests += request
            gates[request.key.normalizedPhrase]?.let { gate ->
                gate.started.countDown()
                try {
                    check(gate.release.await(10, TimeUnit.SECONDS)) { "the test gate was never released" }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ProviderResult.Failed(ProviderFailure.Timeout)
                }
            }
            return script(request, onPreview)
        }
    }

    /** A hand-moved monotonic clock: deadlines and rechecks become exact values. */
    private class NanoClock(initial: Long = 0) : () -> Long {
        private val now = AtomicLong(initial)
        fun advanceTo(value: Long) { now.set(value) }
        override fun invoke(): Long = now.get()
    }

    /** Records the §4 sequence as tokens and can fail the write of one event kind. */
    private class RecordingSink(private val log: MutableList<String>) : LookupEventSink {
        val events = mutableListOf<LookupEvent>()
        val tokens = mutableListOf<String>()

        /** An event whose token starts with this prefix throws on its write, once. */
        var failOn: String? = null

        override fun emit(event: LookupEvent) {
            val token = when (event) {
                is LookupEvent.Accepted -> "accepted"
                is LookupEvent.Preview -> "preview"
                is LookupEvent.Complete -> "complete"
                is LookupEvent.Error -> "error:${event.error.code.wireValue}"
            }
            events += event
            tokens += token
            log += token
            val pattern = failOn
            if (pattern != null && token.startsWith(pattern)) {
                failOn = null
                throw IllegalStateException("client disconnected mid-stream")
            }
        }
    }

    // ── acceptance: the stored hit ──────────────────────────────────────────

    @Test
    fun `a stored hit calls the provider zero times, records history once, and repeats show the same card`() {
        val log = newLog()
        val store = RecordingStore(log)
        val seeded = seededCard(keyOf("закручивание гаек"), displayPhrase = "Закручивание гаек")
        store.seed(keyOf("закручивание гаек"), seeded)
        val provider = ScriptedProvider()
        val subject = service(store, provider)

        // Submitted in mixed case with padding: history must keep it verbatim,
        // the key does the matching (§3).
        val first = subject.lookup(validRequest("  Закручивание гаек  "), RecordingSink(log))

        assertEquals(
            LookupResult.StoredHit(seeded, terminalEventEmitted = true),
            first,
            "the stored card the store returns is the completed card",
        )
        assertEquals(emptyList<ProviderRequest>(), provider.requests, "a stored hit must not reach the provider")
        val row = store.history.single()
        assertEquals(seeded.id, row.cardId, "history points at the card it links")
        assertEquals("  Закручивание гаек  ", row.phrase, "history keeps the submitted spelling exactly")
        assertEquals(FIXTURE_INSTANT, row.lookedUpAt)
        assertEquals(listOf("accepted", "recordStored", "complete"), log, "a stored hit goes straight to complete")

        val repeat = subject.lookup(validRequest("закручивание гаек"), RecordingSink(log))
        assertEquals(LookupResult.StoredHit(seeded, true), repeat, "the repeat shows the same stored card")
        assertEquals(2, store.history.size, "every successful submission, repeats included, adds one entry")
        assertEquals(0, provider.requests.size, "and still never calls the provider")
    }

    // ── acceptance: the cold success ────────────────────────────────────────

    @Test
    fun `a cold success emits preview before the commit and complete after it`() {
        val log = newLog()
        val store = RecordingStore(log)
        val nano = NanoClock()
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider, nanoTime = nano)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(
            listOf("accepted", "preview", "insert", "complete"),
            log,
            "the valid preview precedes the commit and complete follows it",
        )
        assertTrue(result is LookupResult.GeneratedHit, "a cold commit reports GeneratedHit, got $result")
        val hit = result as LookupResult.GeneratedHit
        assertTrue(hit.terminalEventEmitted)
        assertEquals(store.cardFor(fixtureKey), hit.card, "the completed card is the card the store holds")
        assertEquals(1, checkNotNull(store.cardFor(fixtureKey)).revision, "a new card starts at revision 1")
        assertEquals(DOUBLE_PROVENANCE, checkNotNull(store.cardFor(fixtureKey)).provenance)

        val request = provider.requests.single()
        assertEquals(fixtureKey, request.key)
        assertEquals(listOf(TargetLanguage.DE, TargetLanguage.EN), request.targetLanguages)
        assertEquals(
            TimeUnit.SECONDS.toNanos(6),
            request.deadlineNanos - nanoStartNanos,
            "the provider gets exactly §6's six-second budget from the lookup's start",
        )

        val row = store.history.single()
        assertEquals("делать из мухи слона", row.phrase, "card and history commit as one submission")
        assertEquals(FIXTURE_INSTANT, row.lookedUpAt)

        val repeat = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
        assertTrue(repeat is LookupResult.StoredHit, "the repeat is served from storage")
        assertEquals(hit.card, (repeat as LookupResult.StoredHit).card, "and shows the same card")
        assertEquals(1, provider.requests.size, "the repeat does not generate again")
        assertEquals(2, store.history.size)
    }

    @Test
    fun `storage is rechecked after the slot is acquired and the winner completes without the provider`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider()
        val subject = service(store, provider)
        // A card lands under the key after the pre-slot probe missed but while
        // this lookup holds the slot — the §5 step 2 recheck must serve it,
        // as the store returns it, without spending a generation (T-005 note).
        val seeded = seededCard(fixtureKey, fixtureContent.source.phrase)
        store.afterFindMissHook = { store.seed(fixtureKey, seeded) }

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(
            LookupResult.StoredHit(seeded, terminalEventEmitted = true),
            result,
            "the card storage returned after the slot wins outright",
        )
        assertEquals(emptyList<ProviderRequest>(), provider.requests, "a recheck hit must not call the provider")
        assertEquals(listOf("accepted", "recordStored", "complete"), log)
        assertEquals(store.history.single().cardId, seeded.id, "and the recheck still records one history entry")
    }

    // ── acceptance: validating before anything is shown or stored ───────────

    @Test
    fun `an invalid preview is never emitted and fails the lookup as invalid provider output`() {
        val badPreviews = listOf(
            validPreview().copy(meaning = "\u0001" + validPreview().meaning),
            validPreview().copy(variant = validPreview().variant.copy(example = "   ")),
            validPreview().copy(variant = validPreview().variant.copy(phrase = "a".repeat(161))),
        )
        for (bad in badPreviews) {
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(bad)
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)

            val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

            assertEquals(
                LookupResult.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, true),
                result,
                "a malformed preview is malformed model output: $bad",
            )
            assertEquals(
                listOf("accepted", "error:${LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT.wireValue}"),
                log,
                "the client must never see an unvalidated preview, and nothing may persist",
            )
            assertNull(store.cardFor(fixtureKey), "invalid output leaves no card")
            assertEquals(emptyList<HistoryRow>(), store.history, "invalid output leaves no history")
        }
    }

    @Test
    fun `final content is validated before the store is called`() {
        val invalidFinals = listOf(
            // §3: generated output must carry the searched phrase's normalized form.
            generatedContentFor(fixtureKey).copy(source = CardSource("совершенно иная фраза", SourceLanguage.RU)),
            // §3: no duplicate normalized phrases within a target's variants.
            generatedContentFor(fixtureKey).let { content ->
                val german = content.targets.first()
                content.copy(
                    targets = listOf(
                        german.copy(variants = listOf(german.variants.first(), german.variants.first())),
                        content.targets[1],
                    ),
                )
            },
        )
        for (invalid in invalidFinals) {
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(invalid, DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)

            val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

            assertEquals(
                LookupResult.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, true),
                result,
                "content the contract rejects must fail the lookup: $invalid",
            )
            assertEquals(listOf("accepted", "preview", "error:invalid_provider_output"), log, "a valid preview stands, but the invalid final never reaches the store")
            assertNull(store.cardFor(fixtureKey), "the store must never be called with invalid content")
            assertEquals(emptyList<HistoryRow>(), store.history)
        }
    }

    @Test
    fun `a second preview from one provider attempt is treated as invalid output`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(LookupResult.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, true), result)
        assertEquals(listOf("accepted", "preview", "error:invalid_provider_output"), log, "preview is at most once")
        assertNull(store.cardFor(fixtureKey))
    }

    // ── acceptance: contention and the two-slot bound ───────────────────────

    @Test
    fun `same-key contention answers lookup_in_progress and a later call gets the completed card`() = withPool(1) { pool ->
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider()
        val subject = service(store, provider)
        val gate = provider.gateFor(fixtureKey)
        provider.script = { request, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }

        val firstSink = RecordingSink(log)
        val firstFuture = pool.submit(Callable { subject.lookup(validRequest("делать из мухи слона"), firstSink) })
        await(gate.started, "the first lookup to hold the reservation inside the provider")

        val loserSink = RecordingSink(log)
        val loser = subject.lookup(validRequest("Делать из Мухи Слона"), loserSink)
        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.LOOKUP_IN_PROGRESS, true),
            loser,
            "the second simultaneous miss on one key is told a lookup is in progress",
        )
        assertEquals(listOf("accepted", "error:lookup_in_progress"), loserSink.tokens)
        assertTrue(loserSink.errorFor(LookupStreamErrorCode.LOOKUP_IN_PROGRESS).retryable, "lookup_in_progress retries per §4")
        assertEquals(0, store.history.size, "contention must not write anything")
        assertEquals(1, provider.requests.size, "the loser never reaches the provider")

        gate.release.countDown()
        val winner = firstFuture.get(10, TimeUnit.SECONDS)
        assertTrue(winner is LookupResult.GeneratedHit && winner.terminalEventEmitted, "the holder completes: $winner")
        assertEquals(1, store.history.size)

        val afterSink = RecordingSink(log)
        val after = subject.lookup(validRequest("делать из мухи слона"), afterSink)
        assertTrue(after is LookupResult.StoredHit, "the finished generation's card answers the next call")
        assertEquals((winner as LookupResult.GeneratedHit).card, (after as LookupResult.StoredHit).card)
    }

    @Test
    fun `the third simultaneous distinct miss is refused as busy and each released slot admits again`() = withPool(2) { pool ->
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, _ ->
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)
        val key1 = keyOf("первый занятый ключ")
        val key2 = keyOf("второй занятый ключ")
        val key3 = keyOf("третий ключ")
        val key4 = keyOf("четвёртый ключ")
        val gate1 = provider.gateFor(key1)
        val gate2 = provider.gateFor(key2)

        val future1 = pool.submit(Callable { subject.lookup(validRequest("первый занятый ключ"), RecordingSink(log)) })
        val future2 = pool.submit(Callable { subject.lookup(validRequest("второй занятый ключ"), RecordingSink(log)) })
        await(gate1.started, "generation for the first key")
        await(gate2.started, "generation for the second key")

        val busySink = RecordingSink(log)
        val busy = subject.lookup(validRequest("третий ключ"), busySink)
        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.BUSY, true),
            busy,
            "two distinct keys fill §6's two slots; a third is refused, not queued",
        )
        assertEquals(listOf("accepted", "error:busy"), busySink.tokens)
        assertTrue(busySink.errorFor(LookupStreamErrorCode.BUSY).retryable, "busy retries per §4")
        assertTrue(provider.requests.none { it.key == key3 }, "a refused key never reaches the provider")

        gate1.release.countDown()
        gate2.release.countDown()
        assertTrue(future1.get(10, TimeUnit.SECONDS) is LookupResult.GeneratedHit)
        assertTrue(future2.get(10, TimeUnit.SECONDS) is LookupResult.GeneratedHit)

        val fourth = subject.lookup(validRequest("четвёртый ключ"), RecordingSink(log))
        assertTrue(fourth is LookupResult.GeneratedHit, "both reservations were released, so a new key generates: $fourth")
        assertTrue(provider.requests.any { it.key == key4 })
    }

    // ── acceptance: failures leave no trace and release the slot ────────────

    @Test
    fun `each typed provider failure emits its §4 code and persists nothing`() {
        for ((failure, code) in listOf(
            ProviderFailure.UnsupportedPhrase to LookupStreamErrorCode.UNSUPPORTED_PHRASE,
            ProviderFailure.Timeout to LookupStreamErrorCode.PROVIDER_TIMEOUT,
            ProviderFailure.Unavailable to LookupStreamErrorCode.PROVIDER_UNAVAILABLE,
        )) {
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { _, _ -> ProviderResult.Failed(failure) }
            val subject = service(store, provider)
            val request = validRequest("делать из мухи слона")

            val result = subject.lookup(request, RecordingSink(log))

            assertEquals(LookupResult.Rejected(code, true), result, "$failure must surface as $code")
            assertEquals(listOf("accepted", "error:${code.wireValue}"), log)
            assertNull(store.cardFor(fixtureKey), "$failure leaves no card")
            assertEquals(emptyList<HistoryRow>(), store.history, "$failure leaves no history")

            provider.script = { req, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE)
            }
            val retry = subject.lookup(request, RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "the failure released the reservation: $retry")
        }
    }

    @Test
    fun `a provider crash outside the typed contract is a retryable provider_unavailable`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { _, _ -> throw IllegalStateException("adapter exploded") }
        val subject = service(store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, true), result)
        assertEquals(listOf("accepted", "error:provider_unavailable"), log)
        assertNull(store.cardFor(fixtureKey))
    }

    // ── acceptance: the deadline is rechecked at the persist ────────────────

    @Test
    fun `a provider that returns after its deadline cannot persist a late payload`() {
        val log = newLog()
        val store = RecordingStore(log)
        val nano = NanoClock()
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            nano.advanceTo(request.deadlineNanos + 1)
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider, nanoTime = nano)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true),
            result,
            "a success that arrives after the deadline is not persisted (T-006 note)",
        )
        assertEquals(listOf("accepted", "preview", "error:provider_timeout"), log, "the preview stands but nothing commits")
        assertNull(store.cardFor(fixtureKey))
        assertEquals(emptyList<HistoryRow>(), store.history)

        provider.script = { req, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE)
        }
        val retry = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
        assertTrue(retry is LookupResult.GeneratedHit, "the timeout released the reservation: $retry")
    }

    @Test
    fun `a deadline already passed at admission never spends a provider call`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider()
        val subject = service(store, provider, providerTimeout = Duration.ZERO)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true), result)
        assertEquals(listOf("accepted", "error:provider_timeout"), log)
        assertEquals(emptyList<ProviderRequest>(), provider.requests, "there was no time left to spend")

        val generous = service(store, provider)
        provider.script = { req, _ -> ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE) }
        assertTrue(generous.lookup(validRequest("делать из мухи слона"), RecordingSink(log)) is LookupResult.GeneratedHit)
    }

    @Test
    fun `a caller interrupted before generation surfaces as provider_timeout and persists nothing`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { req, _ -> ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE) }
        val subject = service(store, provider)
        val request = validRequest("делать из мухи слона")

        Thread.currentThread().interrupt()
        val result = try {
            subject.lookup(request, RecordingSink(log))
        } finally {
            Thread.interrupted()
        }

        assertEquals(LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true), result)
        assertEquals(listOf("accepted", "error:provider_timeout"), log)
        assertEquals(emptyList<ProviderRequest>(), provider.requests)
        assertNull(store.cardFor(fixtureKey))

        provider.script = { req, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE)
        }
        assertTrue(subject.lookup(request, RecordingSink(log)) is LookupResult.GeneratedHit)
    }

    @Test
    fun `a caller interrupted during generation does not commit the result it returned`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            Thread.currentThread().interrupt()
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)

        val result = try {
            subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
        } finally {
            Thread.interrupted()
        }

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true),
            result,
            "the same cancellation binds the persist, not just the provider port",
        )
        assertEquals(1, provider.requests.size)
        assertEquals(listOf("accepted", "preview", "error:provider_timeout"), log)
        assertNull(store.cardFor(fixtureKey))
        assertEquals(emptyList<HistoryRow>(), store.history)
    }

    // ── acceptance: sink failures and persisted consistency ─────────────────

    @Test
    fun `a sink failure at the preview aborts before any commit and releases the reservation`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)
        val brokenSink = RecordingSink(log).apply { failOn = "preview" }
        val request = validRequest("делать из мухи слона")

        val result = subject.lookup(request, brokenSink)

        assertEquals(LookupResult.Interrupted, result, "a broken stream before commit aborts the lookup")
        assertEquals(listOf("accepted", "preview"), brokenSink.tokens, "no terminal was forced onto a dead stream")
        assertNull(store.cardFor(fixtureKey), "§4: a failed send before persistence leaves no card")
        assertEquals(emptyList<HistoryRow>(), store.history, "and no history entry")

        val retry = subject.lookup(request, RecordingSink(log))
        assertTrue(retry is LookupResult.GeneratedHit, "the abort released the reservation: $retry")
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `a provider that swallows the preview callback failure still lands on the abort`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            try {
                onPreview.onPreview(validPreview())
            } catch (@Suppress("SwallowedException") e: RuntimeException) {
                // a hypothetical adapter that swallows the service's own throw
            }
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)
        val sink = RecordingSink(log).apply { failOn = "preview" }

        val result = subject.lookup(validRequest("делать из мухи слона"), sink)

        assertEquals(LookupResult.Interrupted, result, "the recorded break decides, not the provider's manners")
        assertNull(store.cardFor(fixtureKey))
        assertEquals(emptyList<HistoryRow>(), store.history)
    }

    @Test
    fun `a sink failure after the commit leaves the card and history persisted and the slots free`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)
        val key1 = keyOf("ключ первый провал")
        val key2 = keyOf("ключ второй провал")

        val firstSink = RecordingSink(log).apply { failOn = "complete" }
        val first = subject.lookup(validRequest("ключ первый провал"), firstSink)
        val secondSink = RecordingSink(log).apply { failOn = "complete" }
        val second = subject.lookup(validRequest("ключ второй провал"), secondSink)

        assertTrue(first is LookupResult.GeneratedHit && !first.terminalEventEmitted, "the stream broke after commit: $first")
        assertTrue(second is LookupResult.GeneratedHit && !second.terminalEventEmitted)
        assertEquals(listOf("accepted", "preview", "complete"), firstSink.tokens, "the complete write was attempted")
        assertEquals((first as LookupResult.GeneratedHit).card, store.cardFor(key1), "§4: a committed lookup stays visible")
        assertEquals((second as LookupResult.GeneratedHit).card, store.cardFor(key2))
        assertEquals(2, store.history.size, "each committed lookup has exactly one history row, failed stream or not")

        val third = subject.lookup(validRequest("ключ третий"), RecordingSink(log))
        assertTrue(third is LookupResult.GeneratedHit, "both broken runs released their slots: $third")

        val seeded = seededCard(keyOf("закручивание гаек"), "Закручивание гаек")
        store.seed(keyOf("закручивание гаек"), seeded)
        val storedSink = RecordingSink(log).apply { failOn = "complete" }
        val stored = subject.lookup(validRequest("закручивание гаек"), storedSink)
        assertTrue(stored is LookupResult.StoredHit && !stored.terminalEventEmitted, "the stored path answers alike: $stored")
        assertEquals(1, store.history.count { it.cardId == seeded.id }, "a dead stream must not duplicate the history row")
    }

    // ── acceptance: storage failures ────────────────────────────────────────

    @Test
    fun `a storage failure at any point is a retryable storage_failure that persists nothing`() {
        // Probe failure: before the slot is even considered.
        run {
            val log = newLog()
            val store = RecordingStore(log).apply { failFind = true }
            val provider = ScriptedProvider()
            val subject = service(store, provider)

            val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

            assertEquals(LookupResult.Rejected(LookupStreamErrorCode.STORAGE_FAILURE, true), result)
            assertEquals(listOf("accepted", "error:storage_failure"), log)
            assertEquals(emptyList<ProviderRequest>(), provider.requests, "a dead database must not be papered over with a model call")

            store.failFind = false
            provider.script = { req, _ -> ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE) }
            assertTrue(subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log)) is LookupResult.GeneratedHit)
        }

        // History-write failure on the stored path: the hit must not half-record.
        run {
            val log = newLog()
            val store = RecordingStore(log).apply { failRecordStored = true }
            val seeded = seededCard(fixtureKey, fixtureContent.source.phrase)
            store.seed(fixtureKey, seeded)
            val subject = service(store, ScriptedProvider())

            val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

            assertEquals(LookupResult.Rejected(LookupStreamErrorCode.STORAGE_FAILURE, true), result)
            assertEquals(emptyList<HistoryRow>(), store.history, "the failed transaction recorded nothing")

            store.failRecordStored = false
            assertTrue(subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log)) is LookupResult.StoredHit)
            assertEquals(1, store.history.size)
        }

        // Commit failure on the generation path: the reservation still comes back.
        run {
            val log = newLog()
            val store = RecordingStore(log).apply { failInsert = true }
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)

            val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

            assertEquals(LookupResult.Rejected(LookupStreamErrorCode.STORAGE_FAILURE, true), result)
            assertEquals(listOf("accepted", "preview", "error:storage_failure"), log)
            assertNull(store.cardFor(fixtureKey), "a failed commit wrote nothing")
            assertEquals(emptyList<HistoryRow>(), store.history)

            store.failInsert = false
            val retry = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "the insert failure released the reservation: $retry")
        }
    }

    @Test
    fun `an insert that loses the key conflict completes with the winner the store returns`() {
        val log = newLog()
        val store = RecordingStore(log)
        // A racing winner lands after the after-slot recheck but before this
        // lookup's insert — the store's ON CONFLICT rule decides the key, and
        // the service completes with the card it returns, not with its own
        // attempt (T-005 note).
        val racingWinner = seededCard(fixtureKey, fixtureContent.source.phrase)
        store.beforeInsertHook = { store.seed(fixtureKey, racingWinner) }
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(request.key).copy(meaning = "the attempt's dropped content"), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertTrue(result is LookupResult.GeneratedHit, "the lookup still completes: $result")
        assertEquals(racingWinner, (result as LookupResult.GeneratedHit).card, "the store's winner is the completed card")
        assertEquals(racingWinner, store.cardFor(fixtureKey), "the attempt's content was dropped, not merged")
        val row = store.history.single()
        assertEquals(racingWinner.id, row.cardId, "history records the completed lookup against the winner")

        val repeat = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
        assertTrue(repeat is LookupResult.StoredHit, "and from then on the winner answers as stored: $repeat")
        assertEquals(racingWinner, (repeat as LookupResult.StoredHit).card)
    }

    // ── Spring wiring ───────────────────────────────────────────────────────

    @Test
    fun `the service registers against the store and provider beans`() {
        val log = newLog()
        val store = RecordingStore(log)
        store.seed(fixtureKey, seededCard(fixtureKey, fixtureContent.source.phrase))
        val provider = ScriptedProvider()

        ApplicationContextRunner()
            .withBean(CardStore::class.java, { store })
            .withBean(LookupProvider::class.java, { provider })
            .withUserConfiguration(LookupService::class.java)
            .run { context: ApplicationContext ->
                val subject = context.getBean(LookupService::class.java)
                val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
                assertTrue(result is LookupResult.StoredHit, "the wired bean serves the stored card: $result")
                assertTrue(result.terminalEventEmitted)
                assertEquals(1, store.history.size)
            }
    }

    // ── plumbing ────────────────────────────────────────────────────────────

    private fun newLog(): MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

    private fun withPool(size: Int, block: (ExecutorService) -> Unit) {
        val pool = Executors.newFixedThreadPool(size)
        try {
            block(pool)
        } finally {
            pool.shutdownNow()
            check(pool.awaitTermination(10, TimeUnit.SECONDS)) { "pool threads did not finish" }
        }
    }

    private fun await(latch: CountDownLatch, what: String) {
        assertTrue(latch.await(10, TimeUnit.SECONDS), "timed out waiting for $what")
    }

    private fun RecordingSink.errorFor(code: LookupStreamErrorCode) =
        events.filterIsInstance<LookupEvent.Error>().single { it.error.code == code }.error

    private companion object {
        val FIXTURE_INSTANT: Instant = Instant.parse("2026-12-11T10:00:00Z")
        val FIXED_CLOCK: Clock = Clock.fixed(FIXTURE_INSTANT, ZoneOffset.UTC)
        val DOUBLE_PROVENANCE = GeneratedProvenance("fake", "fake-deterministic", "poc-1")
        const val nanoStartNanos = 0L
    }
}
