package app.phrasematch.lookup

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * The mode [LookupService] runs lookups in (#34), bound from
 * `phrasematch.lookup.mode` — `application.yml` maps the environment setting
 * `PHRASEMATCH_LOOKUP_MODE` onto it, with `poc` as the default when unset.
 *
 * - [POC] is the default PoC flow: the cache-first lookup of poc-plan §5,
 *   including provider generation on a miss.
 * - [REVIEWED_ONLY] is the web slice's reviewed-only mode: a lookup is
 *   answered from an authored reference card alone (a `SeedProvenance` card at
 *   revision 1), and anything else — a miss, a generated card, a corrected
 *   seed — ends in the coverage error, so the slice can be used with clear
 *   coverage limits.
 */
enum class LookupMode(val configValue: String) {
    POC("poc"),
    REVIEWED_ONLY("reviewed-only"),
    ;

    companion object {
        /**
         * Parses one of the exact configuration values. Any other value is a
         * configuration error, raised where the property is bound so an
         * invalid setting fails application context startup rather than
         * surfacing later as a silent default.
         */
        fun fromConfigValue(value: String): LookupMode =
            entries.firstOrNull { it.configValue == value }
                ?: throw IllegalArgumentException(
                    "phrasematch.lookup.mode must be one of ${entries.joinToString(", ") { it.configValue }}, got '$value'",
                )
    }
}

/**
 * The bound `phrasematch.lookup.*` settings. [mode] carries the configured
 * value exactly as written; [lookupMode] is its parsed [LookupMode], computed
 * while the bean is constructed, so a value outside `poc` and `reviewed-only`
 * fails context startup with a configuration error instead of binding to a
 * default. An unset setting takes [LookupMode.POC]'s configuration value as
 * its default — the same default `application.yml`'s
 * `${PHRASEMATCH_LOOKUP_MODE:poc}` placeholder applies.
 */
@ConfigurationProperties(prefix = "phrasematch.lookup")
data class LookupProperties(val mode: String = LookupMode.POC.configValue) {
    val lookupMode: LookupMode = LookupMode.fromConfigValue(mode)
}

/** Registers [LookupProperties] so its value is bound and validated at startup. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LookupProperties::class)
class LookupModeConfiguration