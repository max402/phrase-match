package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.TargetLanguage
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/**
 * The bounded wait between a fake's preview and its final content — the
 * simulated generation gap that makes event ordering observable (§4's
 * preview-before-complete). Replaceable so tests run without sleeping: an
 * implementation returns `true` when the full [gapNanos] elapsed inside
 * [deadlineNanos], and `false` when the deadline passed or the wait was
 * interrupted first.
 */
fun interface GapWaiter {
    fun awaitGap(gapNanos: Long, deadlineNanos: Long): Boolean
}

/**
 * The deterministic, network-free fake (§2, §5 step 3), registered by default
 * so the app serves misses without a model, key, or database. It knows
 * exactly one phrase: the canonical key of the classpath fixture
 * `contract/fixtures/fake/make-mountain.json`, which it loads once, validates
 * as generated content, and then replays — a preview built from its first
 * German variant, a short deterministic gap, and the fixture card with
 * generated provenance. Every other miss is [ProviderFailure.UnsupportedPhrase]
 * with nothing fabricated: the fake's verdict on unknown input is the same
 * non-retryable "cannot help" the contract defines, not an invented card.
 *
 * The work honors [ProviderRequest.deadlineNanos] and interruption through
 * [GapWaiter]: whichever ends the gap first yields [ProviderFailure.Timeout],
 * never a late final payload presented as success. The deadline and the
 * interrupt flag are also checked before the preview callback and again
 * before the final result is presented, so a cancelled call never even
 * starts its callback and never returns a late success. The gap length and
 * the waiter are constructor-injected for tests, as is the monotonic clock
 * the deadline checks read; the no-arg constructor Spring uses pairs the
 * default gap with the real sleeping waiter and the real clock.
 */
@Component
class FixtureLookupProvider : LookupProvider {

    constructor() : this(DEFAULT_GAP_NANOS, ThreadGapWaiter)

    internal constructor(gapNanos: Long, gapWaiter: GapWaiter, nanoTime: () -> Long = System::nanoTime) {
        require(gapNanos in 1..MAX_GAP_NANOS) { "gap must be 1-$MAX_GAP_NANOS ns, got $gapNanos" }
        this.gapNanos = gapNanos
        this.gapWaiter = gapWaiter
        this.nanoTime = nanoTime
    }

    private val gapNanos: Long
    private val gapWaiter: GapWaiter
    private val nanoTime: () -> Long

    override fun generate(request: ProviderRequest, onPreview: PreviewSink): ProviderResult {
        val fixture = fixture
        if (request.key != fixture.key) {
            return ProviderResult.Failed(ProviderFailure.UnsupportedPhrase)
        }
        // Cancellation is checked before the preview callback as well: a sink
        // that sends SSE must not start after the deadline expired or the
        // caller was interrupted, or it would delay the timeout. The interrupt
        // flag is read, never consumed, so it survives into the failure path.
        if (endedByCancellation(request.deadlineNanos)) {
            return ProviderResult.Failed(ProviderFailure.Timeout)
        }
        onPreview.onPreview(fixture.preview)
        // The same check again after the bounded wait: a waiter may complete
        // just as the deadline passes or an interrupt arrives, and a late
        // success must never be presented as Generated.
        if (endedByCancellation(request.deadlineNanos) || !gapWaiter.awaitGap(gapNanos, request.deadlineNanos)) {
            return ProviderResult.Failed(ProviderFailure.Timeout)
        }
        if (endedByCancellation(request.deadlineNanos)) {
            return ProviderResult.Failed(ProviderFailure.Timeout)
        }
        return ProviderResult.Generated(fixture.content, PROVENANCE)
    }

    /**
     * True once [deadlineNanos] has passed or the caller's interrupt flag is
     * set. Passed-ness is decided by subtraction, like every other budget
     * comparison in the lookup stack (the architect notes on T-007 and
     * T-008): a deadline set near `Long.MAX_VALUE` wraps to the negative
     * half of the scale, and an absolute comparison would read the still
     * large positive clock as "past" it. A difference says the truth across
     * the wrap, so this adapter and [app.phrasematch.lookup.LookupService]
     * agree on when the deadline has arrived.
     */
    private fun endedByCancellation(deadlineNanos: Long): Boolean =
        nanoTime() - deadlineNanos >= 0L || Thread.currentThread().isInterrupted

    /** One loaded fixture: its canonical key, its validated content, its preview. */
    private class Fixture(val key: LookupKey, val content: CardContent, val preview: LookupPreview)

    companion object {
        /** The only classpath document this adapter reads (§T-006 scope). */
        const val FIXTURE_RESOURCE: String = "contract/fixtures/fake/make-mountain.json"

        /** The deterministic gap of the default-registered fake (§6 budgets). */
        internal val DEFAULT_GAP_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(150)

        /** The ceiling a gap may not exceed even with a replaceable waiter. */
        private val MAX_GAP_NANOS: Long = TimeUnit.SECONDS.toNanos(6)

        /**
         * Provenance of every card this adapter generates, matching the wire
         * fixture `contract/fixtures/wire/generated.sse`: provider `fake`,
         * model `fake-deterministic`, prompt version `poc-1`.
         */
        private val PROVENANCE = GeneratedProvenance(
            provider = "fake",
            model = "fake-deterministic",
            promptVersion = "poc-1",
        )

        private val fixture: Fixture by lazy { load() }

        private fun load(): Fixture {
            val text = checkNotNull(FixtureLookupProvider::class.java.classLoader.getResourceAsStream(FIXTURE_RESOURCE)) {
                "missing classpath resource $FIXTURE_RESOURCE — backend/build.gradle.kts packages contract/ from the repository root"
            }.use { it.readBytes().toString(Charsets.UTF_8) }
            val content = DomainJson.mapper.readValue(text, CardContent::class.java)
            val key = LookupKey.of(content.source.language, content.source.phrase)
            val violations = CardContentValidator.validateGeneratedContent(content, key)
            check(violations.isEmpty()) { "$FIXTURE_RESOURCE is not valid generated content: $violations" }
            val german = content.targets.firstOrNull { it.language == TargetLanguage.DE }
            val variant = checkNotNull(german?.variants?.firstOrNull()) {
                "$FIXTURE_RESOURCE must carry a German target with at least one ranked variant"
            }
            return Fixture(
                key = key,
                content = content,
                preview = LookupPreview(meaning = content.meaning, language = TargetLanguage.DE, variant = variant),
            )
        }
    }
}

/**
 * The default [GapWaiter]: sleeps the gap in bounded slices so the deadline
 * caps every sleep and both expiry and completion are rechecked between them.
 * Interruption ends the wait immediately — the consumed interrupt flag is
 * restored, never swallowed, so the caller's cancellation stays visible.
 */
internal object ThreadGapWaiter : GapWaiter {
    private const val MAX_SLICE_NANOS = 5_000_000L

    override fun awaitGap(gapNanos: Long, deadlineNanos: Long): Boolean {
        val gapEnd = System.nanoTime() + gapNanos
        while (true) {
            val now = System.nanoTime()
            val deadlineRemaining = deadlineNanos - now
            if (deadlineRemaining <= 0) return false
            val gapRemaining = gapEnd - now
            if (gapRemaining <= 0) return true
            val slice = minOf(gapRemaining, deadlineRemaining, MAX_SLICE_NANOS)
            try {
                Thread.sleep(slice / 1_000_000L, (slice % 1_000_000L).toInt())
            } catch (@Suppress("SwallowedException") e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }
}