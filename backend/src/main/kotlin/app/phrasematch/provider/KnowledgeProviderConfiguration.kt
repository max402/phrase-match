package app.phrasematch.provider

import app.phrasematch.provider.live.DraftConfig
import app.phrasematch.provider.live.DraftConfigurationException
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * GH-168's selection rule for the durable path's generation provider, and
 * the only one: the ordinary live adapter is registered — as the primary
 * [KnowledgeGenerationProvider], ahead of the always-present
 * [FixtureKnowledgeGenerationProvider] — exactly when the ordinary-live
 * development configuration says so, and never otherwise.
 *
 * The configuration is the five `phrasematch.provider.live.*` settings
 * (`application.yml`, environment settings `PHRASEMATCH_LIVE_*`): the
 * endpoint base URL, the model name, the external prompt file, the prompt
 * version, and the bearer key — the same five settings and the same
 * validation the D1 draft path gives its own runtime, applied to the
 * ordinary job path. [OrdinaryLiveProviderCondition] reads them from the
 * [Environment]: **all five blank is the default** — a developer start with
 * the ordinary-live configuration unset selects the fixture adapter and
 * makes no live call (the ticket's AC3, and the owner's Default A: ordinary
 * live calls stay unauthorized unless a developer opts in), while **any one
 * set** selects the live adapter. A partially or wrongly set configuration
 * is not silently ignored: [DraftConfig.fromEnvironment] refuses it with
 * its fixed-message [DraftConfigurationException], and the start fails
 * rather than guessing which provider the developer meant.
 *
 * The settings are read from the environment at context startup and bound
 * once: changing one takes effect at the next restart, never per request —
 * the same rule every other `phrasematch.*` setting here follows.
 *
 * Do not set these with a running job worker until the §7 dispatch/outcome
 * records and lease renewal exist: a re-run after a storage failure would pay
 * for a second call, and a call longer than the 60-second lease loses its
 * claim.
 */
@Configuration(proxyBeanMethods = false)
class KnowledgeProviderConfiguration {

    /**
     * The live adapter's bean: built from the validated ordinary-live
     * configuration, and primary so that — when it exists — it is the
     * [KnowledgeGenerationProvider] every injection point receives, the
     * fixture provider standing by as the second bean of the type. When the
     * condition below does not match, no bean is registered at all and the
     * fixture is the only candidate.
     */
    @Bean
    @Primary
    @Conditional(OrdinaryLiveProviderCondition::class)
    fun liveKnowledgeGenerationProvider(environment: Environment): KnowledgeGenerationProvider =
        LiveKnowledgeGenerationProvider(ordinaryLiveConfig(environment))

    companion object {

        /**
         * The five ordinary-live settings, in the order
         * [DraftConfig.fromEnvironment]'s contract requires them: base URL,
         * model, prompt file, prompt version, API key.
         */
        internal val LIVE_PROPERTY_NAMES: List<String> = listOf(
            "phrasematch.provider.live.base-url",
            "phrasematch.provider.live.model",
            "phrasematch.provider.live.prompt-file",
            "phrasematch.provider.live.prompt-version",
            "phrasematch.provider.live.api-key",
        )

        /**
         * Builds the vendor configuration from the environment, reusing the
         * draft path's one validated construction: the same five required
         * settings, the same endpoint derivation (the configured base URL
         * with `/chat/completions` appended), the same prompt-file rules
         * (regular file, strict UTF-8, the D1 byte cap), and the same
         * key-shape check. The draft codec's environment contract is keyed
         * by its own `PHRASEMATCH_DRAFT_*` names, so the ordinary-live
         * values are handed to it under those names; what the environment
         * pins is what the transport receives.
         *
         * @throws DraftConfigurationException when the configuration is
         *   partial or invalid — the fixed message, the values never in it.
         */
        internal fun ordinaryLiveConfig(environment: Environment): DraftConfig =
            DraftConfig.fromEnvironment(
                mapOf(
                    "PHRASEMATCH_DRAFT_BASE_URL" to value(environment, LIVE_PROPERTY_NAMES[0]),
                    "PHRASEMATCH_DRAFT_MODEL" to value(environment, LIVE_PROPERTY_NAMES[1]),
                    "PHRASEMATCH_DRAFT_PROMPT_FILE" to value(environment, LIVE_PROPERTY_NAMES[2]),
                    "PHRASEMATCH_DRAFT_PROMPT_VERSION" to value(environment, LIVE_PROPERTY_NAMES[3]),
                    "PHRASEMATCH_DRAFT_API_KEY" to value(environment, LIVE_PROPERTY_NAMES[4]),
                ),
            )

        private fun value(environment: Environment, name: String): String =
            environment.getProperty(name).orEmpty()
    }
}

/**
 * The selection condition: true when **any** of the five ordinary-live
 * settings holds a non-blank value. All blank — the shipped `application.yml`
 * default, with every `PHRASEMATCH_LIVE_*` environment setting unset — is
 * the fixture provider's default, and no live bean is registered.
 */
class OrdinaryLiveProviderCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        KnowledgeProviderConfiguration.LIVE_PROPERTY_NAMES.any { name ->
            !context.environment.getProperty(name).isNullOrBlank()
        }
}