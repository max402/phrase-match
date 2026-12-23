package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.storage.CardEdit
import app.phrasematch.storage.CardEditOutcome
import app.phrasematch.storage.CardLibrary
import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /cards/{id}` and `PUT /cards/{id}` (§4): the card read with its strong
 * ETag, and the revisioned correction.
 *
 * The PUT is the whole §4 precondition contract, and the order below is what
 * makes its failure cases distinguishable:
 *
 * 1. no `If-Match` at all — `428 precondition_required`; a save always states
 *    the revision it read. The verdict is reached before the body is read at
 *    all, so an empty or unreadable body without the header is still a 428;
 * 2. a malformed precondition (weak `W/`, unquoted, wildcard, several tags,
 *    a zero or zero-padded number, or a number wider than a `Long`) — `400
 *    invalid_request`; only the exact strong form `"<revision>"` GET emits —
 *    one quoted, unpadded, positive decimal — parses;
 * 3. a missing card — `404 not_found`;
 * 4. an oversized, non-UTF-8, malformed, or invalid body — `413
 *    payload_too_large` or `400 invalid_request`, decided before the edit is
 *    attempted;
 * 5. a stale revision — `412 stale_revision`, with the card re-read at
 *    conflict so the message can name the revision the editor must reload
 *    (§4: "Re-read the current card on conflict"; §5 step 5: the stale edit
 *    keeps the draft intact and the user saves again deliberately).
 *
 * Validation is the shared JVM domain validation — [DomainJson]'s strict wire
 * rules for the body, [CardContentValidator] for structure, invariants, and
 * the verbatim-source rule (§3) — so a PUT is held to exactly the rules
 * provider output and seed fixtures are held to.
 *
 * T-008's general request guard (loopback origin checks, the body cap as
 * middleware) lands on the api/v1 route tree later; when it does, these
 * routes pick it up from there and nothing here duplicates it. The 32 KiB cap
 * applied below is the part §4 places on the correction body itself, checked
 * before decoding.
 *
 * **Who may save (GH-163).** The `GET` reads published knowledge and is open to
 * every caller §2 admits, in both development modes: reading a card needs no
 * account and needs no administrator. The `PUT` is a direct edit of stored
 * knowledge, and its access rule is the deployment's mode, applied by
 * [AdminAccessFilter] before this controller is reached — in
 * [app.phrasematch.identity.DevelopmentMode.POC] the local installation the
 * route was built for, whose own loopback origin *is* the trust boundary, and in
 * [app.phrasematch.identity.DevelopmentMode.SHARED] an enrolled administrator
 * only. That is why an ordinary account's save in shared mode is answered `401`
 * or `403` rather than with the precondition and body verdicts above: the caller
 * was refused before any of this ran, and the stored card's revision did not
 * move. Nothing here duplicates that check — the §4 contract verdicts below stay
 * this controller's, and they are what an admitted caller can still provoke.
 */
@RestController
@RequestMapping("/api/v1/cards")
class CardController(private val cards: CardLibrary) {

    @GetMapping("/{id}")
    fun getCard(@PathVariable id: UUID): ResponseEntity<String> {
        val card = cards.findCardById(id) ?: throw ApiException(ApiErrorCode.NOT_FOUND, "no card is stored under the id \"$id\"")
        return cardResponse(card)
    }

    @PutMapping("/{id}")
    fun putCard(
        @PathVariable id: UUID,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestHeader(name = "If-Match", required = false) ifMatch: String?,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        requireJsonContentType(contentType)
        // The precondition verdict comes before the body is touched: a save
        // without (or with a malformed) If-Match is rejected without reading
        // or buffering a single body byte, empty bodies included.
        val expectedRevision = parseIfMatch(ifMatch)

        val current = cards.findCardById(id)
            ?: throw ApiException(ApiErrorCode.NOT_FOUND, "no card is stored under the id \"$id\"")

        val content = parseContent(readBody(request))

        val violations = CardContentValidator.validateContent(content)
        if (violations.isNotEmpty()) {
            throw invalid("the card content does not satisfy the contract: ${violations.joinToString("; ")}")
        }
        // §3: an edit carries the stored card's source verbatim — a save is
        // not a chance to re-spell the phrase the card is filed under.
        val editViolations = CardContentValidator.validateEditContent(content, current.content.source)
        if (editViolations.isNotEmpty()) {
            throw invalid("the card content does not match the stored card's source: ${editViolations.joinToString("; ")}")
        }

        return when (
            val outcome = cards.applyRevision(CardEdit(id, expectedRevision, content, Instant.now()))
        ) {
            is CardEditOutcome.Applied -> cardResponse(outcome.card)
            is CardEditOutcome.Stale -> {
                val latest = outcome.current
                    ?: throw ApiException(ApiErrorCode.NOT_FOUND, "no card is stored under the id \"$id\"")
                throw ApiException(
                    ApiErrorCode.STALE_REVISION,
                    "the card has changed since revision $expectedRevision was read; " +
                        "it is now at revision ${latest.revision}. Reload the card and save again to retry.",
                )
            }
            CardEditOutcome.Missing ->
                throw ApiException(ApiErrorCode.NOT_FOUND, "no card is stored under the id \"$id\"")
        }
    }

    /**
     * §4's `unsupported_media_type` check, made here rather than with the
     * mapping's `consumes` so the failure surfaces with a handler method —
     * the scoped [ApiErrorHandler] then answers it with the envelope instead
     * of the container's empty-bodied default. A missing or unparseable
     * Content-Type is as unsupported as a wrong one, and so is a wildcard:
     * only a concrete JSON media type — `application/json` or a structured
     * `application/<subtype>+json` — is accepted, with any parameters (a
     * charset, say) ignored. Concreteness is [MediaType.isConcrete], which
     * also rejects a wildcard subtype wearing the `+json` suffix: the
     * wildcard `*+json` merely *might* be JSON, and a media type that might
     * be anything is not a concrete JSON type (review round 2).
     */
    private fun requireJsonContentType(contentType: String?) {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (failure: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        val concreteJson =
            parsed != null &&
                parsed.isConcrete &&
                parsed.type.equals("application", ignoreCase = true) &&
                (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
        if (!concreteJson) {
            throw ApiException(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
    }

    /**
     * The exact strong entity tag §4 requires: the whole header value is one
     * quoted positive decimal, `"<revision>"`, spelled exactly as the GET's
     * ETag spells it. A weak tag, a wildcard, a list, an unquoted number, or
     * padding is a malformed precondition, not a typo to forgive; so are a
     * zero revision (the schema starts revisions at 1) and zero padding
     * (`"01"` is not what GET emitted for revision 1); a decimal too wide for
     * a `Long` revision is malformed too.
     */
    private fun parseIfMatch(ifMatch: String?): Long {
        if (ifMatch == null) {
            throw ApiException(
                ApiErrorCode.PRECONDITION_REQUIRED,
                "a correction must carry the strong If-Match: \"<revision>\" header that GET returned",
            )
        }
        val tag = STRONG_REVISION_ETAG.matchEntire(ifMatch)
            ?: throw invalid("If-Match must be the exact strong entity tag \"<revision>\" that GET returned — one quoted, unpadded, positive decimal, got: ${clipMessage(ifMatch)}")
        val revision = tag.groupValues[1].toLongOrNull()
            ?: throw invalid("the If-Match revision is not a number this contract can hold, got: ${clipMessage(ifMatch)}")
        return revision
    }

    /**
     * §4's 32 KiB cap, enforced on the raw request bytes before any decoding.
     *
     * The body is read straight off the request's input stream, at most
     * `MAX_BODY_BYTES + 1` bytes, so the cap holds with or without a
     * `Content-Length` header — a chunked request, or one whose declared
     * length is absent or lying, is still bounded, and an oversized body is
     * never fully buffered. A declared length above the cap short-circuits
     * without reading at all; the bounded read is the verdict when the header
     * cannot be trusted. The bytes are then decoded as UTF-8 strictly: a
     * malformed sequence is an `invalid_request`, not a replacement character
     * smuggled into a stored document.
     */
    private fun readBody(request: HttpServletRequest): String {
        if (request.contentLengthLong > MAX_BODY_BYTES) {
            throw payloadTooLarge()
        }
        val bytes = ByteArray(MAX_BODY_BYTES + 1)
        var total = 0
        val stream = request.inputStream
        while (total < bytes.size) {
            val read = stream.read(bytes, total, bytes.size - total)
            if (read < 0) break
            total += read
        }
        if (total > MAX_BODY_BYTES) {
            throw payloadTooLarge()
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 0, total))
                .toString()
        } catch (failure: CharacterCodingException) {
            throw invalid("the request body is not valid UTF-8 text")
        }
    }

    private fun parseContent(body: String): CardContent =
        try {
            DomainJson.mapper.readValue(body, CardContent::class.java)
        } catch (failure: Exception) {
            throw invalid("the request body is not one valid CardContent document: ${clipMessage(failure.message)}")
        }

    private fun invalid(message: String) = ApiException(ApiErrorCode.INVALID_REQUEST, message)

    private fun payloadTooLarge() = ApiException(
        ApiErrorCode.PAYLOAD_TOO_LARGE,
        "a card document is limited to $MAX_BODY_BYTES bytes",
    )

    private companion object {
        /** §4 caps request bodies at 32 KiB before decoding. */
        const val MAX_BODY_BYTES = 32 * 1024

        /** One quoted, unpadded, positive decimal — exactly what GET emits. */
        val STRONG_REVISION_ETAG = Regex("\"([1-9][0-9]*)\"")
    }
}

/** The §4 card response: the [Card] document plus its strong `ETag: "<revision>"`. */
internal fun cardResponse(card: Card): ResponseEntity<String> =
    ResponseEntity
        .ok()
        .contentType(MediaType.APPLICATION_JSON)
        .header("ETag", etagFor(card.revision))
        .body(wireBody(card))

/** The §4 strong ETag form: the revision as one quoted decimal. */
internal fun etagFor(revision: Long): String = "\"$revision\""
