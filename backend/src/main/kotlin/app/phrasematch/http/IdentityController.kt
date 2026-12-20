package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.identity.SessionService
import java.time.Instant
import java.util.UUID
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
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
 *
 * The `/api/v2` tree sits behind the same [ApiRequestGuard] as `/api/v1`:
 * the loopback Host/Origin check and the request-body cap stay a network
 * boundary of their own (the ticket keeps the loopback check "a separate
 * network boundary"), so a disallowed origin is refused before a session is
 * issued or resolved. Session authentication is the credential this
 * controller checks on top of that boundary, not a replacement for it.
 */
@RestController
@RequestMapping("/api/v2/sessions")
class IdentityController(private val sessions: SessionService) {

    /** Issues one anonymous session; 201 with the credential, once. */
    @PostMapping("/anonymous")
    fun createAnonymousSession(): ResponseEntity<String> {
        val issued = sessions.createAnonymous()
        return ResponseEntity
            .status(201)
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(IssuedSessionWire(issued.principalId, issued.credential, issued.expiresAt)))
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
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val principal = credential?.let { sessions.resolve(it) }
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs an anonymous session credential in the Authorization: Bearer header",
            )
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(CurrentSessionWire(principal.principalId, principal.expiresAt)))
    }

    private data class IssuedSessionWire(val principalId: UUID, val credential: String, val expiresAt: Instant)

    private data class CurrentSessionWire(val principalId: UUID, val expiresAt: Instant)

    companion object {
        private const val BEARER_PREFIX = "Bearer "
    }
}
