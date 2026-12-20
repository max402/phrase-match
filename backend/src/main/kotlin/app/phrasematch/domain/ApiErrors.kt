package app.phrasematch.domain

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The before-the-stream error envelope (§4): every non-SSE failure — a bad
 * request body, a disallowed origin, a missing card, a stale or absent edit
 * precondition, an oversized or wrong-type body, overload, or a storage
 * failure — answers with exactly this JSON shape and one of these codes.
 * The code carries its own HTTP [status] and default [retryable] behavior,
 * so no route can accidentally promise a retry the contract forbids.
 * "Never include SQL, stack traces, or provider responses in user-facing
 * messages" is the composing task's job; this type only fixes the shape.
 */
data class ApiError(val code: ApiErrorCode, val message: String, val retryable: Boolean) {
    init {
        require(retryable == code.retryable) {
            "code ${code.wireValue} is ${if (code.retryable) "retryable" else "not retryable"}, so retryable=$retryable contradicts it"
        }
        require(message.isNotBlank()) { "message must not be blank" }
        val length = PhraseNormalization.codePointLength(message)
        require(length in 1..MAX_MESSAGE_CODE_POINTS) {
            "message must be 1-$MAX_MESSAGE_CODE_POINTS characters, got $length"
        }
    }

    companion object {
        private const val MAX_MESSAGE_CODE_POINTS = 500
    }
}

/** Envelope codes with their HTTP status and retry behavior from §4's table. */
enum class ApiErrorCode(val wireValue: String, val status: Int, val retryable: Boolean) {
    @JsonProperty("invalid_request")
    INVALID_REQUEST("invalid_request", 400, false),

    // GH-155: the v2 anonymous-session routes answer an absent, unknown, or
    // expired credential with this code — the envelope's 401, which the v1
    // §4 table never needed because v1 has no authenticated route.
    @JsonProperty("unauthorized")
    UNAUTHORIZED("unauthorized", 401, false),

    @JsonProperty("forbidden_origin")
    FORBIDDEN_ORIGIN("forbidden_origin", 403, false),

    @JsonProperty("not_found")
    NOT_FOUND("not_found", 404, false),

    @JsonProperty("stale_revision")
    STALE_REVISION("stale_revision", 412, false),

    @JsonProperty("payload_too_large")
    PAYLOAD_TOO_LARGE("payload_too_large", 413, false),

    @JsonProperty("unsupported_media_type")
    UNSUPPORTED_MEDIA_TYPE("unsupported_media_type", 415, false),

    @JsonProperty("precondition_required")
    PRECONDITION_REQUIRED("precondition_required", 428, false),

    @JsonProperty("busy")
    BUSY("busy", 503, true),

    @JsonProperty("storage_failure")
    STORAGE_FAILURE("storage_failure", 503, true),
    ;
}
