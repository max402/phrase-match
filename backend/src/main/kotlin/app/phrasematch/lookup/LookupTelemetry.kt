package app.phrasematch.lookup

import io.micrometer.core.instrument.MeterRegistry
import java.time.Duration

/**
 * GH-149: the in-process measurement of one [LookupService.lookup] call's
 * returned [LookupResult] — one duration sample per returned result, on the
 * proposed Micrometer timer `phrasematch.lookup` with two bounded labels:
 *
 * - `outcome` — which of the four [LookupResult] cases the lookup returned:
 *   `stored`, `generated`, `rejected`, or `interrupted`. This is the §6
 *   distinction between the stored and generated cohorts, counted per outcome.
 * - `code` — the typed §4 stream error code's wire value when the result is a
 *   [LookupResult.Rejected], and the fixed string `none` for every other case.
 *
 * Both label value sets are closed: `outcome` has exactly the four cases of
 * [LookupResult], and `code` has exactly `none` plus the wire values of
 * [app.phrasematch.domain.LookupStreamErrorCode]. Nothing derived from one
 * request reaches a tag — not the submitted phrase, not the lookup key, not a
 * card or request ID — so the registry's series count stays bounded by the
 * code, whatever clients submit.
 *
 * GH-166 extends the same in-process measurement to the durable job path's
 * call boundaries — the job pipeline's outcome ([recordJobOutcome]), the
 * durable queue's commit ([recordQueueOutcome]), the generation provider call
 * ([recordProviderOutcome]), and the quota reservation ([recordQuotaOutcome])
 * — each a timer on the application's registry with the fixed, closed
 * outcome-label vocabulary documented on each method, under the owner's
 * Default A that the metric labels stay the fixed set #149 established.
 *
 * The metrics stay in-process: the approved access setting (#44, answered
 * 2026-12-20) keeps web access on the local Mac until hosting, deployment,
 * remote access, accounts, and sign-in are ready, so no HTTP exporter is
 * wired here — `application.yml` continues to expose only the health
 * endpoint over HTTP, and the registry the service records into is whatever
 * [MeterRegistry] bean the Actuator auto-configuration provides (a context
 * that wires the service without one gets [disabled], so a metrics-less
 * slice records nothing and fails nothing). An HTTP metrics reader requires
 * its own access specification and its own ticket.
 */
internal class LookupTelemetry(private val meterRegistry: MeterRegistry?) {

    /**
     * Record one duration sample for [result], which took [elapsed] to
     * produce. Exactly one timer sample per call, tagged with the closed
     * `outcome`/`code` pair above; a [disabled] telemetry records nothing.
     */
    internal fun recordOutcome(result: LookupResult, elapsed: Duration) {
        val registry = meterRegistry ?: return
        registry.timer(METRIC_NAME, TAG_OUTCOME, outcomeOf(result), TAG_CODE, codeOf(result)).record(elapsed)
    }

    private fun outcomeOf(result: LookupResult): String = when (result) {
        is LookupResult.StoredHit -> OUTCOME_STORED
        is LookupResult.GeneratedHit -> OUTCOME_GENERATED
        is LookupResult.Rejected -> OUTCOME_REJECTED
        LookupResult.Interrupted -> OUTCOME_INTERRUPTED
    }

    /** The typed stream error's wire value for a rejection; the fixed `none` otherwise. */
    private fun codeOf(result: LookupResult): String = when (result) {
        is LookupResult.Rejected -> result.code.wireValue
        else -> CODE_NONE
    }

    /**
     * GH-166: one duration sample per [GenerationPipeline.process] call, on
     * the timer `phrasematch.job`, with the same closed two-tag vocabulary
     * `phrasematch.lookup` uses: `outcome` is the job's verdict —
     * [LookupTelemetry.OUTCOME_STORED], [LookupTelemetry.OUTCOME_GENERATED],
     * [LookupTelemetry.OUTCOME_REJECTED], or
     * [LookupTelemetry.OUTCOME_CLAIM_LOST] — and `code` is the terminal
     * failure's wire value when the job failed, the fixed [CODE_NONE]
     * otherwise. A storage failure that committed nothing is recorded as
     * `outcome` `rejected` with code `storage_failure`.
     */
    internal fun recordJobOutcome(outcome: String, code: String, elapsed: Duration) {
        val registry = meterRegistry ?: return
        registry.timer(JOB_METRIC_NAME, TAG_OUTCOME, outcome, TAG_CODE, code).record(elapsed)
    }

    /**
     * GH-166: one duration sample per [JobResultCommit.commit] call — the
     * durable queue's terminal write — on the timer `phrasematch.queue`, with
     * one closed label: `outcome` is [LookupTelemetry.OUTCOME_COMMITTED] when
     * the commit stored or read a result,
     * [LookupTelemetry.OUTCOME_CLAIM_LOST] when §7's fence refused it, or
     * [LookupTelemetry.OUTCOME_STORAGE_FAILURE] when the database refused the
     * transaction.
     */
    internal fun recordQueueOutcome(outcome: String, elapsed: Duration) {
        val registry = meterRegistry ?: return
        registry.timer(QUEUE_METRIC_NAME, TAG_OUTCOME, outcome).record(elapsed)
    }

    /**
     * GH-166: one duration sample per [app.phrasematch.provider.KnowledgeGenerationProvider.generate]
     * call, on the timer `phrasematch.provider`, with `outcome`
     * [LookupTelemetry.OUTCOME_GENERATED] or [LookupTelemetry.OUTCOME_REJECTED]
     * and `code` the typed failure's wire value for a rejection, the fixed
     * [CODE_NONE] otherwise — the same closed vocabulary `phrasematch.lookup`
     * and `phrasematch.job` use.
     */
    internal fun recordProviderOutcome(outcome: String, code: String, elapsed: Duration) {
        val registry = meterRegistry ?: return
        registry.timer(PROVIDER_METRIC_NAME, TAG_OUTCOME, outcome, TAG_CODE, code).record(elapsed)
    }

    /**
     * GH-166: one duration sample per [GenerationQuota.reserve] call, on the
     * timer `phrasematch.quota`, with one closed label: `outcome` is
     * [LookupTelemetry.OUTCOME_RESERVED], [LookupTelemetry.OUTCOME_EXHAUSTED],
     * or [LookupTelemetry.OUTCOME_STORAGE_FAILURE].
     */
    internal fun recordQuotaOutcome(outcome: String, elapsed: Duration) {
        val registry = meterRegistry ?: return
        registry.timer(QUOTA_METRIC_NAME, TAG_OUTCOME, outcome).record(elapsed)
    }

    companion object {
        internal const val METRIC_NAME: String = "phrasematch.lookup"
        internal const val TAG_OUTCOME: String = "outcome"
        internal const val TAG_CODE: String = "code"
        internal const val CODE_NONE: String = "none"
        internal const val OUTCOME_STORED: String = "stored"
        internal const val OUTCOME_GENERATED: String = "generated"
        internal const val OUTCOME_REJECTED: String = "rejected"
        internal const val OUTCOME_INTERRUPTED: String = "interrupted"

        // GH-166: the fixed outcome labels the job-path boundary measurements
        // add to #149's closed vocabulary — nothing derived from one request
        // reaches a tag, so every series count stays bounded by the code.
        internal const val JOB_METRIC_NAME: String = "phrasematch.job"
        internal const val QUEUE_METRIC_NAME: String = "phrasematch.queue"
        internal const val PROVIDER_METRIC_NAME: String = "phrasematch.provider"
        internal const val QUOTA_METRIC_NAME: String = "phrasematch.quota"
        internal const val OUTCOME_CLAIM_LOST: String = "claim_lost"
        internal const val OUTCOME_COMMITTED: String = "committed"
        internal const val OUTCOME_RESERVED: String = "reserved"
        internal const val OUTCOME_EXHAUSTED: String = "exhausted"
        internal const val OUTCOME_STORAGE_FAILURE: String = "storage_failure"

        /**
         * Telemetry that records and discards: the stand-in for a context that
         * wires [LookupService] without a [MeterRegistry] bean, where lookup
         * behaviour must not depend on the metrics infrastructure being up.
         */
        internal fun disabled(): LookupTelemetry = LookupTelemetry(null)
    }
}