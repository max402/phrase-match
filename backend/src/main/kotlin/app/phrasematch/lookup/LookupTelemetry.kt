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

    companion object {
        internal const val METRIC_NAME: String = "phrasematch.lookup"
        internal const val TAG_OUTCOME: String = "outcome"
        internal const val TAG_CODE: String = "code"
        internal const val CODE_NONE: String = "none"
        internal const val OUTCOME_STORED: String = "stored"
        internal const val OUTCOME_GENERATED: String = "generated"
        internal const val OUTCOME_REJECTED: String = "rejected"
        internal const val OUTCOME_INTERRUPTED: String = "interrupted"

        /**
         * Telemetry that records and discards: the stand-in for a context that
         * wires [LookupService] without a [MeterRegistry] bean, where lookup
         * behaviour must not depend on the metrics infrastructure being up.
         */
        internal fun disabled(): LookupTelemetry = LookupTelemetry(null)
    }
}