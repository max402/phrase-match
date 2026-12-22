package app.phrasematch.provider.live

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.RequestValidator
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.JsonParser
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.UUID

/**
 * The explicit owner draft command (#90): the one entry point that decides
 * *when* a model request happens and *when* its artifact is approved. The
 * application entry point dispatches a leading `draft` argument here before
 * Spring starts, and nothing else on the draft path runs on its own — no
 * HTTP route, no scheduled job — so a model request exists only because the
 * owner invoked `draft generate --allow-model` with a request on stdin, and
 * an artifact leaves the queue only through `draft approve <id>`.
 *
 * ## What the command accepts
 *
 * [run] takes `args` excluding the `draft` word itself and accepts exactly
 * two invocations:
 *
 * - `generate --allow-model` — one bounded attempt through [generate] for one
 *   strict `LookupRequest` JSON object read from stdin, under an 8 KiB byte
 *   cap. Malformed JSON, duplicate fields, trailing tokens, invalid UTF-8,
 *   and requests [RequestValidator] refuses are all `invalid_input` — and
 *   each is decided before any queue, configuration, or model work happens,
 *   so a refused input never costs a model attempt (AC2).
 * - `approve <canonical-lowercase-uuid>` — one direct call to the queue's
 *   [DraftReviewQueue.approve]: no model settings are read and no database
 *   is touched, so approval works with every `PHRASEMATCH_DRAFT_*` model
 *   setting unset (AC4).
 *
 * Anything else — a missing flag, a trailing token, an uppercase or
 * mis-shaped id, an unknown subcommand — is `invalid_usage` (exit 2) before
 * stdin is read.
 *
 * ## The order, and what it guarantees
 *
 * Usage first, then the stdin request, then `PHRASEMATCH_DRAFT_QUEUE_DIR`
 * and [DraftReviewQueue.validate], then — for generate only — the draft
 * model configuration and the adapter. The queue is validated *before* the
 * adapter runs, so an unsafe queue fails before any generation can start,
 * and a [DraftResult.Success] is enqueued with
 * [DraftReviewQueue.enqueue]; the pending id is printed only after the store
 * reports success (AC3), so a failed enqueue prints nothing.
 *
 * ## The report, and its redaction
 *
 * Success prints exactly one JSON line to stdout —
 * `{"draftId":"…","status":"pending"|"approved"}` — and nothing else. Every
 * failure writes exactly one code line to stderr and leaves stdout empty:
 * `invalid_usage` or `invalid_input` (exit 2), `invalid_configuration`
 * (exit 3), a lowercase [DraftFailureCode] (exit 4), or `queue_error`
 * (exit 5). Only those fixed codes reach the streams, so the endpoint, the
 * bearer key, the prompt, and the card text never ride out through the
 * command's output. The rule holds for failures no step foresees, too: an
 * unexpected exception from the model attempt — the adapter's transport
 * rejecting a configured key above U+00FF, or a decoder failure it
 * rethrows — is reported as `unavailable` (exit 4), a stdin that fails
 * mid-read as `invalid_input` (exit 2), and whatever still escapes the
 * command as `queue_error` (exit 5); the exception and its message never
 * print.
 */
internal object DraftCommand {

    /**
     * Runs one command. [args] excludes the `draft` word; the production
     * generate path builds a [FlashNextDraftAdapter] from [environment] and
     * invokes it through the [generate] seam below.
     */
    fun run(
        args: Array<String>,
        environment: Map<String, String>,
        stdin: InputStream,
        stdout: PrintStream,
        stderr: PrintStream,
    ): Int = run(args, environment, stdin, stdout, stderr) { request ->
        FlashNextDraftAdapter(DraftConfig.fromEnvironment(environment)).generate(request)
    }

    /**
     * [run] with the model attempt injectable: the production entry point
     * above passes the configured adapter, and a test replaces the whole
     * attempt — configuration reading, transport included — with a recorded
     * generator, so ordering, status, exit codes, and redaction are provable
     * without a model.
     */
    internal fun run(
        args: Array<String>,
        environment: Map<String, String>,
        stdin: InputStream,
        stdout: PrintStream,
        stderr: PrintStream,
        generate: (LookupRequest) -> DraftResult,
    ): Int =
        try {
            execute(args, environment, stdin, stdout, generate)
        } catch (failure: CommandFailure) {
            stderr.println(failure.code)
            stderr.flush()
            failure.exit
        } catch (@Suppress("SwallowedException") unexpected: Exception) {
            // Every failure execute can foresee is already a CommandFailure
            // with its fixed code; whatever still escapes here — an
            // unexpected exception from the queue work, the only part not
            // guarded step by step — collapses to the one code this layer
            // owns. The exception and its message never print, so nothing
            // riding out through an unexpected stack trace can carry the
            // endpoint, the key, or the prompt.
            stderr.println(QUEUE_ERROR)
            stderr.flush()
            EXIT_QUEUE_ERROR
        }

    // ── the command itself ──────────────────────────────────────────────────

    private fun execute(
        args: Array<String>,
        environment: Map<String, String>,
        stdin: InputStream,
        stdout: PrintStream,
        generate: (LookupRequest) -> DraftResult,
    ): Int {
        val usage = parseUsage(args)

        return when (usage.command) {
            Command.GENERATE -> {
                // The request is judged before the queue, the configuration,
                // and the model, so a malformed or invalid input costs none
                // of them (AC2).
                val request = readRequest(stdin)
                val queue = queueFrom(environment)
                try {
                    queue.validate()
                } catch (@Suppress("SwallowedException") unusable: DraftQueueException) {
                    throw CommandFailure(QUEUE_ERROR, EXIT_QUEUE_ERROR)
                }
                val result =
                    try {
                        generate(request)
                    } catch (@Suppress("SwallowedException") badConfig: DraftConfigurationException) {
                        throw CommandFailure(INVALID_CONFIGURATION, EXIT_INVALID_CONFIGURATION)
                    } catch (@Suppress("SwallowedException") unexpected: Exception) {
                        // The adapter documents that an unexpected decoder
                        // failure propagates, and the JDK transport rejects a
                        // header value above U+00FF — a configured API key
                        // with such characters throws with the whole
                        // `Bearer <key>` value in its message. Neither may
                        // reach the streams: an attempt that ended in an
                        // unexpected exception is one the endpoint never
                        // served, so it reports the adapter's own
                        // `unavailable` code, never the exception.
                        throw CommandFailure(DraftFailureCode.UNAVAILABLE.name.lowercase(), EXIT_ADAPTER_FAILURE)
                    }
                when (result) {
                    is DraftResult.Failed -> throw CommandFailure(result.code.name.lowercase(), EXIT_ADAPTER_FAILURE)
                    is DraftResult.Success -> {
                        val id =
                            try {
                                queue.enqueue(request, result)
                            } catch (@Suppress("SwallowedException") failedStore: DraftQueueException) {
                                throw CommandFailure(QUEUE_ERROR, EXIT_QUEUE_ERROR)
                            }
                        report(stdout, id.toString(), STATUS_PENDING)
                        EXIT_SUCCESS
                    }
                }
            }
            Command.APPROVE -> {
                // Approval is the queue and nothing else: no model settings
                // are read and no database is touched (AC4).
                val queue = queueFrom(environment)
                try {
                    queue.validate()
                    queue.approve(UUID.fromString(usage.argument))
                } catch (@Suppress("SwallowedException") failedQueue: DraftQueueException) {
                    throw CommandFailure(QUEUE_ERROR, EXIT_QUEUE_ERROR)
                }
                report(stdout, usage.argument, STATUS_APPROVED)
                EXIT_SUCCESS
            }
        }
    }

    /**
     * The exact two invocations and nothing else: `generate --allow-model`
     * and `approve <canonical-lowercase-uuid>`. A trailing token, a missing
     * flag, an uppercase id, or an unknown subcommand is `invalid_usage`,
     * decided before stdin is even read.
     */
    private fun parseUsage(args: Array<String>): Usage =
        when {
            args.size == 2 && args[0] == "generate" && args[1] == ALLOW_MODEL_FLAG -> Usage(Command.GENERATE, "")
            args.size == 2 && args[0] == "approve" && CANONICAL_LOWER_UUID.matches(args[1]) -> Usage(Command.APPROVE, args[1])
            else -> throw CommandFailure(INVALID_USAGE, EXIT_INVALID_USAGE)
        }

    // ── the stdin request ───────────────────────────────────────────────────

    /**
     * Reads one strict `LookupRequest` JSON object from [stdin] under the
     * 8 KiB byte cap: reading stops at the cap itself, so an oversized input
     * is `invalid_input` without the whole stream ever being consumed, and
     * exactly 8 KiB is accepted. The bytes must be strict UTF-8, the object
     * must carry exactly the contract's fields — duplicate fields, trailing
     * tokens, unknown properties, wrong types, and padded enum labels are
     * all refusals — and [RequestValidator] must accept the result, before
     * any queue, configuration, or model work runs (AC2).
     */
    private fun readRequest(stdin: InputStream): LookupRequest {
        // A stdin that fails mid-read is an input failure like any other:
        // the request never arrived complete, and the code — not the
        // stream's exception — is the whole report.
        val bytes =
            try {
                readCapped(stdin)
            } catch (@Suppress("SwallowedException") brokenStream: IOException) {
                throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
            }
        val text =
            try {
                STRICT_UTF_8.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (@Suppress("SwallowedException") malformed: CharacterCodingException) {
                throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
            }
        val request =
            try {
                // The explicit type argument pins the read: `with` hands back
                // the raw reader, and the contract rules — unknown properties,
                // wrong types, exact enum labels, trailing tokens — stay the
                // mapper's, while duplicate fields become a refusal as well.
                DomainJson.mapper
                    .readerFor(LookupRequest::class.java)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readValue<LookupRequest?>(text) ?: throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
            } catch (@Suppress("SwallowedException") malformed: JacksonException) {
                throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
            }
        if (RequestValidator.validate(request) !is RequestValidator.Result.Valid) {
            throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
        }
        return request
    }

    /**
     * Reads stdin up to [MAX_INPUT_BYTES] itself plus one probe byte: the
     * probe is what makes the cap a byte cap rather than a guess, so an
     * input one byte over the limit is refused and an input of exactly the
     * limit is accepted.
     */
    private fun readCapped(stdin: InputStream): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(CHUNK_SIZE)
        while (buffer.size() <= MAX_INPUT_BYTES) {
            val read = stdin.read(chunk, 0, minOf(chunk.size, MAX_INPUT_BYTES + 1 - buffer.size()))
            if (read < 0) break
            buffer.write(chunk, 0, read)
            if (buffer.size() > MAX_INPUT_BYTES) {
                throw CommandFailure(INVALID_INPUT, EXIT_INVALID_INPUT)
            }
        }
        return buffer.toByteArray()
    }

    // ── the queue ───────────────────────────────────────────────────────────

    /**
     * The configured queue: `PHRASEMATCH_DRAFT_QUEUE_DIR` is required and
     * must name a path; the queue's own checks (absolute, outside the
     * checkout, under the invoking account's control, private) run in
     * [DraftReviewQueue.validate], which the callers run before the adapter.
     * A missing setting, an unusable path, or a failed validation is one
     * `queue_error` (exit 5) — which check failed is deliberately not
     * reportable, exactly as the queue's own exception keeps it.
     */
    private fun queueFrom(environment: Map<String, String>): DraftReviewQueue {
        val configured = environment[QUEUE_DIR_ENV]
        if (configured.isNullOrBlank()) {
            throw CommandFailure(QUEUE_ERROR, EXIT_QUEUE_ERROR)
        }
        val root =
            try {
                Path.of(configured)
            } catch (@Suppress("SwallowedException") unusable: InvalidPathException) {
                throw CommandFailure(QUEUE_ERROR, EXIT_QUEUE_ERROR)
            }
        return DraftReviewQueue(root)
    }

    // ── the report ──────────────────────────────────────────────────────────

    /**
     * The one success line: exactly one JSON object with the pending
     * draft's id or the approved id and its status, and nothing else on
     * stdout (AC3).
     */
    private fun report(stdout: PrintStream, draftId: String, status: String) {
        val line = DomainJson.mapper.createObjectNode().put(FIELD_DRAFT_ID, draftId).put(FIELD_STATUS, status).toString()
        stdout.println(line)
        stdout.flush()
    }

    // ── the failure and the usage shapes ────────────────────────────────────

    /** One fixed code and the exit it carries; the only failure the command reports. */
    private class CommandFailure(val code: String, val exit: Int) : Exception(code)

    private enum class Command {
        GENERATE,
        APPROVE,
    }

    private data class Usage(val command: Command, val argument: String)

    // ── constants ───────────────────────────────────────────────────────────

    /** The environment setting naming the private review queue directory. */
    const val QUEUE_DIR_ENV = "PHRASEMATCH_DRAFT_QUEUE_DIR"

    private const val ALLOW_MODEL_FLAG = "--allow-model"

    /** The exit statuses of the command; exit 1 is never produced here. */
    const val EXIT_SUCCESS = 0
    const val EXIT_INVALID_USAGE = 2
    const val EXIT_INVALID_INPUT = 2
    const val EXIT_INVALID_CONFIGURATION = 3
    const val EXIT_ADAPTER_FAILURE = 4
    const val EXIT_QUEUE_ERROR = 5

    private const val INVALID_USAGE = "invalid_usage"
    private const val INVALID_INPUT = "invalid_input"
    private const val INVALID_CONFIGURATION = "invalid_configuration"
    private const val QUEUE_ERROR = "queue_error"
    private const val STATUS_PENDING = "pending"
    private const val STATUS_APPROVED = "approved"

    private const val FIELD_DRAFT_ID = "draftId"
    private const val FIELD_STATUS = "status"

    /** The stdin request cap: 8 KiB of UTF-8 bytes, the cap itself included. */
    private const val MAX_INPUT_BYTES = 8 * 1024

    private const val CHUNK_SIZE = 4096

    /**
     * The contract's UUID form in lowercase only: the command's id spelling
     * is `canonical-lowercase-uuid`, so an uppercase id is invalid usage
     * rather than something to fold.
     */
    private val CANONICAL_LOWER_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    private val STRICT_UTF_8 =
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
}
