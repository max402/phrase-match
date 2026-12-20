package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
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
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * GH-149's registry suite for the lookup outcome measurement: real
 * [LookupService] runs against a [SimpleMeterRegistry], so the asserted
 * samples are the ones a stored hit, a generated hit, a provider timeout, and
 * an interruption actually produce — not a hand-built [LookupResult]. Every
 * assertion is on the exact label keys and values of the recorded series:
 * the timer is `phrasematch.lookup`, its tags are exactly `outcome` and
 * `code`, `outcome` is one of the four [LookupResult] cases, and `code` is
 * either the typed stream error's wire value or the fixed `none`.
 *
 * The bounded-label acceptance runs against a lookup whose submitted phrase
 * and card ID are known distinctive strings: no tag value anywhere in the
 * registry may carry either, which is what keeps the series count bounded by
 * the code rather than by what clients submit.
 */
class LookupTelemetryTest {

    // ── fixtures ────────────────────────────────────────────────────────────

    private val mapper = DomainJson.mapper

    private val fixtureContent: CardContent by lazy {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream(FixtureLookupProvider.FIXTURE_RESOURCE)) {
            "${FixtureLookupProvider.FIXTURE_RESOURCE} is not on the test classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        mapper.convertValue(DomainJson.readDocument(text), CardContent::class.java)
    }

    private val fixedInstant: Instant = Instant.parse("2026-12-20T09:00:00Z")

    private val doubleProvenance = GeneratedProvenance("fake", "fake-deterministic", "poc-1")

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

    /** The service under measurement: a fixed wall clock, a fixed monotonic clock, real telemetry. */
    private fun service(
        registry: SimpleMeterRegistry,
        store: CardStore,
        provider: LookupProvider,
    ): LookupService = LookupService(
        store,
        provider,
        Duration.ofSeconds(6),
        Clock.fixed(fixedInstant, ZoneOffset.UTC),
        { 0L },
        LookupMode.POC,
        LookupTelemetry(registry),
    )

    // ── recording doubles ───────────────────────────────────────────────────

    /** An in-memory [CardStore] with the semantics these tests need and no more. */
    private class FakeStore : CardStore {
        val cards = HashMap<LookupKey, Card>()

        fun seed(key: LookupKey, card: Card) {
            cards[key] = card
        }

        override fun findCard(key: LookupKey): Card? = cards[key]

        override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
            cards[key]

        override fun insertGeneratedCard(submission: GeneratedCard): Card =
            cards.getOrPut(submission.key) {
                Card(
                    id = UUID.randomUUID(),
                    revision = 1,
                    updatedAt = submission.lookedUpAt,
                    provenance = submission.provenance,
                    content = submission.content,
                )
            }
    }

    /** A provider that answers exactly its script. */
    private class ScriptedProvider(
        private val script: (ProviderRequest, PreviewSink) -> ProviderResult,
    ) : LookupProvider {
        override fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult =
            script(request, onPreview)
    }

    /** A sink that records what it receives and can break on the first event. */
    private class CollectingSink(private val failOnAccepted: Boolean = false) : LookupEventSink {
        val events = mutableListOf<LookupEvent>()

        override fun emit(event: LookupEvent) {
            if (failOnAccepted && event is LookupEvent.Accepted) throw IOException("client disconnected")
            events += event
        }
    }

    // ── AC1: the stored hit ─────────────────────────────────────────────────

    @Test
    fun `a stored-hit invocation increments the stored timer exactly once`() {
        val registry = SimpleMeterRegistry()
        val store = FakeStore()
        val seeded = Card(
            id = UUID.fromString("3f1a9c2e-0000-4000-8000-000000000149"),
            revision = 1,
            updatedAt = fixedInstant,
            provenance = SeedProvenance,
            content = fixtureContent,
        )
        store.seed(LookupKey.of(SourceLanguage.RU, "закручивание гаек"), seeded)
        val provider = ScriptedProvider { _, _ ->
            error("a stored hit must not reach the provider")
        }
        val subject = service(registry, store, provider)

        val result = subject.lookup(validRequest("  Закручивание гаек  "), CollectingSink())

        assertTrue(result is LookupResult.StoredHit, "the seeded card answers the lookup: $result")
        val timer = singleTimer(registry)
        assertEquals(setOf(Tag.of("outcome", "stored"), Tag.of("code", "none")), timer.id.tags.toSet())
        assertEquals(1L, timer.count(), "one invocation, one duration sample")
    }

    // ── the generated hit ───────────────────────────────────────────────────

    @Test
    fun `a generated hit increments the generated timer exactly once`() {
        val registry = SimpleMeterRegistry()
        val store = FakeStore()
        val provider = ScriptedProvider { request, _ ->
            ProviderResult.Generated(generatedContentFor(request.key), doubleProvenance)
        }
        val subject = service(registry, store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), CollectingSink())

        assertTrue(result is LookupResult.GeneratedHit, "the cold generation commits: $result")
        val timer = singleTimer(registry)
        assertEquals(setOf(Tag.of("outcome", "generated"), Tag.of("code", "none")), timer.id.tags.toSet())
        assertEquals(1L, timer.count(), "one invocation, one duration sample")
    }

    // ── AC2: the provider timeout ───────────────────────────────────────────

    @Test
    fun `a provider timeout increments only the rejected timer tagged provider_timeout`() {
        val registry = SimpleMeterRegistry()
        val store = FakeStore()
        val provider = ScriptedProvider { _, _ ->
            ProviderResult.Failed(ProviderFailure.Timeout)
        }
        val subject = service(registry, store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), CollectingSink())

        assertEquals(
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true),
            result,
            "the typed provider timeout is answered as a §4 rejection",
        )
        val timer = singleTimer(registry)
        assertEquals(setOf(Tag.of("outcome", "rejected"), Tag.of("code", "provider_timeout")), timer.id.tags.toSet())
        assertEquals(1L, timer.count(), "one invocation, one duration sample")
        assertNull(
            registry.find(LookupTelemetry.METRIC_NAME).tag("outcome", "stored").timer(),
            "the timeout must not touch the stored timer",
        )
        assertNull(
            registry.find(LookupTelemetry.METRIC_NAME).tag("outcome", "generated").timer(),
            "the timeout must not touch the generated timer",
        )
    }

    // ── the interruption ────────────────────────────────────────────────────

    @Test
    fun `an interrupted lookup increments the interrupted timer exactly once`() {
        val registry = SimpleMeterRegistry()
        val store = FakeStore()
        val provider = ScriptedProvider { _, _ ->
            error("an interrupted lookup never reaches the provider")
        }
        val subject = service(registry, store, provider)

        val result = subject.lookup(validRequest("делать из мухи слона"), CollectingSink(failOnAccepted = true))

        assertEquals(LookupResult.Interrupted, result, "the sink that broke on `accepted` ends the lookup")
        val timer = singleTimer(registry)
        assertEquals(setOf(Tag.of("outcome", "interrupted"), Tag.of("code", "none")), timer.id.tags.toSet())
        assertEquals(1L, timer.count(), "one invocation, one duration sample")
    }

    // ── AC3: the exact two-tag set, and no phrase or ID as a tag value ──────

    @Test
    fun `the recorded tags are exactly outcome and code, carrying neither the submitted phrase nor an ID`() {
        val registry = SimpleMeterRegistry()
        val store = FakeStore()
        val cardId = UUID.fromString("9b2f6d41-0000-4000-8000-000000000149")
        val seeded = Card(
            id = cardId,
            revision = 1,
            updatedAt = fixedInstant,
            provenance = SeedProvenance,
            content = fixtureContent,
        )
        store.seed(LookupKey.of(SourceLanguage.RU, "закручивание гаек"), seeded)
        val subject = service(registry, store, ScriptedProvider { _, _ -> error("never called") })

        val submitted = "  Закручивание гаек  "
        val result = subject.lookup(validRequest(submitted), CollectingSink())
        assertTrue(result is LookupResult.StoredHit, "the seeded card answers: $result")

        val timer = singleTimer(registry)
        val tags = timer.id.tags
        assertEquals(2, tags.size, "the timer carries exactly two tags, got $tags")
        assertEquals(setOf("outcome", "code"), tags.map { it.key }.toSet(), "the tag keys are outcome and code")
        assertEquals(
            setOf("stored", "none"),
            tags.associate { it.key to it.value }.values.toSet(),
            "the tag values are the result's outcome and the no-error code",
        )

        // No request-derived value leaks into any tag anywhere in the registry:
        // not the submitted phrase in either spelling, not the card's ID, not
        // the normalized key phrase it derives from.
        val allTagValues = registry.meters.flatMap { meter -> meter.id.tags.map { it.value } }
        for (value in allTagValues) {
            assertNull(phraseOrNull(value, submitted), "the tag value '$value' carries the submitted phrase")
            assertNull(phraseOrNull(value, "закручивание гаек"), "the tag value '$value' carries the key phrase")
            assertNull(phraseOrNull(value, cardId.toString()), "the tag value '$value' carries the card ID")
        }
        assertTrue(allTagValues.isNotEmpty(), "the lookup recorded tags to check")
    }

    /** The tag value when it carries [needle], for a failure message that names the offender. */
    private fun phraseOrNull(value: String, needle: String): String? =
        if (value.contains(needle, ignoreCase = true)) value else null

    // ── the bounded label set, recorded directly ────────────────────────────

    @Test
    fun `recordOutcome maps every result case to exactly one bounded label pair and records the duration`() {
        val registry = SimpleMeterRegistry()
        val telemetry = LookupTelemetry(registry)
        val card = Card(
            id = UUID.fromString("0a4c8e62-0000-4000-8000-000000000149"),
            revision = 1,
            updatedAt = fixedInstant,
            provenance = SeedProvenance,
            content = fixtureContent,
        )
        val samples = listOf(
            LookupResult.StoredHit(card, true) to ("stored" to "none"),
            LookupResult.GeneratedHit(card, true) to ("generated" to "none"),
            LookupResult.Rejected(LookupStreamErrorCode.PROVIDER_TIMEOUT, true) to ("rejected" to "provider_timeout"),
            LookupResult.Interrupted to ("interrupted" to "none"),
        )
        val elapsed = Duration.ofMillis(250)
        for ((result, _) in samples) {
            telemetry.recordOutcome(result, elapsed)
        }

        assertEquals(4, registry.meters.count(), "one invocation each, four outcomes, four series")
        for ((result, expected) in samples) {
            val timer = registry
                .find(LookupTelemetry.METRIC_NAME)
                .tag(LookupTelemetry.TAG_OUTCOME, expected.first)
                .tag(LookupTelemetry.TAG_CODE, expected.second)
                .timer()
            val recorded = checkNotNull(timer) { "no timer recorded for $result at $expected" }
            assertEquals(1L, recorded.count(), "$result recorded exactly one sample")
            assertEquals(250.0, recorded.totalTime(TimeUnit.MILLISECONDS), 1e-9, "$result's sample carries its duration")
        }
    }

    @Test
    fun `every stream error code is a code label value and nothing else is`() {
        val registry = SimpleMeterRegistry()
        val telemetry = LookupTelemetry(registry)

        // One non-rejection sample, so `none` is present among the code values.
        telemetry.recordOutcome(LookupResult.Interrupted, Duration.ofMillis(1))
        for (code in LookupStreamErrorCode.entries) {
            telemetry.recordOutcome(LookupResult.Rejected(code, true), Duration.ofMillis(1))
        }

        val outcomeValues = registry.meters.map { it.id.getTag(LookupTelemetry.TAG_OUTCOME) }.toSet()
        assertEquals(
            setOf(LookupTelemetry.OUTCOME_REJECTED, LookupTelemetry.OUTCOME_INTERRUPTED),
            outcomeValues,
            "only the outcomes these results produce appear",
        )

        val codeValues = registry.meters.map { it.id.getTag(LookupTelemetry.TAG_CODE) }.toSet()
        assertEquals(
            setOf(LookupTelemetry.CODE_NONE) + LookupStreamErrorCode.entries.map { it.wireValue },
            codeValues,
            "the code label carries `none` and exactly the §4 wire values — a closed set",
        )
    }

    // ── plumbing ────────────────────────────────────────────────────────────

    /** The one timer in the registry, asserted to be the proposed metric. */
    private fun singleTimer(registry: SimpleMeterRegistry): Timer {
        val meters = registry.meters.toList()
        assertEquals(1, meters.size, "the lookup must record exactly one series, got $meters")
        val meter = meters.single()
        val timer = meter as? Timer
            ?: error("the recorded series must be a timer, got ${meter.id}")
        assertEquals(LookupTelemetry.METRIC_NAME, timer.id.name)
        assertEquals(Meter.Type.TIMER, timer.id.type)
        return timer
    }
}
