package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentSchema
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.RequestValidator
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.domain.ServedFrom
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
import com.fasterxml.jackson.databind.JsonMappingException
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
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
import org.junit.jupiter.api.Assertions.assertFalse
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
 * per-key [Gate] latches, and every timing decision goes through a clock the
 * test advances by hand — [NanoClock] for the monotonic budget, [MovingClock]
 * for the wall clock a write is stamped with — so "the deadline was rechecked",
 * "the success was late", and "the row was stamped when it was written" are
 * assertions on a value, not on a sleep.
 *
 * Event ordering is asserted through one shared [log]: the sink and the store
 * append tokens to the same list, so "preview before commit, complete after
 * commit" is a single ordered list, and "nothing persisted" is a log without
 * `insert` — no timing argument needed.
 *
 * Failures are injected in the shapes the real boundaries produce them in, not
 * in one convenient shape: a store failure is thrown both as an unchecked
 * failure and as the checked `JsonMappingException` the JDBC row mapper gets
 * while decoding stored content ([checkedStoredDecodeFailure] produces that
 * second one by actually failing a real decode), and a sink's failed write is
 * thrown both as an unchecked failure and as the `IOException` a socket write
 * to a disconnected client reports. Every case where the two differ is run
 * twice, once per shape, so a fix for one shape cannot quietly break the other.
 *
 * Concurrency is gated, not raced: a gated provider blocks inside
 * [LookupProvider.generate] while the calling thread holds the reservation,
 * and the test releases the gate only after it has observed the contended
 * answer; the blocked-terminal-write test gates the *sink* the same way,
 * parking a lookup thread inside one event's write until the test opens that
 * latch. Latches bound every wait, so a broken interaction fails with a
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

    /**
     * A ceiling the contract pins, read from the packaged schema rather than
     * repeated here, so a preview built from it is over the line the validator
     * actually enforces rather than over a number this test remembers.
     */
    private fun schemaLimit(pointer: String, keyword: String): Int {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream(CardContentSchema.CONTENT_CLASSPATH)) {
            "${CardContentSchema.CONTENT_CLASSPATH} is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        return DomainJson.readDocument(text).at(pointer).get(keyword).asInt()
    }

    private fun seededCard(key: LookupKey, displayPhrase: String): Card =
        Card(
            id = UUID.randomUUID(),
            revision = 3,
            updatedAt = FIXTURE_INSTANT,
            provenance = SeedProvenance,
            content = fixtureContent.copy(source = CardSource(displayPhrase, key.sourceLanguage)),
        )

    /** A committed generation, as it sits in storage after a default-mode lookup stored it. */
    private fun generatedCard(key: LookupKey): Card =
        Card(
            id = UUID.randomUUID(),
            revision = 1,
            updatedAt = FIXTURE_INSTANT,
            provenance = DOUBLE_PROVENANCE,
            content = generatedContentFor(key),
        )

    private fun service(
        store: CardStore,
        provider: LookupProvider,
        providerTimeout: Duration = LookupService.DEFAULT_PROVIDER_TIMEOUT,
        clock: Clock = FIXED_CLOCK,
        nanoTime: () -> Long = NanoClock(),
        mode: LookupMode = LookupMode.POC,
    ): LookupService = LookupService(store, provider, providerTimeout, clock, nanoTime, mode)

    // ── recording doubles ───────────────────────────────────────────────────

    /**
     * A [CardStore] with [JdbcCardStore]'s semantics: [findCard] reads without
     * writing; [recordStoredLookup] and [insertGeneratedCard] write card and
     * history as one synchronized step (the double's stand-in for one
     * transaction); an insert onto an occupied key keeps the stored card and
     * records history against that winner. Failure switches throw before any
     * write, standing in for a database failure mid-call, and they are
     * available in both shapes the real store fails in: [failFind] and friends
     * throw the unchecked failure a JDBC call or its Spring translation raises,
     * [failWithJsonOn] the checked [JsonMappingException] its row mapper raises
     * while decoding a stored card's content. Neither writes anything, which is
     * what an aborted transaction leaves.
     */
    private class RecordingStore(
        private val log: MutableList<String>,
        private val logFindCalls: Boolean = false,
    ) : CardStore {
        private val cardsByKey = HashMap<LookupKey, Card>()
        val history = mutableListOf<HistoryRow>()

        /** How many [findCard] probes have run, so a mode's probe count is an assertion, not an inference. */
        var findCalls: Int = 0
            private set

        /** Fires once, on the first [findCard] miss, to simulate a card appearing. */
        var afterFindMissHook: (() -> Unit)? = null

        /** Fires inside the insert step before the winner is decided — a racing commit. */
        var beforeInsertHook: (() -> Unit)? = null

        var failFind: Boolean = false
        var failRecordStored: Boolean = false
        var failInsert: Boolean = false

        /**
         * The exchange that fails with the checked JSON decode failure instead of
         * answering. The after-slot recheck is [recordStoredLookup] on a key the
         * pre-slot probe found nothing under, so [StoreExchange.RECORD] covers
         * both of the service's calls to it.
         */
        var failWithJsonOn: StoreExchange? = null

        fun seed(key: LookupKey, card: Card) {
            synchronized(this) { cardsByKey[key] = card }
        }

        fun cardFor(key: LookupKey): Card? = synchronized(this) { cardsByKey[key] }

        override fun findCard(key: LookupKey): Card? = synchronized(this) {
            findCalls += 1
            if (logFindCalls) log += "findCard"
            if (failWithJsonOn == StoreExchange.FIND) throw checkedStoredDecodeFailure()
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
                if (failWithJsonOn == StoreExchange.RECORD) throw checkedStoredDecodeFailure()
                if (failRecordStored) throw IllegalStateException("db down")
                val card = cardsByKey[key] ?: return null
                history += HistoryRow(card.id, submittedPhrase, lookedUpAt)
                log += "recordStored"
                card
            }

        override fun insertGeneratedCard(submission: GeneratedCard): Card = synchronized(this) {
            if (failWithJsonOn == StoreExchange.INSERT) throw checkedStoredDecodeFailure()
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

    /**
     * A hand-moved monotonic clock: deadlines and rechecks become exact values.
     * Its reading can start anywhere, including just under the `Long` ceiling the
     * real [System.nanoTime] readings live under some distance below.
     */
    private class NanoClock(initial: Long = 0) : () -> Long {
        private val now = AtomicLong(initial)
        fun advanceTo(value: Long) { now.set(value) }
        fun advance(delta: Long) { now.addAndGet(delta) }
        override fun invoke(): Long = now.get()
    }

    /**
     * A hand-moved wall clock. The seconds a generation spends are a value the
     * test sets rather than a sleep, so the instant a write stamps its rows with
     * is an instant the test can compare against. The double ignores zone
     * changes: [LookupService] reads only the instant from its clock.
     *
     * [onRead] runs on every read, before the instant is returned. A real clock
     * read is not free and not separate from the monotonic budget — it is work
     * the lookup spends wall time on — so a test that wants "the budget was spent
     * by the stamp read itself" arms this hook with the [NanoClock] advance it
     * stands for, and reads it as the count of reads that happened after arming.
     */
    private class MovingClock(start: Instant) : Clock() {
        private var current = start
        var onRead: (() -> Unit)? = null
        fun advanceTo(value: Instant) { current = value }
        override fun instant(): Instant {
            onRead?.invoke()
            return current
        }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    /** Records the §4 sequence as tokens and can fail the write of one event kind. */
    private class RecordingSink(private val log: MutableList<String>) : LookupEventSink {
        val events = mutableListOf<LookupEvent>()
        val tokens = mutableListOf<String>()

        /** An event whose token starts with this prefix throws on its write, once. */
        var failOn: String? = null

        /**
         * What a failed write raises: the unchecked failure a sink reports when
         * it simply cannot go on, or the [IOException] a socket or a servlet
         * response reports for a client that disconnected — the checked shape
         * [LookupEventSink.emit] permits and Kotlin does not force the service to
         * react to.
         */
        var failWithIo: Boolean = false

        override fun emit(event: LookupEvent) {
            val token = eventToken(event)
            events += event
            tokens += token
            log += token
            val pattern = failOn
            if (pattern != null && token.startsWith(pattern)) {
                failOn = null
                if (failWithIo) throw IOException("client disconnected mid-stream")
                throw IllegalStateException("client disconnected mid-stream")
            }
        }
    }

    /**
     * A sink that parks the lookup thread *inside* the write of one event kind
     * — the stand-in for a transport whose client stopped draining its socket
     * mid-frame. [blocked] fires the moment the gated write is attempted,
     * before the wait, so the test can observe and act while only that write
     * is outstanding; [opened] is what lets the parked write finish. Whether
     * the reservation was already back when the write parked is then
     * something the test's next lookup answers, not a timing argument.
     */
    private class BlockingSink(private val log: MutableList<String>) : LookupEventSink {
        val tokens = mutableListOf<String>()

        /** Fires once, when the gated write is attempted, before waiting on [opened]. */
        val blocked = CountDownLatch(1)

        /** The test counts this down to let the parked write finish. */
        val opened = CountDownLatch(1)

        /** An event whose token starts with this prefix parks its write, once. */
        var blockOn: String? = null

        override fun emit(event: LookupEvent) {
            val token = eventToken(event)
            tokens += token
            log += token
            val pattern = blockOn
            if (pattern != null && token.startsWith(pattern)) {
                blockOn = null
                blocked.countDown()
                check(opened.await(10, TimeUnit.SECONDS)) { "the test never opened the parked '$token' write" }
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

    @Test
    fun `a generated card and its history row are stamped when they are written, not when the lookup started`() {
        val log = newLog()
        val store = RecordingStore(log)
        val wall = MovingClock(FIXTURE_INSTANT)
        val nano = NanoClock()
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            // Generation takes most of §6's budget, on both clocks: the wall
            // clock is what a written row is stamped with, the monotonic one is
            // what bounds the work, and a write boundary four seconds into a
            // lookup is exactly where the two can be told apart.
            wall.advanceTo(AFTER_GENERATION_AT)
            nano.advance(GENERATION_SPENT.toNanos())
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider, clock = wall, nanoTime = nano)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertTrue(result is LookupResult.GeneratedHit, "the commit is still inside the budget: $result")
        val card = (result as LookupResult.GeneratedHit).card
        val row = store.history.single()
        assertEquals(
            AFTER_GENERATION_AT,
            row.lookedUpAt,
            "history is stamped with the instant its write was issued; a stamp captured when the lookup started would be ${FIXTURE_INSTANT}",
        )
        assertEquals(
            AFTER_GENERATION_AT,
            card.updatedAt,
            "GeneratedCard binds the new card's updated_at to the same instant history gets",
        )
        assertEquals(row.lookedUpAt, card.updatedAt, "card and history carry one completion instant, the instant the lookup completed")

        // The stored path stamps its row the same way: from the clock, at its own
        // write, so a repeat's row is stamped when the repeat ran rather than
        // carrying any earlier instant the service happened to have read.
        wall.advanceTo(AFTER_STORED_RECORD_AT)
        nano.advance(Duration.ofSeconds(2).toNanos())
        val repeat = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
        assertTrue(repeat is LookupResult.StoredHit, "the repeat is served from storage: $repeat")
        val repeatRow = store.history[1]
        assertEquals(AFTER_STORED_RECORD_AT, repeatRow.lookedUpAt, "the stored row carries its own write instant")
        assertEquals(card.id, repeatRow.cardId, "and still points at the card the first lookup stored")
    }

    // ── acceptance: validating before anything is shown or stored ───────────

    @Test
    fun `an invalid preview is never emitted and fails the lookup as invalid provider output`() {
        val registerMax = schemaLimit("/\$defs/variant/properties/register", "maxLength")
        val badPreviews = listOf(
            validPreview().copy(meaning = "\u0001" + validPreview().meaning),
            validPreview().copy(variant = validPreview().variant.copy(example = "   ")),
            validPreview().copy(variant = validPreview().variant.copy(phrase = "a".repeat(161))),
            // One code point past the register ceiling the packaged schema pins,
            // spelled in supplementary characters, which are two UTF-16 units
            // apiece: this preview fails the card's own limit, and fails it for
            // counting code points rather than the units the string carries in.
            validPreview().copy(variant = validPreview().variant.copy(register = "😀".repeat(registerMax + 1))),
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
        val key5 = keyOf("пятый ключ")
        val gate1 = provider.gateFor(key1)
        val gate2 = provider.gateFor(key2)
        val gate4 = provider.gateFor(key4)
        val gate5 = provider.gateFor(key5)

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

        // Both reservations come back, not one of them: two new distinct misses
        // are admitted *together* and both must reach the provider, so a slot
        // that was never released would answer one of them `busy`.
        val future4 = pool.submit(Callable { subject.lookup(validRequest("четвёртый ключ"), RecordingSink(log)) })
        val future5 = pool.submit(Callable { subject.lookup(validRequest("пятый ключ"), RecordingSink(log)) })
        await(gate4.started, "generation for the fourth key")
        await(gate5.started, "generation for the fifth key")
        gate4.release.countDown()
        gate5.release.countDown()
        val fourth = future4.get(10, TimeUnit.SECONDS)
        val fifth = future5.get(10, TimeUnit.SECONDS)

        assertTrue(fourth is LookupResult.GeneratedHit, "a released slot admits a new key: $fourth")
        assertTrue(fifth is LookupResult.GeneratedHit, "so does the second released slot: $fifth")
        assertTrue(provider.requests.any { it.key == key4 } && provider.requests.any { it.key == key5 }, "both new keys were generated, not refused")
    }

    @Test
    fun `blocked terminal writes leave generation slots and failed keys available`() = withPool(3) { pool ->
        val log = newLog()
        val store = RecordingStore(log)
        val keyA = keyOf("ключ альфа запись заблокирована")
        val keyB = keyOf("ключ бета запись заблокирована")
        val keyC = keyOf("ключ гамма холодный")
        // Per-key attempt counter: only the *first* attempt at B fails, so the
        // retry proving it reached the provider proves the failed lookup's key
        // and slot came back — a stored answer or a refusal could not.
        val attempts = ConcurrentHashMap<String, Int>()
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            val attempt = attempts.merge(request.key.normalizedPhrase, 1) { _, prior -> prior + 1 }
            if (request.key == keyB && attempt == 1) {
                ProviderResult.Failed(ProviderFailure.Unavailable)
            } else {
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
        }
        val subject = service(store, provider)

        // A's generation ends in a commit and B's in a provider failure, and
        // each then parks its own transport writing the terminal event — A's
        // `complete` after the insert, B's first attempt's `lookup_error`.
        // Only the writes are outstanding: the provider calls and store
        // exchanges are over, so the slot and the failed key must be back.
        val sinkA = BlockingSink(log).apply { blockOn = "complete" }
        val sinkB = BlockingSink(log).apply { blockOn = "error:" }
        val gateC = provider.gateFor(keyC)
        val futureA = pool.submit(Callable { subject.lookup(validRequest("ключ альфа запись заблокирована"), sinkA) })
        val futureB = pool.submit(Callable { subject.lookup(validRequest("ключ бета запись заблокирована"), sinkB) })

        try {
            await(sinkA.blocked, "A's complete write to reach its gate after the insert")
            await(sinkB.blocked, "B's lookup_error write to reach its gate after the provider failure")

            // C is held inside the provider while B's retry runs, so the two
            // lookups overlap and can never take turns in one slot: C succeeds
            // only if one slot is free now, and B's retry succeeds only if the
            // other is free at the same moment. Together, while both terminal
            // writes are still parked, they prove admission saw A's slot back
            // on the successful path and B's back on the failed one — had
            // either reservation leaked past its finally, one of the two would
            // have been refused `busy`.
            val futureC = pool.submit(Callable { subject.lookup(validRequest("ключ гамма холодный"), RecordingSink(log)) })
            await(gateC.started, "C to enter the provider")

            val retry = subject.lookup(validRequest("ключ бета запись заблокирована"), RecordingSink(log))
            assertTrue(
                retry is LookupResult.GeneratedHit && retry.terminalEventEmitted,
                "the failed key is admitted again while its first error write is parked and another key is generating: $retry",
            )
            val retryCard = (retry as LookupResult.GeneratedHit).card
            assertEquals(
                2,
                provider.requests.count { it.key == keyB },
                "the retry really reached the provider: the failed attempt held neither the key nor a slot",
            )

            gateC.release.countDown()
            val third = futureC.get(10, TimeUnit.SECONDS)
            assertTrue(
                third is LookupResult.GeneratedHit && third.terminalEventEmitted,
                "a cold key generates while two lookups are parked writing terminal events: $third",
            )
            assertTrue(provider.requests.any { it.key == keyC }, "the third key reached the provider rather than being refused")

            assertEquals(
                3,
                store.history.size,
                "the parked writes persisted nothing more: one history row each for A, C, and B's retry, none for B's failed attempt",
            )
            assertEquals(1, store.history.count { it.cardId == retryCard.id }, "B's retry persisted exactly one history row")
            assertTrue(
                !futureA.isDone && !futureB.isDone,
                "A and B are still parked in their terminal writes while the third key and the retry ran",
            )
        } finally {
            gateC.release.countDown()
            sinkA.opened.countDown()
            sinkB.opened.countDown()
        }

        val firstA = futureA.get(10, TimeUnit.SECONDS)
        val firstB = futureB.get(10, TimeUnit.SECONDS)
        assertTrue(
            firstA is LookupResult.GeneratedHit && firstA.terminalEventEmitted,
            "A's parked complete write lands when its gate opens: $firstA",
        )
        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, true),
            firstB,
            "B's parked lookup_error write lands when its gate opens",
        )
        assertEquals(listOf("accepted", "preview", "complete"), sinkA.tokens)
        assertEquals(listOf("accepted", "preview", "error:provider_unavailable"), sinkB.tokens)
        assertEquals(store.cardFor(keyA), (firstA as LookupResult.GeneratedHit).card, "A completed with the card its insert wrote")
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

    @Test
    fun `a provider transport failure that reaches the port as a checked IOException is answered, not thrown`() {
        for (previewSent in listOf(false, true)) {
            val why = if (previewSent) "after a valid preview reached the client" else "before any preview"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { _, onPreview ->
                if (previewSent) onPreview.onPreview(validPreview())
                // A live adapter's own transport failure: Kotlin never obliged it
                // to declare this, and the port declares no checked exception.
                throw IOException("provider connection reset")
            }
            val subject = service(store, provider)
            val sink = RecordingSink(log)
            val request = validRequest("делать из мухи слона")
            val expected = if (previewSent) {
                listOf("accepted", "preview", "error:provider_unavailable")
            } else {
                listOf("accepted", "error:provider_unavailable")
            }

            val result = subject.lookup(request, sink)

            assertEquals(
                LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, true),
                result,
                "returning a §4 result is the point: an escaping IOException would have failed this call: $why",
            )
            assertEquals(expected, log, "the valid preview stands and the terminal closes the stream: $why")
            assertTrue(sink.errorFor(LookupStreamErrorCode.PROVIDER_UNAVAILABLE).retryable, "an unreachable provider is retryable per §4")
            assertNull(store.cardFor(fixtureKey), "and nothing persisted: $why")
            assertEquals(emptyList<HistoryRow>(), store.history, "and nothing persisted: $why")

            provider.script = { req, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE)
            }
            val retry = subject.lookup(request, RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "the failure released the reservation: $retry / $why")
        }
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
    fun `a lookup whose budget is spent while its submission is prepared persists nothing`() {
        // PR 24 review round 1: the cancellation recheck that guards the write
        // must be the last thing decided before the store is called. The provider
        // here answers with GENERATION_SPENT of its budget left over, so every
        // recheck it is followed by passes — and the wall-clock read that stamps
        // the write is itself what spends the rest. A recheck run before that
        // read passes, then the insert commits a payload whose budget is gone.
        val log = newLog()
        val store = RecordingStore(log)
        val nano = NanoClock()
        val wall = MovingClock(FIXTURE_INSTANT)
        var stampReads = 0
        val provider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            nano.advance(GENERATION_SPENT.toNanos())
            // Armed only now, after the after-slot recheck read the clock, so the
            // single read this hook counts is the persist-boundary one.
            wall.onRead = {
                stampReads += 1
                nano.advanceTo(request.deadlineNanos)
            }
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider, clock = wall, nanoTime = nano)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(1, stampReads, "the write stamp really was read: the timeout follows the preparation, not an earlier check")
        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true),
            result,
            "a lookup cancelled while assembling its submission does not call the store",
        )
        assertEquals(listOf("accepted", "preview", "error:provider_timeout"), log, "the preview stands, the insert never happened")
        assertNull(store.cardFor(fixtureKey), "no card for a lookup that stopped before the write")
        assertEquals(emptyList<HistoryRow>(), store.history, "and no history row either")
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
    fun `a budget that starts near the monotonic ceiling still has its whole budget left`() {
        // A monotonic reading just short of the `Long` ceiling, which is where a
        // real System.nanoTime value eventually lands: its deadline, computed as
        // `start + budget` for the provider port, wraps to the negative side
        // while the next reading is still a huge positive. Comparing a reading
        // against that wrapped deadline would report a brand-new budget as long
        // expired; comparing it against the *start* sees the 500 nanoseconds this
        // provider actually spent.
        val log = newLog()
        val store = RecordingStore(log)
        val nano = NanoClock(NEAR_MONOTONIC_CEILING_NANOS)
        val provider = ScriptedProvider { request, onPreview ->
            assertTrue(
                request.deadlineNanos < NEAR_MONOTONIC_CEILING_NANOS,
                "this test only proves anything if the absolute deadline really wrapped",
            )
            onPreview.onPreview(validPreview())
            nano.advance(500)
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider, nanoTime = nano)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertTrue(
            result is LookupResult.GeneratedHit,
            "500 ns of a six-second budget is not a timeout, wrapped deadline or not: $result",
        )
        assertEquals(listOf("accepted", "preview", "insert", "complete"), log)
        assertEquals(1, store.history.size)

        // The same near-ceiling start still refuses a budget that really is spent,
        // so the elapsed comparison is not simply a lenient one.
        val spentLog = newLog()
        val spentStore = RecordingStore(spentLog)
        val spentNano = NanoClock(NEAR_MONOTONIC_CEILING_NANOS)
        val spentProvider = ScriptedProvider { request, onPreview ->
            onPreview.onPreview(validPreview())
            spentNano.advance(LookupService.DEFAULT_PROVIDER_TIMEOUT.toNanos() + 1)
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val spentSubject = service(spentStore, spentProvider, nanoTime = spentNano)

        val spentResult = spentSubject.lookup(validRequest("делать из мухи слона"), RecordingSink(spentLog))

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true),
            spentResult,
            "a budget spent past the ceiling is still a timeout and still persists nothing",
        )
        assertEquals(listOf("accepted", "preview", "error:provider_timeout"), spentLog)
        assertNull(spentStore.cardFor(fixtureKey))
        assertEquals(emptyList<HistoryRow>(), spentStore.history)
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
    //
    // A transport that lost its client fails a write with `IOException`; a sink
    // that cannot go on for any other reason fails it unchecked. Each case
    // below runs the lookup against both shapes, because §4's answer — stop, and
    // let what already persisted stand — may not depend on which one the
    // transport happened to use.

    @Test
    fun `a sink failure at accepted interrupts the lookup before any store or provider work`() {
        for (ioFailure in listOf(false, true)) {
            val why = "failed accepted write (IOException=$ioFailure)"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val sink = RecordingSink(log).apply {
                failOn = "accepted"
                failWithIo = ioFailure
            }

            val result = subject.lookup(validRequest("делать из мухи слона"), sink)

            assertEquals(LookupResult.Interrupted, result, "the stream died before the lookup began: $why")
            assertEquals(listOf("accepted"), sink.tokens, "nothing was sent after the refused write: $why")
            assertEquals(emptyList<ProviderRequest>(), provider.requests, "a dead stream does not spend a model call: $why")
            assertEquals(emptyList<HistoryRow>(), store.history, "and it writes nothing: $why")

            val retry = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "nothing was held, so the next lookup runs: $retry / $why")
        }
    }

    @Test
    fun `a sink failure at the preview aborts before any commit and releases the reservation`() {
        for (ioFailure in listOf(false, true)) {
            val why = "failed preview write (IOException=$ioFailure)"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val brokenSink = RecordingSink(log).apply {
                failOn = "preview"
                failWithIo = ioFailure
            }
            val request = validRequest("делать из мухи слона")

            val result = subject.lookup(request, brokenSink)

            assertEquals(LookupResult.Interrupted, result, "a broken stream before commit aborts the lookup: $why")
            assertEquals(listOf("accepted", "preview"), brokenSink.tokens, "no terminal was forced onto a dead stream: $why")
            assertNull(store.cardFor(fixtureKey), "§4: a failed send before persistence leaves no card: $why")
            assertEquals(emptyList<HistoryRow>(), store.history, "and no history entry: $why")

            val retry = subject.lookup(request, RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "the abort released the reservation: $retry / $why")
            assertEquals(2, provider.requests.size, "the aborted lookup spent one provider call and the retry its own: $why")
        }
    }

    @Test
    fun `a provider that swallows the preview callback failure still lands on the abort`() {
        for (ioFailure in listOf(false, true)) {
            val why = "preview write refused (IOException=$ioFailure), swallowed by the adapter"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                try {
                    onPreview.onPreview(validPreview())
                } catch (@Suppress("SwallowedException") e: Exception) {
                    // a hypothetical adapter that swallows the service's own throw
                }
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val sink = RecordingSink(log).apply {
                failOn = "preview"
                failWithIo = ioFailure
            }

            val result = subject.lookup(validRequest("делать из мухи слона"), sink)

            assertEquals(LookupResult.Interrupted, result, "the recorded break decides, not the provider's manners: $why")
            assertEquals(listOf("accepted", "preview"), sink.tokens, "and nothing is sent onto the dead stream: $why")
            assertNull(store.cardFor(fixtureKey), "with nothing persisted: $why")
            assertEquals(emptyList<HistoryRow>(), store.history, "with nothing persisted: $why")
        }
    }

    @Test
    fun `a provider that wraps a refused preview send ends the lookup without another send attempt`() {
        for (ioFailure in listOf(false, true)) {
            val why = "preview write refused (IOException=$ioFailure), rethrown as the adapter's own failure"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                try {
                    onPreview.onPreview(validPreview())
                } catch (e: Exception) {
                    // An adapter that reports the callback's failure inside its
                    // own exception type: the service must still read the verdict
                    // the callback recorded, not the wrapper it travelled in.
                    throw IllegalStateException("adapter could not finish the call", e)
                }
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val sink = RecordingSink(log).apply {
                failOn = "preview"
                failWithIo = ioFailure
            }
            val request = validRequest("делать из мухи слона")

            val result = subject.lookup(request, sink)

            assertEquals(
                LookupResult.Interrupted,
                result,
                "a broken transport stays an interrupted lookup however the adapter spelled it: $why",
            )
            assertEquals(listOf("accepted", "preview"), sink.tokens, "the service sends nothing to a transport that refused one: $why")
            assertEquals(1, provider.requests.size, "and it does not retry the model call inside one lookup: $why")
            assertNull(store.cardFor(fixtureKey), "with nothing persisted: $why")
            assertEquals(emptyList<HistoryRow>(), store.history, "with nothing persisted: $why")

            val retry = subject.lookup(request, RecordingSink(log))
            assertTrue(retry is LookupResult.GeneratedHit, "the wrapper released the reservation: $retry / $why")
        }
    }

    @Test
    fun `a provider that wraps a rejected preview still answers invalid_provider_output`() {
        val log = newLog()
        val store = RecordingStore(log)
        val provider = ScriptedProvider { request, onPreview ->
            try {
                // Whitespace-only meaning: empty after normalization (§3).
                onPreview.onPreview(validPreview().copy(meaning = "   "))
            } catch (e: Exception) {
                throw IllegalStateException("adapter's own report of its output", e)
            }
            ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
        }
        val subject = service(store, provider)
        val sink = RecordingSink(log)
        val request = validRequest("делать из мухи слона")

        val result = subject.lookup(request, sink)

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, true),
            result,
            "the verdict on malformed output survives the wrapper that carried it",
        )
        assertEquals(listOf("accepted", "error:invalid_provider_output"), log, "the stream is still open, so the terminal is sent")
        assertFalse(sink.errorFor(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT).retryable, "malformed output is not a retry per §4")
        assertNull(store.cardFor(fixtureKey), "and nothing persisted")
        assertEquals(emptyList<HistoryRow>(), store.history, "and nothing persisted")

        provider.script = { req, onPreview ->
            onPreview.onPreview(validPreview())
            ProviderResult.Generated(generatedContentFor(req.key), DOUBLE_PROVENANCE)
        }
        val retry = subject.lookup(request, RecordingSink(log))
        assertTrue(retry is LookupResult.GeneratedHit, "the wrapped rejection released the reservation: $retry")
    }

    @Test
    fun `a sink failure after the commit leaves the card and history persisted and the slots free`() {
        for (ioFailure in listOf(false, true)) {
            val why = "failed complete write (IOException=$ioFailure)"
            val log = newLog()
            val store = RecordingStore(log)
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val key1 = keyOf("ключ первый провал")
            val key2 = keyOf("ключ второй провал")

            val firstSink = RecordingSink(log).apply {
                failOn = "complete"
                failWithIo = ioFailure
            }
            val first = subject.lookup(validRequest("ключ первый провал"), firstSink)
            val secondSink = RecordingSink(log).apply {
                failOn = "complete"
                failWithIo = ioFailure
            }
            val second = subject.lookup(validRequest("ключ второй провал"), secondSink)

            assertTrue(
                first is LookupResult.GeneratedHit && !first.terminalEventEmitted,
                "the stream broke after commit, and the result says so: $first / $why",
            )
            assertTrue(second is LookupResult.GeneratedHit && !second.terminalEventEmitted, "the committed outcome stands anyway: $why")
            assertEquals(listOf("accepted", "preview", "complete"), firstSink.tokens, "the complete write was attempted: $why")
            assertEquals((first as LookupResult.GeneratedHit).card, store.cardFor(key1), "§4: a committed lookup stays visible: $why")
            assertEquals((second as LookupResult.GeneratedHit).card, store.cardFor(key2))
            assertEquals(2, store.history.size, "each committed lookup has exactly one history row, failed stream or not: $why")

            val third = subject.lookup(validRequest("ключ третий"), RecordingSink(log))
            assertTrue(third is LookupResult.GeneratedHit, "both broken runs released their slots: $third / $why")

            val seeded = seededCard(keyOf("закручивание гаек"), "Закручивание гаек")
            store.seed(keyOf("закручивание гаек"), seeded)
            val storedSink = RecordingSink(log).apply {
                failOn = "complete"
                failWithIo = ioFailure
            }
            val stored = subject.lookup(validRequest("закручивание гаек"), storedSink)
            assertTrue(
                stored is LookupResult.StoredHit && !stored.terminalEventEmitted,
                "the stored path answers alike: $stored / $why",
            )
            assertEquals(
                1,
                store.history.count { it.cardId == seeded.id },
                "a dead stream must not duplicate the history row: $why",
            )
        }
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
    fun `a checked JSON failure out of the store is the sanitized storage_failure terminal`() {
        // The JDBC store reads every stored card document through DomainJson, whose
        // refusals are JsonMappingExceptions: checked IOExceptions that CardStore
        // declares no exception for, that Kotlin does not oblige the service to
        // react to, and that Spring's translation leaves alone. Each case fails one
        // of the service's store exchanges that way — after `accepted` is already on
        // the wire, where the only right answer is §4's storage_failure and not an
        // exception escaping into the transport.
        val injected: Throwable = checkedStoredDecodeFailure()
        assertTrue(
            IOException::class.java.isAssignableFrom(injected.javaClass),
            "the injected failure must be a JSON decode refusal, got ${injected.javaClass.name}",
        )
        assertTrue(
            !RuntimeException::class.java.isAssignableFrom(injected.javaClass),
            "and a checked one, which is the shape the store catches have to reach beyond RuntimeException",
        )
        for (case in listOf(
            JsonDecodeFailureCase(StoreExchange.FIND, "the pre-slot probe decoding a stored card") { store ->
                store.seed(fixtureKey, seededCard(fixtureKey, fixtureContent.source.phrase))
            },
            JsonDecodeFailureCase(StoreExchange.RECORD, "the stored hit's history transaction decoding the same card") { store ->
                store.seed(fixtureKey, seededCard(fixtureKey, fixtureContent.source.phrase))
            },
            JsonDecodeFailureCase(StoreExchange.RECORD, "the after-slot recheck decoding a card that appeared after the probe") { store ->
                val appeared = seededCard(fixtureKey, fixtureContent.source.phrase)
                store.afterFindMissHook = { store.seed(fixtureKey, appeared) }
            },
            JsonDecodeFailureCase(StoreExchange.INSERT, "the commit serializing and writing a new card") {
                // nothing to arrange: the lookup is generating, so the insert is next
            },
        )) {
            val log = newLog()
            val store = RecordingStore(log)
            case.prepare(store)
            store.failWithJsonOn = case.exchange
            val provider = ScriptedProvider { request, onPreview ->
                onPreview.onPreview(validPreview())
                ProviderResult.Generated(generatedContentFor(request.key), DOUBLE_PROVENANCE)
            }
            val subject = service(store, provider)
            val sink = RecordingSink(log)

            val result = subject.lookup(validRequest("делать из мухи слона"), sink)

            val expected = if (case.exchange == StoreExchange.INSERT) {
                listOf("accepted", "preview", "error:storage_failure")
            } else {
                listOf("accepted", "error:storage_failure")
            }
            assertEquals(
                LookupResult.Rejected(LookupStreamErrorCode.STORAGE_FAILURE, true),
                result,
                "a store that cannot read or write its JSON is §4's storage_failure, never a raw exception: ${case.where}",
            )
            assertEquals(expected, log, "the terminal closes the stream where the failure stood: ${case.where}")
            assertTrue(sink.errorFor(LookupStreamErrorCode.STORAGE_FAILURE).retryable, "storage_failure is retryable per §4")
            assertEquals(
                if (case.exchange == StoreExchange.INSERT) 1 else 0,
                provider.requests.size,
                "a store that failed is not papered over with a model call: ${case.where}",
            )
            val stillStored = store.cardFor(fixtureKey)
            assertTrue(
                stillStored == null || stillStored.provenance != DOUBLE_PROVENANCE,
                "the aborted exchange stored nothing this lookup generated: ${case.where}",
            )
            assertEquals(emptyList<HistoryRow>(), store.history, "the aborted exchange recorded no history row: ${case.where}")

            store.failWithJsonOn = null
            val fresh = subject.lookup(validRequest("совершенно новый ключ"), RecordingSink(log))
            assertTrue(
                fresh is LookupResult.GeneratedHit,
                "the failure gave its slot back, so a new key generates: $fresh / ${case.where}",
            )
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
        val sink = RecordingSink(log)

        val result = subject.lookup(validRequest("делать из мухи слона"), sink)

        assertTrue(result is LookupResult.GeneratedHit, "the lookup still completes: $result")
        assertEquals(racingWinner, (result as LookupResult.GeneratedHit).card, "the store's winner is the completed card")
        assertEquals(racingWinner, store.cardFor(fixtureKey), "the attempt's content was dropped, not merged")
        val complete = sink.completedEvent()
        assertEquals(racingWinner, complete.card, "the complete frame carries that same winner")
        assertEquals(
            ServedFrom.GENERATED,
            complete.servedFrom,
            "servedFrom names the path this lookup ran and paid for, which losing the key conflict does not rewrite",
        )
        val row = store.history.single()
        assertEquals(racingWinner.id, row.cardId, "history records the completed lookup against the winner")

        val repeatSink = RecordingSink(log)
        val repeat = subject.lookup(validRequest("делать из мухи слона"), repeatSink)
        assertTrue(repeat is LookupResult.StoredHit, "and from then on the winner answers as stored: $repeat")
        assertEquals(racingWinner, (repeat as LookupResult.StoredHit).card)
        assertEquals(ServedFrom.STORED, repeatSink.completedEvent().servedFrom, "and the repeat is labeled for the path it took")
    }

    // ── acceptance: reviewed-only (#34) ─────────────────────────────────────

    @Test
    fun `reviewed-only serves a revision 1 seed as the stored completion with one probe, no history, and no provider call`() {
        val log = newLog()
        val store = RecordingStore(log, logFindCalls = true)
        val key = keyOf("закручивание гаек")
        val seeded = seededCard(key, "Закручивание гаек").copy(revision = 1)
        store.seed(key, seeded)
        val provider = ScriptedProvider()
        val subject = service(store, provider, mode = LookupMode.REVIEWED_ONLY)

        val result = subject.lookup(validRequest("  Закручивание гаек  "), RecordingSink(log))

        assertEquals(
            LookupResult.StoredHit(seeded, terminalEventEmitted = true),
            result,
            "the authored card the probe found is the completed card",
        )
        assertEquals(listOf("accepted", "findCard", "complete"), log)
        assertEquals(1, store.findCalls, "reviewed-only calls findCard exactly once")
        assertEquals(emptyList<ProviderRequest>(), provider.requests, "reviewed-only never reaches the provider")
        assertEquals(emptyList<HistoryRow>(), store.history, "a reviewed-only read records no history")
    }

    @Test
    fun `reviewed-only answers a miss, a generated card, and a corrected seed with the exact coverage error`() {
        val cases = listOf(
            ReviewedOnlyCase("an absent key") { _, _ -> },
            ReviewedOnlyCase("a generated card") { store, key ->
                store.seed(key, generatedCard(key))
            },
            ReviewedOnlyCase("a corrected seed") { store, key ->
                store.seed(key, seededCard(key, "Закручивание гаек").copy(revision = 2))
            },
        )
        for (case in cases) {
            val log = newLog()
            val store = RecordingStore(log, logFindCalls = true)
            val key = fixtureKey
            case.arrange(store, key)
            val before = store.cardFor(key)
            val provider = ScriptedProvider()
            val subject = service(store, provider, mode = LookupMode.REVIEWED_ONLY)
            val sink = RecordingSink(log)

            val result = subject.lookup(validRequest("делать из мухи слона"), sink)

            assertEquals(
                LookupResult.Rejected(LookupStreamErrorCode.UNSUPPORTED_PHRASE, true),
                result,
                "${case.what}: the coverage error ends the lookup as a rejection",
            )
            assertEquals(
                listOf("accepted", "findCard", "error:unsupported_phrase"),
                log,
                "${case.what}: accepted, then one probe, then the coverage error",
            )
            val error = sink.errorFor(LookupStreamErrorCode.UNSUPPORTED_PHRASE)
            assertEquals("No reviewed card is available for this phrase.", error.message, case.what)
            assertFalse(error.retryable, "${case.what}: the coverage error is not retryable")
            assertEquals(1, store.findCalls, "${case.what}: findCard ran exactly once")
            assertEquals(emptyList<ProviderRequest>(), provider.requests, "${case.what}: the provider is never called")
            assertEquals(emptyList<HistoryRow>(), store.history, "${case.what}: nothing is written")
            assertEquals(before, store.cardFor(key), "${case.what}: the stored state is untouched")
        }
    }

    @Test
    fun `reviewed-only answers a failed store read with the retryable storage_failure`() {
        val log = newLog()
        val store = RecordingStore(log, logFindCalls = true).apply { failFind = true }
        val provider = ScriptedProvider()
        val subject = service(store, provider, mode = LookupMode.REVIEWED_ONLY)

        val result = subject.lookup(validRequest("делать из мухи слона"), RecordingSink(log))

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.STORAGE_FAILURE, true),
            result,
            "the probe's failure is answered by the existing storage-failure handling",
        )
        assertEquals(listOf("accepted", "findCard", "error:storage_failure"), log)
        assertEquals(emptyList<ProviderRequest>(), provider.requests, "a dead database is not papered over with a model call")
    }

    /** One ineligible reviewed-only state: [what] names it, [arrange] puts the double's storage in it. */
    private class ReviewedOnlyCase(val what: String, val arrange: (RecordingStore, LookupKey) -> Unit)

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
            .withBean(LookupProperties::class.java, { LookupProperties() })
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

    private fun RecordingSink.completedEvent(): LookupComplete =
        events.filterIsInstance<LookupEvent.Complete>().single().complete

    /**
     * One store exchange failing with the checked JSON decode failure: [exchange]
     * is the call the service makes, [where] says where it stood when it made it,
     * and [prepare] puts the double's state where the JDBC store would have had a
     * stored document to read at that moment.
     */
    private class JsonDecodeFailureCase(
        val exchange: StoreExchange,
        val where: String,
        val prepare: (RecordingStore) -> Unit,
    )

    private companion object {
        val FIXTURE_INSTANT: Instant = Instant.parse("2026-12-11T10:00:00Z")
        val FIXED_CLOCK: Clock = Clock.fixed(FIXTURE_INSTANT, ZoneOffset.UTC)
        val DOUBLE_PROVENANCE = GeneratedProvenance("fake", "fake-deterministic", "poc-1")
        const val nanoStartNanos = 0L

        /** A generation that spends most of §6's budget, and the clock readings it ends on. */
        val GENERATION_SPENT: Duration = Duration.ofSeconds(4).plusMillis(200)
        val AFTER_GENERATION_AT: Instant = FIXTURE_INSTANT.plus(GENERATION_SPENT)
        val AFTER_STORED_RECORD_AT: Instant = FIXTURE_INSTANT.plusSeconds(9)

        /** A monotonic reading close enough to the ceiling that adding six seconds to it wraps. */
        const val NEAR_MONOTONIC_CEILING_NANOS: Long = Long.MAX_VALUE - 1_000
    }
}

/** The §4 recording token the two sink doubles log for one event. */
private fun eventToken(event: LookupEvent): String = when (event) {
    is LookupEvent.Accepted -> "accepted"
    is LookupEvent.Preview -> "preview"
    is LookupEvent.Complete -> "complete"
    is LookupEvent.Error -> "error:${event.error.code.wireValue}"
}

/** The three [CardStore] exchanges [LookupService] calls, named so a test can fail exactly one. */
private enum class StoreExchange { FIND, RECORD, INSERT }

/** A stored content document missing the fields a card cannot be read without (§3). */
private const val UNDECODABLE_STORED_CONTENT = """
    {"source":{"phrase":"делать из мухи слона","language":"ru"},"meaning":"to make a fuss over nothing"}
"""

/**
 * The failure [JdbcCardStore]'s row mapper raises while decoding a stored card:
 * [DomainJson]'s refusals are [JsonMappingException]s, which are checked
 * [IOException]s. Decoding a real document rather than constructing an exception
 * keeps the injected failure honest about the shape the service has to be ready
 * for — checked, therefore invisible to a caller that only catches
 * `RuntimeException` — and a document that decoded after all is a failure of the
 * double, said out loud.
 */
private fun checkedStoredDecodeFailure(): JsonMappingException =
    try {
        DomainJson.mapper.readValue(UNDECODABLE_STORED_CONTENT.trimIndent(), CardContent::class.java)
        error("the unreadable stored document decoded, so it injects no failure")
    } catch (e: JsonMappingException) {
        e
    }
