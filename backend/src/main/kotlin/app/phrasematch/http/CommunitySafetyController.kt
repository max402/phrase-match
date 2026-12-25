package app.phrasematch.http

import app.phrasematch.community.NotAnAccountException
import app.phrasematch.community.ReportResult
import app.phrasematch.community.ReportReason
import app.phrasematch.community.ReportTarget
import app.phrasematch.community.ReportTargetType
import app.phrasematch.community.ReportingService
import app.phrasematch.community.UnknownTargetException
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import org.springframework.dao.DataAccessException
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * #162: the reporting routes — `POST /api/v1/reports` — under `/api/v1`
 * like the rest of the authenticated surface and behind the same
 * [ApiRequestGuard] registration as every other API route.
 *
 * The conventions are the community routes' ([CommunityController],
 * [ProposalController]): the principal is bound from the
 * `Authorization: Bearer <credential>` header and resolved through
 * [SessionService.resolve]; failures are answered as envelopes returned
 * from the handlers — an absent header, a wrong scheme, an unknown
 * credential, an expired session, and a resolved principal that
 * `google_accounts` does not carry all answer the same 401
 * `unauthorized`, before the body is read; an id no stored comment or
 * sense carries is `404 not_found`; a body this route cannot read, an
 * unknown `targetType` or `reason`, and an unknown property are `400
 * invalid_request`; and a storage or transaction failure is the retryable
 * `503 storage_failure` with the fixed message the other routes return.
 * Accepted terms are not required: reporting is signed-in only, so no
 * `terms_required` verdict belongs to this route.
 *
 * A new report answers `201` with `{reportId, status}`; the same account
 * reporting the same target again answers `200` with the stored row's
 * `{reportId, status}`, whatever the second reason is, and stores nothing.
 */
@RestController
@RequestMapping("/api/v1/reports")
class CommunitySafetyController(
    private val sessions: SessionService,
    private val reports: ReportingService,
) {

    /**
     * Files the caller's report and answers 201 with the stored row, or
     * 200 with the stored row a repeat answers. The body is
     * `{"targetType": "comment"|"sense", "targetId": "…", "reason":
     * "spam"|"abuse"|"other"}` — three strings' worth of fields, no other
     * property ([DomainJson]'s strict rules refuse the rest); the service
     * gates on the account and answers the stored fact.
     */
    @PostMapping
    fun report(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        refuseNonAccount(principal)?.let { return it }
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val request = try {
            // The JSON literal `null` reads as no object at all, so it is refused here too.
            requireNotNull(DomainJson.mapper.readValue(body, ReportRequest::class.java)) { "the body is null" }
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"targetType\": …, \"targetId\": …, " +
                    "\"reason\": …} document: ${clipMessage(failure.message)}",
            )
        }
        val target = ReportTargetType.entries
            .firstOrNull { it.wireValue == request.targetType }
            ?.let { ReportTarget(it, request.targetId) }
            ?: return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "\"${clipMessage(request.targetType)}\" is not a report target; " +
                    "expected one of ${ReportTargetType.entries.joinToString { it.wireValue }}",
            )
        val reason = ReportReason.entries.firstOrNull { it.wireValue == request.reason }
            ?: return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "\"${clipMessage(request.reason)}\" is not a report reason; " +
                    "expected one of ${ReportReason.entries.joinToString { it.wireValue }}",
            )
        val result = try {
            reports.report(principal, target, reason)
        } catch (failure: NotAnAccountException) {
            return unauthorized()
        } catch (failure: UnknownTargetException) {
            return notFound("no stored ${request.targetType} is filed under the id \"${request.targetId}\"")
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return when (result) {
            is ReportResult.Created -> ResponseEntity
                .status(201)
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(ReportResponse(result.report.id, result.report.status)))
            is ReportResult.Existing -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(ReportResponse(result.report.id, result.report.status)))
        }
    }

    /**
     * The caller's resolved principal, or `null` for every refusal — the
     * same single 401 convention [CommunityController] pins.
     */
    private fun principalOf(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    /**
     * A resolved non-account principal is the same 401 as an unknown
     * credential, answered before Content-Type or JSON so a missing or
     * unreadable body cannot turn that refusal into a 400 or 415. The same
     * order [ProposalController] uses for its body.
     */
    private fun refuseNonAccount(principal: SessionPrincipal): ResponseEntity<String>? =
        try {
            reports.requireAccount(principal)
            null
        } catch (failure: NotAnAccountException) {
            unauthorized()
        } catch (failure: DataAccessException) {
            storageFailure()
        } catch (failure: TransactionException) {
            storageFailure()
        }

    /** The write refusal for an absent credential or a non-account session. */
    private fun unauthorized() = apiErrorEnvelope(
        ApiErrorCode.UNAUTHORIZED,
        "this route needs an account session credential in the Authorization: Bearer header",
    )

    private fun notFound(message: String) = apiErrorEnvelope(ApiErrorCode.NOT_FOUND, message)

    /** The storage verdict, worded as [ApiErrorHandler] words it for the other routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A concrete JSON media type — the same check [ProposalController]
     * makes of its bodies; a missing or unparseable Content-Type is as
     * unsupported as a wrong one.
     */
    private fun isConcreteJson(contentType: String?): Boolean {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (failure: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        return parsed != null &&
            parsed.isConcrete &&
            parsed.type.equals("application", ignoreCase = true) &&
            (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
    }

    /**
     * The report route's body: the three fields the contract names, nothing
     * else. `targetId` is text because the two target kinds do not share an
     * id shape — a comment is named by its decimal cursor, a sense by its
     * dashed UUID — so the id is the opaque wire text the store reads
     * against the target's own table.
     */
    private data class ReportRequest(
        val targetType: String,
        val targetId: String,
        val reason: String,
    )

    /** The report route's answer: the stored row's id and status, both verdicts. */
    private data class ReportResponse(val reportId: Long, val status: String)

    private companion object {
        private const val BEARER_PREFIX = "Bearer "
    }
}