package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.GoogleAccountExchange
import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import java.time.Instant
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * GH-155: the anonymous session routes — the MVP's first `/api/v2` surface.
 *
 * - `POST /api/v2/sessions/anonymous` issues one anonymous session and
 *   answers 201 with the opaque credential and its expiry. This is the only
 *   moment the credential exists outside the client: the response is its one
 *   and only appearance on the wire.
 * - `GET /api/v2/sessions/current` resolves the presented credential to its
 *   principal. The header convention is `Authorization: Bearer <credential>`;
 *   an absent header, a wrong scheme, an unknown credential, and an expired
 *   session all answer 401 `unauthorized` with one identical envelope, so a
 *   refused caller cannot tell which failure it hit.
 * - `POST /api/v2/sessions/google` (#159) exchanges the caller's session and a
 *   Google ID token for an account session. The credential it returns resolves
 *   through the current route like any other, and its `principalId` is the
 *   account principal the verified subject belongs to.
 *
 * The `/api/v2` tree sits behind the same [ApiRequestGuard] as `/api/v1`:
 * the loopback Host/Origin check and the request-body cap stay a network
 * boundary of their own (the ticket keeps the loopback check "a separate
 * network boundary"), so a disallowed origin is refused before a session is
 * issued, exchanged, or resolved. Session authentication is the credential this
 * controller checks on top of that boundary, not a replacement for it.
 */
@RestController
@RequestMapping("/api/v2/sessions")
class IdentityController(
    private val sessions: SessionService,
    private val googleAccounts: GoogleAccountExchange,
) {

    /** Issues one anonymous session; 201 with the credential, once. */
    @PostMapping("/anonymous")
    fun createAnonymousSession(): ResponseEntity<String> {
        val issued = sessions.createAnonymous()
        return issuedSessionResponse(issued.principalId, issued.credential, issued.expiresAt)
    }

    /**
     * Resolves the presented `Authorization: Bearer` credential, or 401. The
     * `Bearer` scheme is required: a credential presented bare, or under any
     * other scheme, gets the same 401 envelope as an unknown or expired one —
     * there is exactly one authentication convention at this boundary.
     */
    @GetMapping("/current")
    fun currentSession(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
    ): ResponseEntity<String> {
        val principal = bearerPrincipal(authorization)
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs an anonymous session credential in the Authorization: Bearer header",
            )
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(CurrentSessionWire(principal.principalId, principal.expiresAt)))
    }

    /**
     * GH-159: exchanges the caller's session for an account session belonging
     * to the account the submitted Google ID token is verified for.
     *
     * The caller must already hold a current session — an anonymous one from
     * the route above, or any session the installation is signed into — because
     * the exchange migrates the data that session's principal owns. The body is
     * `{"idToken": "…"}`: one `idToken` string, no more and no other property
     * ([DomainJson]'s strict rules refuse the rest), concrete JSON media type,
     * and at most [MAX_ID_TOKEN_CHARACTERS] characters — a Google ID token is
     * roughly 1–2 KB and the cap refuses anything larger before the token is
     * verified or any row is written.
     *
     * - 201 `{"principalId", "credential", "expiresAt"}` — the same success
     *   body as an anonymous creation, with the account principal. A repeat for
     *   one verified subject answers 201 the same way with the same
     *   `principalId` and a new credential.
     * - 401 `unauthorized` — no session credential, or a token the verifier
     *   refused: bad signature, wrong audience or issuer, expired, no subject.
     *   The same envelope the session routes already use, with the check that
     *   refused, never the token.
     * - 400 `invalid_request`, 415 `unsupported_media_type` — the §4 envelope
     *   for a body this route cannot read.
     * - 503 `storage_failure` — the exchange's transaction failed; nothing was
     *   committed.
     *
     * [ApiErrorHandler] is scoped to the card and history controllers, so this
     * route answers its own failures, the way `currentSession` and
     * `PrincipalDataController` do.
     */
    @PostMapping("/google")
    fun exchangeGoogleIdentity(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        val installation = bearerPrincipal(authorization)
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs the signing-in installation's session credential in the Authorization: Bearer header",
            )
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val submitted = try {
            DomainJson.mapper.readValue(body, GoogleExchangeRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"idToken\": …} document: ${clipMessage(failure.message)}",
            )
        }
        val idToken = submitted.idToken.trim()
        if (idToken.isEmpty()) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, "idToken must not be blank")
        }
        if (idToken.length > MAX_ID_TOKEN_CHARACTERS) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "idToken must be at most $MAX_ID_TOKEN_CHARACTERS characters, got ${idToken.length}",
            )
        }

        val issued = try {
            googleAccounts.exchangeGoogle(installation, idToken)
        } catch (failure: GoogleTokenRejectedException) {
            // The refusal reason is this service's own fixed wording; the
            // credential the caller submitted is never echoed back.
            return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "the Google credential was not accepted: ${clipMessage(failure.message)}",
            )
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return issuedSessionResponse(issued.principalId, issued.credential, issued.expiresAt)
    }

    /**
     * The caller's resolved session, or `null` for every refusal: the `Bearer`
     * scheme is required and an unknown or expired credential is
     * indistinguishable from an absent one, exactly as
     * [PrincipalDataController] pins for the other `/api/v2` routes.
     */
    private fun bearerPrincipal(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    /** The one issued-session body: 201, the credential's only appearance on the wire. */
    private fun issuedSessionResponse(principalId: UUID, credential: String, expiresAt: Instant): ResponseEntity<String> =
        ResponseEntity
            .status(201)
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(IssuedSessionWire(principalId, credential, expiresAt)))

    /** The storage verdict, worded as [ApiErrorHandler] words it for the card and history routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A concrete JSON media type — `application/json` or a structured
     * `application/<subtype>+json` — the check [CardController] and
     * [PrincipalDataController] make of their bodies; a missing or unparseable
     * Content-Type is as unsupported as a wrong one.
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

    private data class IssuedSessionWire(val principalId: UUID, val credential: String, val expiresAt: Instant)

    private data class CurrentSessionWire(val principalId: UUID, val expiresAt: Instant)

    /** The exchange route's request body: one ID token, nothing else. */
    private data class GoogleExchangeRequest(val idToken: String)

    companion object {
        private const val BEARER_PREFIX = "Bearer "

        /** The submitted ID token's length cap, in characters. */
        const val MAX_ID_TOKEN_CHARACTERS = 4096
    }
}
