package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.knowledge.StoredLookupRequest
import app.phrasematch.knowledge.StoredLookupResult
import app.phrasematch.knowledge.StoredLookupService
import java.util.UUID
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * #151: the sense-navigation read route — `GET
 * /api/v2/senses/{senseId}?targetLanguage=de`.
 *
 * The route answers one exact sense with its stored, ranked counterpart
 * projection ([app.phrasematch.knowledge.CounterpartProjection], validated
 * by `contract/mvp/counterpart-projection.schema.json`). Navigation is by
 * sense id alone: following a counterpart means requesting the sense id the
 * previous projection named, and that sense's *own* outgoing assertions
 * decide the next projection — nothing here infers a reverse edge or
 * reuses the previous one.
 *
 * Failures are answered as envelopes returned from the handler — the
 * [PrincipalDataController] convention for routes outside the scoped
 * [ApiErrorHandler]'s advice — and every parameter verdict comes before any
 * storage read:
 *
 * - a missing, blank, or unapproved `targetLanguage` is `400
 *   invalid_request`: the MVP's target pair is the fixed `de, en` selection
 *   V1's card contract already pins, and a language outside it is not a
 *   filter this projection can answer;
 * - a well-formed request for a sense no row carries is `404 not_found`; a
 *   stored sense whose approved assertions hold no counterpart in the
 *   requested language is `200` with an empty counterpart array — the walk
 *   ran and found nothing, which is an answer, not a missing resource.
 *
 * The success response is the projection document itself; its counterpart
 * array's order is the served rank.
 */
@RestController
@RequestMapping("/api/v2/senses")
class KnowledgeController(private val storedLookup: StoredLookupService) {

    @GetMapping("/{senseId}")
    fun getSense(
        @PathVariable senseId: UUID,
        @RequestParam(name = "targetLanguage", required = false) targetLanguage: String?,
    ): ResponseEntity<String> {
        // The parameter verdicts come before any storage read.
        val language = targetLanguage?.trim()
        if (language.isNullOrEmpty()) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, "a sense navigation must state its targetLanguage")
        }
        if (language !in APPROVED_TARGET_LANGUAGES) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the approved target languages are ${APPROVED_TARGET_LANGUAGES.joinToString(" and ")}, got: \"${clipMessage(language)}\"",
            )
        }

        return when (
            val result = storedLookup.find(StoredLookupRequest(senseId, language))
        ) {
            is StoredLookupResult.Found -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(result.projection))

            StoredLookupResult.NotFound -> apiErrorEnvelope(
                ApiErrorCode.NOT_FOUND,
                "no stored sense is filed under the id \"$senseId\"",
            )
        }
    }

    private companion object {
        /** The MVP's fixed target pair — V1's card contract already pins de and en. */
        val APPROVED_TARGET_LANGUAGES = listOf("de", "en")
    }
}