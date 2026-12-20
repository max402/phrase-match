package app.phrasematch.storage

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Timeout

/**
 * #147's acceptance suite: the `generateJooq` task produces the jOOQ models
 * of the migrated schema, deterministically, from its own disposable
 * database.
 *
 * Each scenario is one real `./gradlew generateJooq` invocation from the
 * backend project directory, so the task itself — Docker container lifecycle,
 * Flyway migration, and code generation included — is what gets tested, not a
 * stand-in. The scenarios run once per test JVM and are shared between the
 * test methods; the run snapshots are taken immediately after each
 * invocation, before the next one overwrites them.
 *
 * Like the other PostgreSQL-backed suites this test needs a Docker daemon.
 */
class JooqGenerationIntegrationTest {

    /** The outcome of one `./gradlew generateJooq` invocation. */
    private class Run(val exitCode: Int, val log: String, val generated: Map<String, ByteArray>)

    private companion object {

        const val CARD_DOCUMENTS = "app/phrasematch/storage/jooq/tables/CardDocuments.java"
        const val LOOKUP_HISTORY = "app/phrasematch/storage/jooq/tables/LookupHistory.java"
        const val TABLES = "app/phrasematch/storage/jooq/Tables.java"

        /** The generated source root, relative to the backend project directory. */
        val generatedRoot = File("build/generated-src/jooq")

        /**
         * One clean invocation: the generated root is deleted first, so the
         * task regenerates from scratch. `PHRASEMATCH_DB_URL` is removed
         * from the environment unless [env] replaces it, so "identical
         * inputs" means identical inputs even on a machine that exports the
         * runtime datasource URL.
         */
        fun cleanRun(env: Map<String, String>): Run {
            generatedRoot.deleteRecursively()
            val process = ProcessBuilder(listOf("./gradlew", "generateJooq", "--console=plain"))
                .directory(File(System.getProperty("user.dir")))
                .redirectErrorStream(true)
                .also { builder ->
                    builder.environment().remove("PHRASEMATCH_DB_URL")
                    env.forEach { (key, value) -> builder.environment()[key] = value }
                }
                .start()
            // Read the output off the waiting thread: a hung invocation must
            // hit the timeout below instead of blocking on the stream.
            val output = CompletableFuture.supplyAsync { process.inputStream.readBytes() }
            val finished = process.waitFor(15, TimeUnit.MINUTES)
            if (!finished) {
                process.destroyForcibly()
                fail("generateJooq did not finish within 15 minutes")
            }
            val log = String(output.get(1, TimeUnit.MINUTES), Charsets.UTF_8)
            val generated = if (generatedRoot.isDirectory) {
                generatedRoot.walkTopDown()
                    .filter { it.isFile }
                    .associate { it.relativeTo(generatedRoot).invariantSeparatorsPath to it.readBytes() }
            } else {
                emptyMap()
            }
            return Run(process.exitValue(), log, generated)
        }

        /** AC1 and AC2's baseline: one clean run with the default environment. */
        val defaultRun: Run by lazy { cleanRun(emptyMap()) }

        /** AC2's second clean run with the same migrations and inputs. */
        val repeatDefaultRun: Run by lazy { cleanRun(emptyMap()) }

        /**
         * AC3's run: the runtime datasource property points at a JDBC URL
         * where nothing listens. Generation can only succeed — and can only
         * produce the same sources — if the generator uses its own disposable
         * instance.
         */
        val foreignUrlRun: Run by lazy {
            cleanRun(mapOf("PHRASEMATCH_DB_URL" to "jdbc:postgresql://127.0.0.1:1/no-such-database"))
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    fun cleanGenerationExposesTheUuidAndRevisionColumnsOfCardDocuments() {
        val run = defaultRun
        assertEquals(0, run.exitCode, "generateJooq failed:\n${run.log}")

        // The ticket's example: models for card_documents and lookup_history
        // exist under the generated package.
        assertTrue(CARD_DOCUMENTS in run.generated.keys, "CardDocuments.java was not generated: ${run.generated.keys}")
        assertTrue(LOOKUP_HISTORY in run.generated.keys, "LookupHistory.java was not generated: ${run.generated.keys}")
        val tables = String(run.generated.getValue(TABLES), Charsets.UTF_8)
        assertTrue("CARD_DOCUMENTS" in tables, "Tables.java does not expose card_documents")
        assertTrue("LOOKUP_HISTORY" in tables, "Tables.java does not expose lookup_history")

        // card_documents' UUID identity column and bigint revision column are
        // exposed with their migrated types.
        val cardDocuments = String(run.generated.getValue(CARD_DOCUMENTS), Charsets.UTF_8)
        assertTrue(
            Regex("""TableField<\w+, UUID> ID = createField\(DSL\.name\("id"\), SQLDataType\.UUID""").containsMatchIn(cardDocuments),
            "card_documents' id is not generated as a UUID column:\n$cardDocuments"
        )
        assertTrue(
            Regex("""TableField<\w+, Long> REVISION = createField\(DSL\.name\("revision"\), SQLDataType\.BIGINT""").containsMatchIn(cardDocuments),
            "card_documents' revision is not generated as a bigint column:\n$cardDocuments"
        )

        // #198: the real generation log names exactly one verified loopback
        // mapping, on a positive ephemeral Docker port.
        val verifiedMappings = Regex("""generateJooq: verified PostgreSQL mapping 127\.0\.0\.1:(\d+)""")
            .findAll(run.log)
            .map { it.groupValues[1].toInt() }
            .toList()
        assertEquals(
            1,
            verifiedMappings.size,
            "expected exactly one verified 127.0.0.1 mapping in the generateJooq log:\n${run.log}"
        )
        val mappedPort = verifiedMappings.single()
        assertTrue(
            mappedPort in 32768..65535,
            "verified mapping port $mappedPort is not an ephemeral Docker port"
        )
    }

    @Test
    @Timeout(value = 45, unit = TimeUnit.MINUTES)
    fun twoCleanRunsProduceIdenticalSourcePathsAndContents() {
        val first = defaultRun
        val second = repeatDefaultRun
        assertEquals(0, first.exitCode, "first generateJooq run failed:\n${first.log}")
        assertEquals(0, second.exitCode, "second generateJooq run failed:\n${second.log}")
        assertEquals(
            first.generated.mapValues { it.value.toList() },
            second.generated.mapValues { it.value.toList() },
            "two clean runs with the same migrations produced different sources"
        )
        assertTrue(first.generated.isNotEmpty(), "the clean runs generated no sources at all")
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    fun generatorUsesItsDisposableUrlEvenWhenTheRuntimeUrlPointsElsewhere() {
        val run = foreignUrlRun
        val baseline = defaultRun
        // The runtime URL names port 1, where no PostgreSQL listens. If the
        // generator configuration consulted PHRASEMATCH_DB_URL at all, Flyway
        // or the code generation would have failed here.
        assertEquals(0, run.exitCode, "generateJooq failed with a foreign PHRASEMATCH_DB_URL:\n${run.log}")
        assertEquals(
            baseline.generated.mapValues { it.value.toList() },
            run.generated.mapValues { it.value.toList() },
            "a foreign PHRASEMATCH_DB_URL changed the generated sources"
        )
    }
}
