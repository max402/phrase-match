package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.domain.Variant
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * T-006's pinned suite for the deterministic fake. Everything here runs
 * without network, API key, or database: the only I/O is the packaged
 * classpath fixture `contract/fixtures/fake/make-mountain.json`, read
 * independently by the test so the provider's output is compared against the
 * contract document itself, not against the provider's own parsing.
 *
 * The bounded wait is replaced with a recording [GapWaiter] wherever timing
 * must be observable without sleeping; the real [ThreadGapWaiter] is exercised
 * only against deadlines that are already near or past, so those tests finish
 * in milliseconds too.
 */
class FixtureLookupProviderTest {

    private val mapper = DomainJson.mapper

    // ── fixture access, independent of the provider ────────────────────────

    private val fixtureDocument: JsonNode
        get() = DomainJson.readDocument(fixtureText())

    private fun fixtureText(): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(FixtureLookupProvider.FIXTURE_RESOURCE)) {
            "${FixtureLookupProvider.FIXTURE_RESOURCE} is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun fixtureContent(): CardContent = mapper.convertValue(fixtureDocument, CardContent::class.java)

    /** The canonical key of the fixture phrase, derived here as the store would. */
    private val fixtureKey: LookupKey
        get() = LookupKey.of(SourceLanguage.RU, fixtureDocument.get("source").get("phrase").asText())

    private fun request(phrase: String = fixtureDocument.get("source").get("phrase").asText()): ProviderRequest =
        ProviderRequest.of(fixtureKeyOf(phrase), listOf(TargetLanguage.DE, TargetLanguage.EN), Duration.ofSeconds(5))

    private fun fixtureKeyOf(phrase: String): LookupKey = LookupKey.of(SourceLanguage.RU, phrase)

    // ── recording doubles ───────────────────────────────────────────────────

    /**
     * Records what the adapter did and when: preview emissions and gap waits
     * append to one shared log, so "exactly one preview before the final
     * content, across a deterministic gap" is an assertion on order, not on
     * wall-clock timing.
     */
    private class RecordingWaiter(val log: MutableList<String> = mutableListOf()) : GapWaiter {
        val calls = mutableListOf<Long>()
        var lastDeadlineNanos: Long = 0
        var complete = true
        override fun awaitGap(gapNanos: Long, deadlineNanos: Long): Boolean {
            log += "wait"
            calls += gapNanos
            lastDeadlineNanos = deadlineNanos
            return complete
        }
    }

    private class RecordingSink(private val log: MutableList<String>) : PreviewSink {
        val previews = mutableListOf<LookupPreview>()
        override fun onPreview(preview: LookupPreview) {
            previews += preview
            log += "preview"
        }
    }

    // ── acceptance: known miss ──────────────────────────────────────────────

    @Test
    fun `known miss emits exactly one preview before deterministic final content`() {
        val log = mutableListOf<String>()
        val waiter = RecordingWaiter(log)
        val provider = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(120), waiter)
        val sink = RecordingSink(log)
        val request = request()

        val result = provider.generate(request, sink)

        // One preview, then the gap, then the final content — in that order.
        // The shared log makes the ordering itself the assertion: preview
        // before wait, each exactly once.
        assertEquals(listOf("preview", "wait"), log, "the preview must be emitted exactly once, before the bounded wait")
        assertEquals(listOf(TimeUnit.MILLISECONDS.toNanos(120)), waiter.calls, "the bounded gap must run exactly once at the configured length")
        assertEquals(request.deadlineNanos, waiter.lastDeadlineNanos, "the adapter must honor the request's monotonic deadline")

        val generated = result as ProviderResult.Generated

        // The preview is the fixture's meaning and its first ranked German variant.
        val preview = sink.previews.single()
        val expectedVariant = mapper.convertValue(
            fixtureDocument.path("targets").get(0).path("variants").get(0),
            Variant::class.java,
        )
        assertEquals(fixtureContent().meaning, preview.meaning)
        assertEquals(TargetLanguage.DE, preview.language)
        assertEquals(expectedVariant, preview.variant)
        assertTrue(preview.meaning.isNotBlank() && preview.variant.example.isNotBlank(), "a preview must be useful, not a placeholder")

        // The final content re-encodes to the fixture document itself.
        assertEquals(fixtureDocument, mapper.valueToTree(generated.content))
        assertEquals(emptyList<String>(), CardContentValidator.validateGeneratedContent(generated.content, request.key))

        // Provenance identifies the fake, its fixture model, and the prompt version.
        assertEquals("fake", generated.provenance.provider)
        assertEquals("fake-deterministic", generated.provenance.model)
        assertEquals("poc-1", generated.provenance.promptVersion)
    }

    @Test
    fun `known miss matches the canonical key, so normalization variants are served`() {
        val phrase = fixtureDocument.get("source").get("phrase").asText()
        // Case, padding, and a no-break space (U+00A0, Unicode White_Space)
        // all collapse to the same canonical key (§3 normalization), and the
        // fake keys on that.
        for (variant in listOf(phrase.uppercase(), "  $phrase  ", phrase.replace(' ', '\u00A0'))) {
            val waiter = RecordingWaiter()
            val provider = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(1), waiter)
            val result = provider.generate(request(variant)) { }
            assertTrue(result is ProviderResult.Generated, "'$variant' must resolve to the fixture card")
        }
    }

    @Test
    fun `repeated runs are deterministic`() {
        val waiter = RecordingWaiter()
        val provider = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(1), waiter)
        val first = provider.generate(request()) { } as ProviderResult.Generated
        val second = provider.generate(request()) { } as ProviderResult.Generated
        assertEquals(first.content, second.content)
        assertEquals(first.provenance, second.provenance)
    }

    // ── acceptance: unknown miss ────────────────────────────────────────────

    @Test
    fun `unknown miss fails unsupported with nothing fabricated`() {
        val waiter = RecordingWaiter()
        val provider = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(1), waiter)
        val sink = RecordingSink(mutableListOf())

        // The seed phrases are not the fake's fixture: it knows exactly one
        // document, and every other miss is the contract's non-retryable
        // "cannot help" verdict — not an invented card.
        val result = provider.generate(request("закручивание гаек"), sink)

        assertEquals(
            ProviderResult.Failed(ProviderFailure.UnsupportedPhrase),
            result,
            "an unknown miss must be typed unsupported, with no output",
        )
        val failure = (result as ProviderResult.Failed).failure
        assertEquals(LookupStreamErrorCode.UNSUPPORTED_PHRASE, failure.streamCode)
        assertFalse(failure.streamCode.retryable, "unsupported_phrase is non-retryable (§4)")
        assertEquals(emptyList<LookupPreview>(), sink.previews, "no preview may precede a failure")
        assertEquals(emptyList<Long>(), waiter.calls, "an unknown miss must not even reach the bounded gap")
    }

    // ── acceptance: deadline and interruption bound the wait ────────────────

    @Test
    fun `deadline ends the bounded wait with a retryable timeout`() {
        val provider = FixtureLookupProvider(TimeUnit.SECONDS.toNanos(6), ThreadGapWaiter)
        val start = System.nanoTime()
        val result = provider.generate(
            ProviderRequest(fixtureKeyOf("делать из мухи слона"), listOf(TargetLanguage.DE, TargetLanguage.EN), start + TimeUnit.MILLISECONDS.toNanos(80)),
        ) { }
        val elapsedNanos = System.nanoTime() - start

        assertEquals(
            ProviderResult.Failed(ProviderFailure.Timeout),
            result,
            "a deadline inside the gap must end the wait as a timeout, not a success",
        )
        assertEquals(LookupStreamErrorCode.PROVIDER_TIMEOUT, (result as ProviderResult.Failed).failure.streamCode)
        assertTrue((result as ProviderResult.Failed).failure.streamCode.retryable, "provider_timeout is retryable (§4)")
        assertTrue(elapsedNanos < TimeUnit.SECONDS.toNanos(3), "the bounded wait must end at the deadline, took ${elapsedNanos / 1_000_000} ms")
    }

    @Test
    fun `an already expired deadline fails immediately without invoking the preview callback`() {
        val provider = FixtureLookupProvider(TimeUnit.SECONDS.toNanos(6), ThreadGapWaiter)
        val sink = RecordingSink(mutableListOf())
        val expired = ProviderRequest(fixtureKeyOf("делать из мухи слона"), listOf(TargetLanguage.DE, TargetLanguage.EN), System.nanoTime() - 1)

        val result = provider.generate(expired, sink)

        assertEquals(ProviderResult.Failed(ProviderFailure.Timeout), result, "an expired deadline must end as a timeout, not a success")
        assertEquals(emptyList<LookupPreview>(), sink.previews, "a callback that sends SSE must not start after the deadline expired")
    }

    @Test
    fun `interruption ends the bounded wait and the flag is not swallowed`() {
        val provider = FixtureLookupProvider(TimeUnit.SECONDS.toNanos(6), ThreadGapWaiter)
        val sink = RecordingSink(mutableListOf())
        Thread.currentThread().interrupt()
        try {
            val result = provider.generate(request(), sink)
            assertEquals(ProviderResult.Failed(ProviderFailure.Timeout), result, "an interrupted wait must end as a timeout")
            assertEquals(emptyList<LookupPreview>(), sink.previews, "a callback that sends SSE must not start after the caller was interrupted")
            assertTrue(Thread.interrupted(), "the interrupt flag must survive the cancelled call, not be swallowed")
        } finally {
            Thread.interrupted() // leave the test thread clean either way
        }
    }

    @Test
    fun `a gap that does not complete is never presented as success`() {
        val waiter = RecordingWaiter().apply { complete = false }
        val provider = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(120), waiter)
        val result = provider.generate(request()) { }
        assertNotEquals(true, result is ProviderResult.Generated)
        assertEquals(ProviderResult.Failed(ProviderFailure.Timeout), result)
    }

    /**
     * The architect note on T-008 pins: deadline comparisons go by
     * subtraction so this adapter and the lookup service agree across a
     * `System.nanoTime` wrap. A deadline computed near `Long.MAX_VALUE`
     * arrives in the negative half of the scale, and an absolute clock
     * comparison would read the still-large positive clock as past it long
     * before the budget runs out. The injected clock starts just under
     * `Long.MAX_VALUE`; one run stays below it (the deadline is *ahead*,
     * across the wrap — time is left), and one run has the gap land exactly
     * on the wrapped deadline (the budget is spent — a timeout).
     */
    @Test
    fun `the provider deadline survives nanoTime wraparound`() {
        val wrappedDeadline = Long.MIN_VALUE + 5
        val clockBeforeWrap = Long.MAX_VALUE - 5
        val log = mutableListOf<String>()

        val beforeWrap = AtomicLong(clockBeforeWrap)
        val waiting = RecordingWaiter(log)
        val earlySink = RecordingSink(log)
        val early = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(120), waiting) { beforeWrap.get() }
            .generate(
                ProviderRequest(fixtureKey, listOf(TargetLanguage.DE, TargetLanguage.EN), wrappedDeadline),
                earlySink,
            )
        assertEquals(
            true,
            early is ProviderResult.Generated,
            "a clock near Long.MAX_VALUE against a deadline that wrapped to Long.MIN_VALUE + 5 has 10 ns left, not a passed deadline",
        )
        assertEquals(1, earlySink.previews.size, "the successful run emitted exactly one preview")

        val wrapping = AtomicLong(clockBeforeWrap)
        val gapLandingOnTheDeadline = GapWaiter { _, deadlineNanos ->
            log += "wait"
            wrapping.set(deadlineNanos)
            true
        }
        val wrappedSink = RecordingSink(log)
        val wrapped = FixtureLookupProvider(TimeUnit.MILLISECONDS.toNanos(120), gapLandingOnTheDeadline) { wrapping.get() }
            .generate(
                ProviderRequest(fixtureKey, listOf(TargetLanguage.DE, TargetLanguage.EN), wrappedDeadline),
                wrappedSink,
            )
        assertEquals(
            ProviderResult.Failed(ProviderFailure.Timeout),
            wrapped,
            "a clock that reaches the wrapped deadline inside the gap ends as a timeout, never a late success",
        )
        assertEquals(1, wrappedSink.previews.size, "the timed-out run emitted exactly one preview too")
        assertEquals(listOf("preview", "wait", "preview", "wait"), log, "each run previewed exactly once, before its gap")
    }

    // ── acceptance: registered by default, no infrastructure ────────────────

    @Test
    fun `the fixture fake is the default LookupProvider and serves the known miss`() {
        ApplicationContextRunner()
            .withUserConfiguration(FixtureLookupProvider::class.java)
            .run { context: ApplicationContext ->
                val providers = context.getBeansOfType(LookupProvider::class.java)
                assertEquals(1, providers.size, "the fixture fake must be registered as the single default LookupProvider")
                val provider = providers.values.single()

                // The registered bean runs its real default gap (150 ms) against
                // a real monotonic deadline — still no network, key, or database.
                val result = provider.generate(request()) { }
                val generated = result as ProviderResult.Generated
                assertEquals(fixtureDocument, mapper.valueToTree(generated.content))
                assertEquals("fake", generated.provenance.provider)
            }
    }
}