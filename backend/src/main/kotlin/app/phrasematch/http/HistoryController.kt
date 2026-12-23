package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.storage.CardLibrary
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /history?limit=20&before=<id>` (§4): the completed-lookup history as
 * cursor-paged JSON, sorted id descending, with an exclusive `before` cursor
 * and an explicit `nextBefore: null` at the end.
 *
 * The query values are parsed here rather than bound to `Long` so the
 * rejection of a wrong type is this contract's — one `invalid_request`
 * envelope for a non-decimal or out-of-range `limit` or `before` — and the
 * ids and cursor travel as decimal strings end to end
 * ([app.phrasematch.domain.HistoryItem] and
 * [app.phrasematch.domain.HistoryPage] pin that), so a bigint above 2^53-1
 * reaches a JavaScript client without passing through a binary float.
 *
 * T-008's general request guard for the api/v1 route tree applies to this
 * route once it lands; nothing here duplicates it.
 *
 * **Who may read (GH-163).** This is the *unscoped* history: [CardLibrary]'s
 * page carries every completed lookup the installation recorded, including
 * #156's legacy rows that name no principal, so it is installation-local data
 * rather than the caller's own. [AdminAccessFilter] applies the deployment's
 * mode to this route before it is reached — open in
 * [app.phrasematch.identity.DevelopmentMode.POC], where one owner's machine is
 * the whole audience, and administrator-only in
 * [app.phrasematch.identity.DevelopmentMode.SHARED], where one account reading
 * another's lookups is exactly what the shared deployment must not do. An
 * ordinary account's own history is `GET /api/v2/history`, which #156 already
 * scopes to the caller; nothing here duplicates the check, and a refused read
 * reports nothing at all.
 */
@RestController
@RequestMapping("/api/v1/history")
class HistoryController(private val history: CardLibrary) {

    @GetMapping
    fun getHistory(
        @RequestParam(name = "limit", required = false) limit: String?,
        @RequestParam(name = "before", required = false) before: String?,
    ): ResponseEntity<String> {
        // The default is applied here rather than through the binding's
        // `defaultValue`: an explicitly empty `limit=` is malformed input,
        // not an absent parameter, and §4's range check should see it.
        val limitValue = if (limit == null) DEFAULT_LIMIT else parseLimit(limit)
        val beforeValue = before?.let { parseCursor(it) }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(history.pageHistory(limitValue, beforeValue)))
    }

    /** §4: default limit 20, range 1–100; anything else is invalid input. */
    private fun parseLimit(limit: String): Int {
        val value = DECIMAL.matchEntire(limit)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw invalid("limit must be a whole number from ${CardLibrary.MIN_HISTORY_LIMIT} to ${CardLibrary.MAX_HISTORY_LIMIT}, got: ${clipMessage(limit)}")
        if (value !in CardLibrary.MIN_HISTORY_LIMIT..CardLibrary.MAX_HISTORY_LIMIT) {
            throw invalid("limit must be a whole number from ${CardLibrary.MIN_HISTORY_LIMIT} to ${CardLibrary.MAX_HISTORY_LIMIT}, got: ${clipMessage(limit)}")
        }
        return value
    }

    /** The exclusive cursor: one decimal bigint id, exactly as the wire spells it. */
    private fun parseCursor(before: String): Long =
        DECIMAL.matchEntire(before)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw invalid("before must be a decimal history id, got: ${clipMessage(before)}")

    private fun invalid(message: String) = ApiException(ApiErrorCode.INVALID_REQUEST, message)

    private companion object {
        val DECIMAL = Regex("([0-9]+)")
        const val DEFAULT_LIMIT = CardLibrary.DEFAULT_HISTORY_LIMIT
    }
}
