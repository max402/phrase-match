package app.phrasematch.lookup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/**
 * #34's configuration context tests: the `phrasematch.lookup.mode` binding
 * over the real `application.yml`, so the environment setting's contract is
 * checked where it is decided — at context startup.
 *
 * The runner loads the production `application.yml` through
 * [ConfigDataApplicationContextInitializer], which is what puts its
 * `mode: ${PHRASEMATCH_LOOKUP_MODE:poc}` placeholder in the environment:
 * "unset" below is therefore the real default chain (placeholder to `poc`),
 * and a `PHRASEMATCH_LOOKUP_MODE` test property rides the same placeholder
 * resolution the real environment variable does. Only the properties binding
 * itself is under test — no server, database, or provider starts.
 */
class LookupModeConfigTest {

    private val runner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withUserConfiguration(LookupModeConfiguration::class.java)

    @Test
    fun `an unset mode means poc`() {
        runner.run { context ->
            assertEquals(
                "poc",
                context.environment.getProperty("phrasematch.lookup.mode"),
                "application.yml's placeholder resolves the unset setting to poc",
            )
            assertEquals(LookupMode.POC, context.getBean(LookupProperties::class.java).lookupMode)
        }
    }

    @Test
    fun `the environment setting binds reviewed-only through application yml`() {
        runner
            .withPropertyValues("PHRASEMATCH_LOOKUP_MODE=reviewed-only")
            .run { context ->
                assertEquals(
                    LookupMode.REVIEWED_ONLY,
                    context.getBean(LookupProperties::class.java).lookupMode,
                    "the placeholder carries PHRASEMATCH_LOOKUP_MODE into phrasematch.lookup.mode",
                )
            }
    }

    @Test
    fun `the property binds each accepted value exactly`() {
        runner
            .withPropertyValues("phrasematch.lookup.mode=poc")
            .run { context ->
                assertEquals(LookupMode.POC, context.getBean(LookupProperties::class.java).lookupMode)
            }
        runner
            .withPropertyValues("phrasematch.lookup.mode=reviewed-only")
            .run { context ->
                assertEquals(LookupMode.REVIEWED_ONLY, context.getBean(LookupProperties::class.java).lookupMode)
            }
    }

    @Test
    fun `an invalid mode fails context startup`() {
        // `reviewed_only` is the ticket's pinned wrong spelling: the setting
        // accepts the exact values `poc` and `reviewed-only`, and anything
        // else is a configuration error rather than a silent default.
        runner
            .withPropertyValues("phrasematch.lookup.mode=reviewed_only")
            .run { context ->
                assertTrue(
                    context.startupFailure != null,
                    "an invalid phrasematch.lookup.mode must fail startup instead of binding",
                )
            }
        runner
            .withPropertyValues("PHRASEMATCH_LOOKUP_MODE=REVIEWED-ONLY")
            .run { context ->
                assertTrue(
                    context.startupFailure != null,
                    "only the exact configuration values are accepted, whatever source they arrive from",
                )
            }
    }
}