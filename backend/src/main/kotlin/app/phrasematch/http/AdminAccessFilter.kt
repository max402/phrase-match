package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.identity.AdminAuthorization
import app.phrasematch.identity.AdminPrincipal
import app.phrasematch.identity.AdminRequiredException
import app.phrasematch.identity.DevelopmentMode
import app.phrasematch.identity.DevelopmentProperties
import app.phrasematch.identity.SessionService
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.ResponseEntity
import org.springframework.web.filter.OncePerRequestFilter

/**
 * GH-163: the administrator authorization boundary, run before any route it
 * guards. It answers two questions in a fixed order and then gets out of the
 * way:
 *
 * 1. **Is the caller authenticated?** A current session credential in the
 *    `Authorization: Bearer` header, resolved through
 *    [SessionService.resolve] exactly as the v2 routes resolve it — so an
 *    absent header, a bare credential without the scheme, an unknown
 *    credential, and an expired session are one answer, the
 *    `unauthorized` envelope, and no caller learns which of them it was. This
 *    comes first because a grant proves nothing about whoever is asking.
 * 2. **Does that principal hold a current administrator grant?** Through
 *    [AdminAuthorization.requireAdmin], whose refusal — never enrolled, or
 *    enrolled and then revoked — is the `admin_required` envelope. Sign-in
 *    alone never gets a caller past this point: an ordinary account is refused
 *    with the same 403 as anybody else who holds no grant.
 *
 * A refusal stops here, before MVC maps anything: no controller runs, no card
 * is read or written, no history row is selected, so a refused correction
 * leaves the card's revision exactly as it was and a refused history read
 * reports nothing. [ApiRequestGuard] still runs ahead of this filter for the
 * same routes (its order slot is the chain's first, and its Host and Origin
 * rule is a network boundary this ticket deliberately does not replace — a
 * disallowed origin is refused without ever being authenticated), and
 * [RequestTelemetryFilter] runs ahead of it, so a refusal here is a logged,
 * correlated exchange.
 *
 * **Which routes it guards** is decided by the filter mapping in
 * [AdminAccessConfiguration] — the proposed administration route tree
 * `/api/v2/admin` and everything under it, plus the two legacy v1 routes this
 * ticket isolates. Inside the filter only two questions remain, and both are
 * answered on the container's own mapping path: which guarded tree the request
 * landed in, and, for the legacy tree, the configured mode and the verb.
 *
 * - The administration tree is administrator-only in **every** mode. That tree is
 *   where the moderation transitions will be served, and their authority is
 *   what this ticket exists to establish; no route is there yet, so an accepted
 *   caller reaches MVC and gets its `not_found` — the check ran and passed, and
 *   a nonexistent administrator route is a 404 for an administrator rather than
 *   a 403 for everybody.
 * - `PUT /api/v1/cards/{id}` and `GET /api/v1/history` — the direct correction
 *   and the unscoped history read — are administrator-only in
 *   [DevelopmentMode.SHARED] and unchanged in [DevelopmentMode.POC], where the
 *   same-origin loopback installation the PoC runs *is* the trust boundary and
 *   every existing client keeps the access it has always had. In shared mode
 *   the guard covers the cards route's write verbs only: `GET /api/v1/cards/{id}`
 *   reads published knowledge, which stays open to anonymous callers and
 *   ordinary accounts alike.
 *
 * `servletPath` — the decoded, matrix-parameter-stripped path the container
 * matched the mapping against — is the only path value consulted, never the raw
 * request URI: a percent-encoded or matrix-parameterized spelling of a guarded
 * route reaches this filter through the mapping, and a test against the raw URI
 * would disagree with the mapping about which tree it was
 * (`ApiRequestGuard` records the same lesson).
 */
class AdminAccessFilter(
    private val sessions: SessionService,
    private val adminAuthorization: AdminAuthorization,
    private val development: DevelopmentProperties,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        // First question: does this route need an administrator at all. In PoC
        // mode the legacy routes answer it no, and nothing downstream of this
        // line runs for them — no credential read, no session query.
        if (!requiresAdministrator(request)) {
            chain.doFilter(request, response)
            return
        }

        val credential = bearerCredential(request)
        val principal = credential?.let { sessions.resolve(it) }
        if (principal == null) {
            refuseWith(response, apiErrorEnvelope(ApiErrorCode.UNAUTHORIZED, SESSION_MESSAGE))
            return
        }

        val admin = try {
            adminAuthorization.requireAdmin(principal)
        } catch (refused: AdminRequiredException) {
            // The boundary's own verdict, worded by the check that raised it
            // and never carrying the caller's credential.
            refuseWith(response, apiErrorEnvelope(ApiErrorCode.ADMIN_REQUIRED, refused.message))
            return
        }

        // The accepted administrator travels with the request: the route the
        // moderator transitions will land on reads its actor from here rather
        // than re-resolving a header, and an administrative action is audited
        // against this principal.
        request.setAttribute(ADMIN_PRINCIPAL_ATTRIBUTE, admin)
        chain.doFilter(request, response)
    }

    /**
     * Whether the route this request landed in requires an administrator.
     *
     * The filter mapping already selected among the guarded trees, so this can
     * only ever narrow that choice — and it reads the mapped path
     * ([HttpServletRequest.servletPath]), not the request URI, for the reason
     * the class KDoc gives.
     */
    private fun requiresAdministrator(request: HttpServletRequest): Boolean {
        val path = request.servletPath
        if (path == ADMIN_ROUTES || path.startsWith("$ADMIN_ROUTES/")) return true
        if (development.developmentMode != DevelopmentMode.SHARED) return false
        return path == LEGACY_HISTORY_ROUTE || request.method.uppercase() in WRITE_METHODS
    }

    /**
     * The credential in the `Authorization` header, or `null` for every
     * spelling that is not one: the same single convention
     * [IdentityController] and [PrincipalDataController] pin — the `Bearer`
     * scheme required, a bare or blank or other-scheme value refused, and every
     * refusal indistinguishable from an absent header.
     */
    private fun bearerCredential(request: HttpServletRequest): String? =
        request.getHeader(AUTHORIZATION_HEADER)
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    companion object {
        /** The proposed administration route tree, administrator-only in every mode. */
        const val ADMIN_ROUTES: String = "/api/v2/admin"

        /** The filter mapping for that tree: the tree itself and everything under it. */
        const val ADMIN_ROUTE_PATTERN: String = "$ADMIN_ROUTES/*"

        /** The legacy direct-correction route's tree: `PUT /api/v1/cards/{id}`. */
        const val LEGACY_CARD_PATTERN: String = "/api/v1/cards/*"

        /** The legacy unscoped history read, mapped exactly: `GET /api/v1/history`. */
        const val LEGACY_HISTORY_ROUTE: String = "/api/v1/history"

        /** The verbs that change stored knowledge, as opposed to reading it. */
        private val WRITE_METHODS: Set<String> = setOf("PUT", "POST", "PATCH", "DELETE")

        /**
         * The request attribute [AdminAccessFilter] stores the accepted
         * [AdminPrincipal] under, so a route behind the boundary knows who its
         * actor is without resolving the credential a second time.
         */
        const val ADMIN_PRINCIPAL_ATTRIBUTE: String = "app.phrasematch.http.adminPrincipal"

        /**
         * Behind [StreamingHttpConfiguration.API_GUARD_ORDER] — whose filter is
         * the chain's first reader of a body and must stay the first word about
         * a request — and behind
         * [RequestTelemetryFilter.TELEMETRY_ORDER], so a refusal here is a
         * logged exchange with its request ID already set. This application
         * registers no other filter, and Boot's own ordered filters sit in the
         * slots just above those two (the form-content filter that would have
         * taken one of them is disabled in `application.yml`), so the number
         * only has to land clear of the slots above it.
         */
        const val ADMIN_ACCESS_ORDER: Int = Ordered.HIGHEST_PRECEDENCE + 100

        private const val AUTHORIZATION_HEADER = "Authorization"
        private const val BEARER_PREFIX = "Bearer "

        /** The authentication refusal, worded as the v2 routes word theirs. */
        private const val SESSION_MESSAGE =
            "this route needs a current session credential in the Authorization: Bearer header"
    }
}

/**
 * The one place the administrator boundary is mapped:
 * [AdminAccessFilter] is a plain class, registered here for the route trees
 * it guards — [AdminAccessFilter.ADMIN_ROUTE_PATTERN] in every mode, and the
 * two legacy v1 routes [AdminAccessFilter] narrows by mode and verb — with
 * `asyncSupported` set because an administrator route may well start MVC async
 * processing, the way the lookup route does.
 *
 * It is deliberately *not* mapped to the whole `/api/v1` tree: the lookup
 * stream and the
 * card read are served to anonymous callers and ordinary accounts in both
 * modes, and a guard that saw routes it does not police is a guard that can be
 * misread about what it polices.
 */
@Configuration(proxyBeanMethods = false)
class AdminAccessConfiguration {

    @Bean
    fun adminAccessFilter(
        sessions: SessionService,
        adminAuthorization: AdminAuthorization,
        development: DevelopmentProperties,
    ): FilterRegistrationBean<AdminAccessFilter> =
        FilterRegistrationBean(AdminAccessFilter(sessions, adminAuthorization, development)).apply {
            addUrlPatterns(AdminAccessFilter.ADMIN_ROUTE_PATTERN, AdminAccessFilter.LEGACY_CARD_PATTERN, AdminAccessFilter.LEGACY_HISTORY_ROUTE)
            setAsyncSupported(true)
            setOrder(AdminAccessFilter.ADMIN_ACCESS_ORDER)
        }
}

/**
 * Answers the request with an envelope built by [apiErrorEnvelope] — the same
 * builder the controllers' advice uses, so a boundary refusal and a controller
 * refusal carry the same shape, the code's own status, and the same fixed
 * user-safe message. Written as UTF-8 bytes with its length stated, as
 * `ApiRequestGuard` writes its refusals, rather than through the response
 * writer, whose charset the container picks.
 */
private fun refuseWith(response: HttpServletResponse, envelope: ResponseEntity<String>) {
    response.status = envelope.statusCode.value()
    envelope.headers.forEach { name, values ->
        values.forEach { value -> response.setHeader(name, value) }
    }
    val body = envelope.body ?: return
    val bytes = body.toByteArray(Charsets.UTF_8)
    response.setContentLength(bytes.size)
    response.outputStream.write(bytes)
    response.outputStream.flush()
}
