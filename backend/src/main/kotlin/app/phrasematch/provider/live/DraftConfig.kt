package app.phrasematch.provider.live

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * The one configuration failure of the draft path (T-018): a missing setting,
 * an invalid setting, or an unreadable prompt file all surface as this
 * exception, so a caller — and any log line — learns that the draft
 * configuration is wrong without learning *which* input was wrong or *why*.
 * The message is fixed and the cause is deliberately absent: wrapping the
 * underlying [URISyntaxException], [IOException], or
 * [CharacterCodingException] would carry the offending value — the LAN
 * endpoint, the prompt bytes, the key — back out through the exception chain.
 */
internal class DraftConfigurationException : Exception("Invalid draft configuration.")

/**
 * The validated draft configuration (D1, T-018): the completions endpoint,
 * the model name, the external system prompt and its version, and the bearer
 * key. [fromEnvironment] is the only producer the draft path uses — it
 * validates every setting and reads the prompt file before a transport
 * exists, so a [DraftConfigurationException] there is the complete failure
 * report (AC1).
 *
 * [toString] is redacted on purpose (AC4): the key, the endpoint, the model,
 * the prompt version, and the prompt text itself are all configuration the
 * private wiki keeps out of this repository, so the string representation
 * carries only the prompt's UTF-8 byte length and no input value.
 */
internal class DraftConfig(
    val completionsUri: URI,
    val model: String,
    val prompt: String,
    val promptVersion: String,
    val apiKey: String,
) {
    override fun toString(): String = "DraftConfig(promptBytes=${prompt.toByteArray(Charsets.UTF_8).size}, inputs redacted)"

    companion object {
        private const val BASE_URL_ENV = "PHRASEMATCH_DRAFT_BASE_URL"
        private const val MODEL_ENV = "PHRASEMATCH_DRAFT_MODEL"
        private const val PROMPT_FILE_ENV = "PHRASEMATCH_DRAFT_PROMPT_FILE"
        private const val PROMPT_VERSION_ENV = "PHRASEMATCH_DRAFT_PROMPT_VERSION"
        private const val API_KEY_ENV = "PHRASEMATCH_DRAFT_API_KEY"

        /** The path appended to the configured raw path to reach the endpoint. */
        private const val COMPLETIONS_PATH = "/chat/completions"

        /**
         * The largest prompt the draft path accepts, in UTF-8 bytes. Reading
         * stops here: a prompt whose bytes run past 65,537 cannot fit the
         * 65,536-byte request body with any user message at all, so it is a
         * configuration failure rather than something to trim (AC3).
         */
        private const val MAX_PROMPT_BYTES = 65_537

        /**
         * Validates the five required settings and reads the external prompt.
         * Every failure — missing, blank, malformed, unreadable, oversized —
         * throws [DraftConfigurationException] with its fixed message and no
         * cause; the environment values never appear in it.
         */
        fun fromEnvironment(environment: Map<String, String>): DraftConfig {
            val baseUrl = required(environment, BASE_URL_ENV)
            val model = required(environment, MODEL_ENV)
            val promptFile = required(environment, PROMPT_FILE_ENV)
            val promptVersion = required(environment, PROMPT_VERSION_ENV)
            val apiKey = required(environment, API_KEY_ENV)

            if (apiKey.any { it.isWhitespace() || it.isISOControl() }) {
                throw DraftConfigurationException()
            }

            return DraftConfig(
                completionsUri = completionsUri(baseUrl),
                model = model,
                prompt = readPrompt(promptFile),
                promptVersion = promptVersion,
                apiKey = apiKey,
            )
        }

        private fun required(environment: Map<String, String>, name: String): String {
            val value = environment[name]
            if (value.isNullOrBlank()) {
                throw DraftConfigurationException()
            }
            return value
        }

        /**
         * The configured base URL as an absolute HTTP(S) URI with a host and
         * an explicit port and without credentials, query, or fragment; the
         * result is that same URL with its trailing slashes stripped and
         * [COMPLETIONS_PATH] appended. The raw path is preserved exactly as
         * written — no re-encoding, no case folding — so what the environment
         * pins is what the transport receives (the example in T-018:
         * `http://127.0.0.1:18080/v1/` yields
         * `http://127.0.0.1:18080/v1/chat/completions`).
         */
        private fun completionsUri(baseUrl: String): URI {
            val uri = parse(baseUrl)
            // URI scheme names are case-insensitive (RFC 3986), and java.net.URI
            // keeps the case as written, so the comparison folds it. The port
            // must be present and a real one — java.net.URI accepts any integer
            // after the colon at parse time — so the 1..65,535 range the
            // backend's authority parsing enforces (ApiRequestGuard) is checked
            // here rather than left to the transport to discover.
            val scheme = uri.scheme?.lowercase()
            if ((scheme != "http" && scheme != "https") || uri.host == null || uri.port !in 1..65_535) {
                throw DraftConfigurationException()
            }
            if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                throw DraftConfigurationException()
            }
            // The raw string is trimmed and appended, never re-rendered from
            // parts, so percent-escapes and case in the raw path survive.
            val completions = parse(baseUrl.trimEnd('/') + COMPLETIONS_PATH)
            // The append lands in the path only while nothing in the raw URL
            // (an empty trailing fragment, for instance) redirects it; the
            // raw-path equality proves that here. Comparing raw strings keeps
            // the preserved path and the appended one identical by
            // construction — no decoding or re-encoding between them.
            val expectedPath = (uri.rawPath ?: "").trimEnd('/') + COMPLETIONS_PATH
            if (completions.rawQuery != null || completions.rawFragment != null || completions.rawPath != expectedPath) {
                throw DraftConfigurationException()
            }
            return completions
        }

        /**
         * Reads [path] — an absolute path outside the repository — as strict
         * UTF-8 and returns its exact text: bytes are preserved, nothing is
         * trimmed or normalized. Invalid UTF-8 is rejected rather than
         * replaced; reading stops at [MAX_PROMPT_BYTES] itself, and the file's
         * own size then decides whether a full read means exactly the limit
         * (accepted) or an overflow (rejected), so an oversized prompt is a
         * configuration failure without byte 65,538 ever being read and the
         * whole file ever being decoded (AC3).
         */
        private fun readPrompt(path: String): String {
            val file = File(path)
            if (!file.isAbsolute) {
                throw DraftConfigurationException()
            }
            val bytes = try {
                file.inputStream().use { it.readNBytes(MAX_PROMPT_BYTES) }
            } catch (io: IOException) {
                throw DraftConfigurationException()
            }
            // A read that filled the cap cannot tell a 65,537-byte prompt from
            // a larger one; the size of the very file that was opened settles
            // it without reading a single further byte.
            if (bytes.size == MAX_PROMPT_BYTES && file.length() > MAX_PROMPT_BYTES) {
                throw DraftConfigurationException()
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val prompt = try {
                decoder.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (malformed: CharacterCodingException) {
                throw DraftConfigurationException()
            }
            if (prompt.isBlank()) {
                throw DraftConfigurationException()
            }
            return prompt
        }

        private fun parse(value: String): URI =
            try {
                URI(value)
            } catch (syntax: URISyntaxException) {
                throw DraftConfigurationException()
            }
    }
}