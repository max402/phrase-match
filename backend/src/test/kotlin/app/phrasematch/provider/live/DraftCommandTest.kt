package app.phrasematch.provider.live

import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.silenceDraftLogging
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The pinned suite for the explicit owner draft command (#90). Everything
 * runs on the throwaway directory under [tempDir] with an injected generator
 * in place of the model: no network, no database, and no Spring context —
 * the command never creates one, which is exactly what approval's
 * no-model-settings and no-PostgreSQL guarantee (AC4) rests on. Two tests
 * exercise the production entry point through the real
 * [FlashNextDraftAdapter]: one against a closed loopback port, and one with
 * the model settings unset.
 *
 * The suite proves the five acceptance criteria: only the exact opted-in
 * generate command reaches the adapter (AC1), invalid input and unsafe queue
 * configuration each result in zero model attempts (AC2), success prints
 * exactly one id and status only after persistence succeeds (AC3), approval
 * uses no model settings or PostgreSQL (AC4), and — with the dispatch itself
 * — normal Spring startup is untouched, which the automated PoC smoke pins
 * (AC5).
 */
class DraftCommandTest {

    @TempDir
    lateinit var tempDir: Path

    // ── fixtures ────────────────────────────────────────────────────────────

    /** The generator seam's record: every attempt, in order, plus the scripted outcome. */
    private class RecordingGenerator {
        val attempts = mutableListOf<LookupRequest>()
        var result: DraftResult = DraftResult.Success(SYNTHETIC_CARD_JSON, PROVENANCE)
        var thrown: Exception? = null

        val seam: (LookupRequest) -> DraftResult = { attempt ->
            attempts += attempt
            thrown?.let { throw it }
            result
        }
    }

    private val request = LookupRequest("привет", SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))

    private fun assumePosix() {
        assumeTrue(
            Files.getFileAttributeView(tempDir, PosixFileAttributeView::class.java) != null,
            "the queue's privacy rests on POSIX permission bits",
        )
    }

    /** The environment with only the queue directory set — no model settings at all. */
    private fun queueOnlyEnv(queue: Path): Map<String, String> =
        mapOf(DraftCommand.QUEUE_DIR_ENV to queue.toString())

    /**
     * Runs one command through the injected seam and reports the exit
     * status with both streams as text.
     */
    private fun execute(
        args: List<String>,
        environment: Map<String, String>,
        stdin: ByteArray = VALID_REQUEST_JSON.toByteArray(Charsets.UTF_8),
        generator: RecordingGenerator = RecordingGenerator(),
    ): Triple<RecordingGenerator, Int, Pair<String, String>> {
        val stdoutBytes = ByteArrayOutputStream()
        val stderrBytes = ByteArrayOutputStream()
        val status = DraftCommand.run(
            args.toTypedArray(),
            environment,
            ByteArrayInputStream(stdin),
            PrintStream(stdoutBytes, true, "UTF-8"),
            PrintStream(stderrBytes, true, "UTF-8"),
            generator.seam,
        )
        return Triple(generator, status, stdoutBytes.toString("UTF-8") to stderrBytes.toString("UTF-8"))
    }

    /**
     * Runs one command through the production entry point — the real
     * [FlashNextDraftAdapter] built from [environment] — and reports the
     * exit status with both streams as text.
     */
    private fun executeProduction(
        args: List<String>,
        environment: Map<String, String>,
        stdin: ByteArray = VALID_REQUEST_JSON.toByteArray(Charsets.UTF_8),
    ): Pair<Int, Pair<String, String>> {
        val stdoutBytes = ByteArrayOutputStream()
        val stderrBytes = ByteArrayOutputStream()
        val status = DraftCommand.run(
            args.toTypedArray(),
            environment,
            ByteArrayInputStream(stdin),
            PrintStream(stdoutBytes, true, "UTF-8"),
            PrintStream(stderrBytes, true, "UTF-8"),
        )
        return status to (stdoutBytes.toString("UTF-8") to stderrBytes.toString("UTF-8"))
    }

    private fun entryNames(directory: Path): List<String> =
        Files.list(directory).use { stream ->
            stream.map { it.fileName.toString() }.sorted().toList()
        }

    private fun pendingEntries(queue: Path): List<String> = entryNames(queue.resolve("pending"))

    private fun approvedEntries(queue: Path): List<String> = entryNames(queue.resolve("approved"))

    /** A queue already holding one pending artifact, for the approval runs. */
    private fun seedPendingArtifact(queue: Path): UUID =
        DraftReviewQueue(queue).enqueue(request, DraftResult.Success(SYNTHETIC_CARD_JSON, PROVENANCE))

    /** A full model-configuration environment with distinctive secret values. */
    private fun modelEnv(queue: Path, port: Int): Map<String, String> {
        val prompt = tempDir.resolve("prompt.txt")
        Files.writeString(prompt, PROMPT_TEXT)
        return mapOf(
            DraftCommand.QUEUE_DIR_ENV to queue.toString(),
            "PHRASEMATCH_DRAFT_BASE_URL" to "http://127.0.0.1:$port/v1",
            "PHRASEMATCH_DRAFT_MODEL" to MODEL_NAME,
            "PHRASEMATCH_DRAFT_PROMPT_FILE" to prompt.toString(),
            "PHRASEMATCH_DRAFT_PROMPT_VERSION" to "v1",
            "PHRASEMATCH_DRAFT_API_KEY" to API_KEY,
        )
    }

    // ── AC1: only the exact opted-in generate command reaches the adapter ──

    @Test
    fun theExactOptedInGenerateCommandReachesTheAdapterOnce() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator()

        val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), generator = generator)
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_SUCCESS, status)
        assertEquals(1, recorder.attempts.size, "the opted-in command must reach the adapter exactly once")
        assertEquals(request, recorder.attempts.single())
        assertEquals("", stderr)

        // AC3 in the same stroke: exactly one JSON line, and the id it
        // prints is the artifact the store actually holds.
        val lines = stdout.lines().filter { it.isNotBlank() }
        assertEquals(1, lines.size, "success prints exactly one line, got: ${stdout.replace("\n", "\\n")}")
        val report = app.phrasematch.domain.DomainJson.readDocument(lines.single())
        assertEquals(2, report.size())
        val draftId = UUID.fromString(report.get("draftId").asText())
        assertEquals("pending", report.get("status").asText())
        assertEquals(listOf("$draftId.json"), pendingEntries(queue))
        assertEquals(emptyList<String>(), approvedEntries(queue))
    }

    @Test
    fun generateWithoutTheFlagIsInvalidUsageWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator()

        val (recorder, status, outputs) = execute(listOf("generate"), queueOnlyEnv(queue), generator = generator)
        val (stdout, stderr) = outputs

        // The ticket's first example: exit 2 and zero model attempts.
        assertEquals(DraftCommand.EXIT_INVALID_USAGE, status)
        assertEquals("invalid_usage\n", stderr)
        assertEquals("", stdout)
        assertTrue(recorder.attempts.isEmpty(), "generate without --allow-model must never reach the adapter")
        assertFalse(Files.exists(queue, LinkOption.NOFOLLOW_LINKS), "invalid usage is decided before any queue work")
    }

    @Test
    fun generateWithATrailingTokenIsInvalidUsageWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator()

        val (recorder, status, _) = execute(listOf("generate", "--allow-model", "extra"), queueOnlyEnv(queue), generator = generator)

        assertEquals(DraftCommand.EXIT_INVALID_USAGE, status)
        assertTrue(recorder.attempts.isEmpty())
    }

    @Test
    fun anUnknownSubcommandIsInvalidUsageWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        for (args in listOf(emptyList(), listOf("frobnicate"), listOf("generate", "approve"), listOf("--allow-model", "generate"))) {
            val generator = RecordingGenerator()
            val (recorder, status, outputs) = execute(args, queueOnlyEnv(queue), generator = generator)
            assertEquals(DraftCommand.EXIT_INVALID_USAGE, status, "args=$args")
            assertEquals("invalid_usage\n", outputs.second, "args=$args")
            assertEquals("", outputs.first, "args=$args")
            assertTrue(recorder.attempts.isEmpty(), "args=$args")
        }
    }

    @Test
    fun theProductionCommandPathReachesTheConfiguredAdapter() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        // A loopback port nothing listens on: the production adapter's one
        // POST is refused, so the command must end with the adapter's own
        // code and no artifact.
        val port = ServerSocket(0).use { it.localPort }

        val (status, outputs) = executeProduction(listOf("generate", "--allow-model"), modelEnv(queue, port))
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_ADAPTER_FAILURE, status)
        assertEquals("unavailable\n", stderr)
        assertEquals("", stdout)
        assertTrue(pendingEntries(queue).isEmpty(), "a failed attempt enqueues nothing")
        // Redaction: the endpoint, the bearer key, and the prompt never ride
        // out through the command's output.
        val all = stdout + stderr
        assertFalse(all.contains(API_KEY))
        assertFalse(all.contains("127.0.0.1:$port"))
        assertFalse(all.contains(PROMPT_TEXT))
    }

    // ── AC2: invalid input and unsafe queue each cost zero model attempts ──

    @Test
    fun malformedStdinIsInvalidInputBeforeQueueAndModel() {
        assumePosix()
        val queue = tempDir.resolve("queue")

        for (malformed in listOf("", "not json", """{"phrase":""", "[1,2,3]", "{}", "null")) {
            val generator = RecordingGenerator()
            val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), malformed.toByteArray(), generator)
            val (stdout, stderr) = outputs
            assertEquals(DraftCommand.EXIT_INVALID_INPUT, status, "input=${malformed.take(20)}")
            assertEquals("invalid_input\n", stderr)
            assertEquals("", stdout)
            assertTrue(recorder.attempts.isEmpty(), "input=${malformed.take(20)}")
            // The refusal runs before any queue work: the queue directory
            // was never created.
            assertFalse(Files.exists(queue, LinkOption.NOFOLLOW_LINKS), "input=${malformed.take(20)}")
        }
    }

    @Test
    fun duplicateFieldsAreInvalidInputWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val duplicated =
            """{"phrase":"привет","phrase":"пока","sourceLanguage":"ru","targetLanguages":["de","en"]}"""

        val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), duplicated.toByteArray())

        assertEquals(DraftCommand.EXIT_INVALID_INPUT, status)
        assertEquals("invalid_input\n", outputs.second)
        assertEquals("", outputs.first)
        assertTrue(recorder.attempts.isEmpty())
    }

    @Test
    fun trailingTokensAreInvalidInputWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        for (trailing in listOf(""" {"extra":1}""", " trailing", """{"phrase":"a","sourceLanguage":"ru","targetLanguages":["de","en"]}{"a":1}""")) {
            val generator = RecordingGenerator()
            val (recorder, status, outputs) =
                execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), (VALID_REQUEST_JSON + trailing).toByteArray(), generator)
            assertEquals(DraftCommand.EXIT_INVALID_INPUT, status, "trailing=${trailing.take(20)}")
            assertEquals("invalid_input\n", outputs.second)
            assertEquals("", outputs.first)
            assertTrue(recorder.attempts.isEmpty())
        }
    }

    @Test
    fun anInvalidRequestIsInvalidInputWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        // Contract-shaped but outside what POST /lookups accepts: the wrong
        // target order, an unknown field, and an empty phrase.
        val invalid =
            listOf(
                """{"phrase":"привет","sourceLanguage":"ru","targetLanguages":["en","de"]}""",
                """{"phrase":"привет","sourceLanguage":"ru","targetLanguages":["de","en"],"extra":1}""",
                """{"phrase":"","sourceLanguage":"ru","targetLanguages":["de","en"]}""",
                """{"phrase":"привет","sourceLanguage":"fr","targetLanguages":["de","en"]}""",
            )

        for (body in invalid) {
            val generator = RecordingGenerator()
            val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), body.toByteArray(), generator)
            assertEquals(DraftCommand.EXIT_INVALID_INPUT, status, "body=${body.take(40)}")
            assertEquals("invalid_input\n", outputs.second)
            assertEquals("", outputs.first)
            assertTrue(recorder.attempts.isEmpty(), "body=${body.take(40)}")
            assertFalse(Files.exists(queue, LinkOption.NOFOLLOW_LINKS), "body=${body.take(40)}")
        }
    }

    @Test
    fun invalidUtf8IsInvalidInputWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        // A lone 0xC3 where a two-byte UTF-8 sequence begins inside the
        // phrase: a lenient decoder would replace it and accept the request,
        // so this pins the strict UTF-8 rule itself.
        val prefix = """{"phrase":"""".toByteArray(Charsets.UTF_8)
        val suffix = """","sourceLanguage":"ru","targetLanguages":["de","en"]}""".toByteArray(Charsets.UTF_8)
        val broken = prefix + byteArrayOf(0xC3.toByte(), 0x51) + suffix

        val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), broken)

        assertEquals(DraftCommand.EXIT_INVALID_INPUT, status)
        assertEquals("invalid_input\n", outputs.second)
        assertEquals("", outputs.first)
        assertTrue(recorder.attempts.isEmpty())
    }

    @Test
    fun theStdinCapIsExactlyEightKiB() {
        assumePosix()
        val body = VALID_REQUEST_JSON.toByteArray(Charsets.UTF_8)
        val padding = " ".repeat(MAX_STDIN_BYTES - body.size)
        val exactly = (padding + VALID_REQUEST_JSON).toByteArray(Charsets.UTF_8)
        assertEquals(MAX_STDIN_BYTES, exactly.size)

        // Exactly the cap is accepted.
        val queue = tempDir.resolve("queue")
        val accepted = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), exactly)
        assertEquals(DraftCommand.EXIT_SUCCESS, accepted.second)
        assertEquals(1, accepted.first.attempts.size)

        // One byte over the cap is refused before any queue or model work.
        val over = (" ".repeat(MAX_STDIN_BYTES + 1 - body.size) + VALID_REQUEST_JSON).toByteArray(Charsets.UTF_8)
        val overQueue = tempDir.resolve("queue-over")
        val refused = execute(listOf("generate", "--allow-model"), queueOnlyEnv(overQueue), over)
        assertEquals(DraftCommand.EXIT_INVALID_INPUT, refused.second)
        assertEquals("invalid_input\n", refused.third.second)
        assertTrue(refused.first.attempts.isEmpty())
        assertFalse(Files.exists(overQueue, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun aMissingQueueSettingIsQueueErrorWithZeroAttempts() {
        assumePosix()
        val generator = RecordingGenerator()

        for (environment in listOf(emptyMap(), mapOf(DraftCommand.QUEUE_DIR_ENV to ""), mapOf(DraftCommand.QUEUE_DIR_ENV to "   "))) {
            val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), environment, generator = generator)
            assertEquals(DraftCommand.EXIT_QUEUE_ERROR, status, "env=$environment")
            assertEquals("queue_error\n", outputs.second)
            assertEquals("", outputs.first)
            assertTrue(recorder.attempts.isEmpty())
        }
    }

    @Test
    fun anUnsafeQueueConfigurationIsQueueErrorWithZeroAttempts() {
        assumePosix()

        // A relative path is not a queue.
        val relative = execute(listOf("generate", "--allow-model"), mapOf(DraftCommand.QUEUE_DIR_ENV to "relative-queue"))
        assertEquals(DraftCommand.EXIT_QUEUE_ERROR, relative.second)
        assertEquals("queue_error\n", relative.third.second)
        assertEquals("", relative.third.first)
        assertTrue(relative.first.attempts.isEmpty())
        assertFalse(Files.exists(Path.of("relative-queue"), LinkOption.NOFOLLOW_LINKS))

        // A queue that is not private fails validation before the adapter.
        val open = Files.createDirectory(tempDir.resolve("open-queue"))
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-xr-x"))
        val unsafe = execute(listOf("generate", "--allow-model"), queueOnlyEnv(open))
        assertEquals(DraftCommand.EXIT_QUEUE_ERROR, unsafe.second)
        assertEquals("queue_error\n", unsafe.third.second)
        assertEquals("", unsafe.third.first)
        assertTrue(unsafe.first.attempts.isEmpty())
        // The unsafe queue holds no artifact: the failed validation may or
        // may not have created the layout, but nothing was ever enqueued.
        val pendingDir = open.resolve("pending")
        assertTrue(
            !Files.exists(pendingDir, LinkOption.NOFOLLOW_LINKS) || pendingEntries(open).isEmpty(),
            "the unsafe queue must hold no pending artifact",
        )
    }

    // ── AC3: the id and status appear only after persistence succeeds ──────

    @Test
    fun aFailedEnqueuePrintsNoIdAndExitsQueueError() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator().apply {
            // A "draft" whose card is not one JSON object: serialization
            // fails in the store before any file exists.
            result = DraftResult.Success("not json", PROVENANCE)
        }

        val (recorder, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), generator = generator)
        val (stdout, stderr) = outputs

        assertEquals(1, recorder.attempts.size)
        assertEquals(DraftCommand.EXIT_QUEUE_ERROR, status)
        assertEquals("queue_error\n", stderr)
        // The pending id is printed only after the store reports success,
        // so a failed enqueue prints nothing at all.
        assertEquals("", stdout)
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    // ── AC4: approval uses no model settings and no PostgreSQL ─────────────

    @Test
    fun approvalUsesNoModelSettingsAndTouchesNoDatabase() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val id = seedPendingArtifact(queue)
        val generator = RecordingGenerator()

        // The environment carries the queue directory and nothing else: no
        // PHRASEMATCH_DRAFT_* model setting is present, and the command's
        // approval path never reads one. No Spring context and no database
        // exist in this test at all — the suite runs without either — so a
        // passing approval here is the no-PostgreSQL guarantee itself.
        val (recorder, status, outputs) = execute(listOf("approve", id.toString()), queueOnlyEnv(queue), generator = generator)
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_SUCCESS, status)
        assertEquals("", stderr)
        assertTrue(recorder.attempts.isEmpty(), "approval must not invoke the model")

        val lines = stdout.lines().filter { it.isNotBlank() }
        assertEquals(1, lines.size)
        val report = app.phrasematch.domain.DomainJson.readDocument(lines.single())
        assertEquals(id.toString(), report.get("draftId").asText())
        assertEquals("approved", report.get("status").asText())

        // The artifact moved: approved holds it, pending is empty.
        assertTrue(Files.isRegularFile(queue.resolve("approved").resolve("$id.json"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("$id.json"), approvedEntries(queue))
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    @Test
    fun approvalOfAnUnknownIdIsQueueError() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        DraftReviewQueue(queue).validate()
        val generator = RecordingGenerator()

        val (recorder, status, outputs) = execute(listOf("approve", UUID.randomUUID().toString()), queueOnlyEnv(queue), generator = generator)

        assertEquals(DraftCommand.EXIT_QUEUE_ERROR, status)
        assertEquals("queue_error\n", outputs.second)
        assertEquals("", outputs.first)
        assertTrue(recorder.attempts.isEmpty())
    }

    @Test
    fun anUppercaseOrMisshapenIdIsInvalidUsage() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val id = seedPendingArtifact(queue)

        for (args in listOf(listOf("approve", id.toString().uppercase()), listOf("approve"), listOf("approve", id.toString(), "extra"), listOf("approve", "not-a-uuid"))) {
            val (_, status, outputs) = execute(args, queueOnlyEnv(queue))
            val (stdout, stderr) = outputs
            assertEquals(DraftCommand.EXIT_INVALID_USAGE, status, "args=$args")
            assertEquals("invalid_usage\n", stderr)
            assertEquals("", stdout)
        }
        // The rejected ids changed nothing: the artifact is still pending.
        assertEquals(listOf("$id.json"), pendingEntries(queue))
        assertEquals(emptyList<String>(), approvedEntries(queue))
    }

    // ── exit codes, configuration, and redaction ───────────────────────────

    @Test
    fun anAdapterFailureExitsFourWithItsLowercaseCode() {
        assumePosix()
        val queue = tempDir.resolve("queue")

        // The ticket's second example: adapter TIMEOUT → exit 4 with
        // "timeout" on stderr.
        for (code in DraftFailureCode.entries) {
            val generator = RecordingGenerator().apply { result = DraftResult.Failed(code) }
            val (_, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), generator = generator)
            val (stdout, stderr) = outputs
            assertEquals(DraftCommand.EXIT_ADAPTER_FAILURE, status, "code=$code")
            assertEquals("${code.name.lowercase()}\n", stderr, "code=$code")
            assertEquals("", stdout, "code=$code")
            assertEquals(1, generator.attempts.size, "code=$code")
        }
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    @Test
    fun aDraftConfigurationFailureExitsInvalidConfiguration() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator().apply { thrown = DraftConfigurationException() }

        val (_, status, outputs) = execute(listOf("generate", "--allow-model"), queueOnlyEnv(queue), generator = generator)

        assertEquals(DraftCommand.EXIT_INVALID_CONFIGURATION, status)
        assertEquals("invalid_configuration\n", outputs.second)
        assertEquals("", outputs.first)
    }

    @Test
    fun anUnexpectedGeneratorFailureExitsFourWithTheUnavailableCode() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        // The exception's message carries a secret-looking value, exactly as
        // the JDK's header rejection carries the whole `Bearer <key>`: the
        // command reports the fixed code and never the exception.
        val generator = RecordingGenerator().apply { thrown = IllegalStateException("invalid header value: \"Bearer $API_KEY\"") }

        val (_, status, outputs) = execute(listOf("generate", "--allow-model"), modelEnv(queue, 1), generator = generator)
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_ADAPTER_FAILURE, status)
        assertEquals("unavailable\n", stderr)
        assertEquals("", stdout)
        val all = stdout + stderr
        assertFalse(all.contains(API_KEY))
        assertFalse(all.contains("invalid header value"))
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    @Test
    fun aNonLatin1ApiKeyFailsAsUnavailableWithoutLeakingTheKeyThroughTheProductionPath() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val nonLatin1Key = "sk-测试_key"
        val port = ServerSocket(0).use { it.localPort }
        val environment = modelEnv(queue, port) + ("PHRASEMATCH_DRAFT_API_KEY" to nonLatin1Key)

        // The precondition of the whole scenario: DraftConfig accepts the
        // key, and the real adapter's transport then rejects it — the JDK
        // header builder throws with the full `Bearer <key>` value in the
        // message — so an unexpected exception genuinely escapes generate.
        assertThrows(IllegalArgumentException::class.java) {
            FlashNextDraftAdapter(DraftConfig.fromEnvironment(environment)).generate(request)
        }

        // Through the command, that exception is the adapter's own
        // `unavailable` code at exit 4 — one line on stderr, nothing on
        // stdout, and the key nowhere in the output.
        val (status, outputs) = executeProduction(listOf("generate", "--allow-model"), environment)
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_ADAPTER_FAILURE, status)
        assertEquals("unavailable\n", stderr)
        assertEquals("", stdout)
        val all = stdout + stderr
        assertFalse(all.contains(nonLatin1Key))
        assertFalse(all.contains("测试"))
        assertTrue(pendingEntries(queue).isEmpty())
    }

    @Test
    fun aStdinThatFailsMidReadIsInvalidInputWithZeroAttempts() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator()
        val stdoutBytes = ByteArrayOutputStream()
        val stderrBytes = ByteArrayOutputStream()
        val failing =
            object : InputStream() {
                override fun read(): Int = throw IOException("stdin broken")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw IOException("stdin broken")
            }

        val status =
            DraftCommand.run(
                arrayOf("generate", "--allow-model"),
                queueOnlyEnv(queue),
                failing,
                PrintStream(stdoutBytes, true, "UTF-8"),
                PrintStream(stderrBytes, true, "UTF-8"),
                generator.seam,
            )

        assertEquals(DraftCommand.EXIT_INVALID_INPUT, status)
        assertEquals("invalid_input\n", stderrBytes.toString("UTF-8"))
        assertEquals("", stdoutBytes.toString("UTF-8"))
        assertTrue(generator.attempts.isEmpty())
    }

    @Test
    fun anUnexpectedExceptionOutsideEveryMappedFailureStillExitsWithOneFixedCode() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator()
        val stdoutBytes = ByteArrayOutputStream()
        val stderrBytes = ByteArrayOutputStream()
        // An unchecked failure no step of the command maps — a stream that
        // throws something other than an IOException — must still collapse
        // to one fixed code at exit 5 rather than a stack trace.
        val failing =
            object : InputStream() {
                override fun read(): Int = throw IllegalStateException("unexpected stream failure")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw IllegalStateException("unexpected stream failure")
            }

        val status =
            DraftCommand.run(
                arrayOf("generate", "--allow-model"),
                queueOnlyEnv(queue),
                failing,
                PrintStream(stdoutBytes, true, "UTF-8"),
                PrintStream(stderrBytes, true, "UTF-8"),
                generator.seam,
            )

        assertEquals(DraftCommand.EXIT_QUEUE_ERROR, status)
        assertEquals("queue_error\n", stderrBytes.toString("UTF-8"))
        assertEquals("", stdoutBytes.toString("UTF-8"))
        assertTrue(generator.attempts.isEmpty())
    }

    @Test
    fun theProductionPathReadsTheModelSettingsFromTheEnvironment() {
        assumePosix()
        val queue = tempDir.resolve("queue")

        // Only the queue directory is set: the production path reaches the
        // configuration, finds the model settings missing, and reports the
        // one configuration code — with the queue already validated and no
        // artifact behind.
        val (status, outputs) = executeProduction(listOf("generate", "--allow-model"), queueOnlyEnv(queue))

        assertEquals(DraftCommand.EXIT_INVALID_CONFIGURATION, status)
        assertEquals("invalid_configuration\n", outputs.second)
        assertEquals("", outputs.first)
        assertEquals(listOf("approved", "pending"), entryNames(queue))
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    @Test
    fun failureOutputCarriesOnlyTheCodeNeverTheConfiguration() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val generator = RecordingGenerator().apply { thrown = DraftConfigurationException() }

        val (_, status, outputs) = execute(listOf("generate", "--allow-model"), modelEnv(queue, 1), generator = generator)
        val (stdout, stderr) = outputs

        assertEquals(DraftCommand.EXIT_INVALID_CONFIGURATION, status)
        val all = stdout + stderr
        // The configuration values are distinctive; none of them may appear
        // in any output, failure included.
        assertFalse(all.contains(API_KEY))
        assertFalse(all.contains(MODEL_NAME))
        assertFalse(all.contains(PROMPT_TEXT))
        assertEquals("invalid_configuration\n", stderr)
    }

    @Test
    fun theDraftCommandTurnsLibraryLoggingOff() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        val previous = root.level
        try {
            silenceDraftLogging()
            assertFalse(LoggerFactory.getLogger("com.networknt.schema.TypeValidator").isErrorEnabled)
        } finally {
            root.level = previous
        }
    }

    private companion object {
        const val MAX_STDIN_BYTES = 8 * 1024

        const val VALID_REQUEST_JSON = """{"phrase":"привет","sourceLanguage":"ru","targetLanguages":["de","en"]}"""

        const val SYNTHETIC_CARD_JSON =
            """{"язык":"русский","смысл":"Это выражение означает полное согласие.","аналоги":[["да","конечно"]],"культурный_код":"разговорная речь"}"""

        const val MODEL_NAME = "secret-test-model"
        const val API_KEY = "secret-bearer-key"
        const val PROMPT_TEXT = "secret prompt text"

        val PROVENANCE = DraftProvenance("test-runtime", MODEL_NAME, "v1")
    }
}
