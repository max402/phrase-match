package app.phrasematch.identity

import java.util.UUID
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Service

/**
 * GH-163: administrator authority, checked separately from account sign-in.
 *
 * Sign-in (#159) says *who* a caller is. This file answers a different
 * question — whether that caller is one of the maintainers allowed to change
 * published knowledge — and answers it from data the caller cannot ask for.
 * Keeping the two separate is the whole point: an account is not a step up to
 * an administrator, and losing administrator authority does not sign anyone
 * out.
 *
 * **Enrollment is the deployment's act, never the caller's request.**
 * [AdminGrantProperties] lists the enrolled principals, and no route adds to
 * that list, so there is no registration path to administrator privileges. The
 * development procedure is: sign in with the Google account
 * (`POST /api/v2/sessions/google`, #159), read the `principalId` the exchange
 * answered with, and have the deployment list that id. A **principal id** is
 * the enrollment key rather than an email or display name because the id is
 * #159's stable account identity — the profile fields are overwritten by every
 * newer verified claim, the id is not — and because an id needs no lookup to
 * compare against a resolved session. An unset list is empty and an empty
 * grant list enrols nobody, which is `phrasematch.google.client-ids`' rule
 * applied here: an unconfigured deployment has no administrator rather than a
 * default one.
 *
 * **The grant and the authentication are two checks, in that order.** The
 * grant says which principal has the authority; what proves the caller *is*
 * that principal is a current session credential of it, resolved through
 * [SessionService] on the request being answered — the same
 * `Authorization: Bearer` convention every authenticated route here already
 * uses. A grant for an absent or expired credential is never reached, so a
 * caller without a live session gets the authentication refusal (401) whatever
 * the grant list says, and an unknown credential cannot be told from an
 * expired one. Nothing here re-verifies Google claims: the credential is the
 * authentication and the grant is the authority, which is exactly the
 * separation this ticket asks for. A grant names exactly one principal, and
 * only a holder of that principal's credential resolves to it, so enrolling an
 * installation principal instead of an account principal is possible but
 * narrower than it looks — an enrollment that lasts across installations and
 * devices is the account id the sign-in returned.
 *
 * **Revocation is removal, and it takes effect at the next backend restart.**
 * Revoking a development administrator is taking their id out of the setting:
 * there is no revocation flag a grant could carry and forget to honor. The list
 * is bound once, at startup, so enrollment and revocation both wait for a
 * restart; a running process keeps the grants it started with. After the
 * restart the revoked principal is refused, while its session row is untouched —
 * the credential still resolves on the session routes, still scopes its own
 * #156 data, and is refused on the administration routes. Ending the session too
 * is #159's sign-out work, not this ticket's.
 *
 * **Two development modes, one setting.** [DevelopmentProperties] says which
 * the process runs in. [DevelopmentMode.POC] is today's single-owner local
 * installation, whose v1 correction and history routes were built for it;
 * [DevelopmentMode.SHARED] is a development deployment where several accounts
 * reach one service, and there the two legacy routes that act on
 * installation-local data — the direct card correction and the unscoped history
 * read — require an administrator, so an ordinary account cannot rewrite
 * published knowledge or read somebody else's lookups. `application.yml` maps
 * `PHRASEMATCH_DEVELOPMENT_MODE` onto it and unset means `poc`, which keeps
 * every existing client and the PoC smoke running exactly as before.
 *
 * What this file does *not* hold: the moderation transitions those
 * administrator routes will perform, production administrator provisioning,
 * and any account-to-administrator promotion rule — a subject's identity is
 * what #159 establishes, and this file only ever compares a resolved principal
 * to the list the operator maintains.
 */

/**
 * The runtime mode the deployment runs in, bound from
 * `phrasematch.development.mode` — `application.yml` maps the environment
 * setting `PHRASEMATCH_DEVELOPMENT_MODE` onto it, and unset means
 * [POC].
 *
 * - [POC] is the local PoC installation's mode: the §4 v1 routes keep the
 *   trust they were designed for, because same-origin loopback access from one
 *   owner's machine *is* the whole trust boundary there. The v1 direct
 *   correction and the unscoped history read answer an ordinary account and an
 *   anonymous caller alike, exactly as they did before administrator
 *   authorization existed.
 * - [SHARED] is the shared development mode: those two legacy routes are
 *   administrator-only, because the data they touch — saved corrections and
 *   history rows with no owner (#156's NULL `lookup_history.principal_id`) —
 *   belongs to the installation, not to any signed-in account. Reads of
 *   published cards, lookups, the session and account routes, and the
 *   principal-scoped v2 history and preferences are unaffected: an ordinary
 *   account keeps its own data and loses only the paths that were never
 *   shared data to begin with.
 */
enum class DevelopmentMode(val configValue: String) {
    POC("poc"),
    SHARED("shared"),
    ;

    companion object {
        /**
         * Parses one of the exact configuration values. Any other value is a
         * configuration error, raised where the property is bound, so a
         * misspelled mode fails application context startup rather than
         * silently running the legacy trust in a deployment that needs the
         * administrator boundary.
         */
        fun fromConfigValue(value: String): DevelopmentMode =
            entries.firstOrNull { it.configValue == value }
                ?: throw IllegalArgumentException(
                    "phrasematch.development.mode must be one of ${entries.joinToString(", ") { it.configValue }}, got '$value'",
                )
    }
}

/**
 * The bound `phrasematch.development.*` settings. [mode] carries the
 * configured value exactly as written and [developmentMode] is its parsed
 * [DevelopmentMode], computed while the bean is constructed — the same shape
 * `LookupProperties` uses, so an invalid value is a startup failure rather
 * than a default. An unset setting takes [DevelopmentMode.POC]'s
 * configuration value, the default `application.yml`'s
 * `${PHRASEMATCH_DEVELOPMENT_MODE:poc}` placeholder applies too.
 */
@ConfigurationProperties(prefix = "phrasematch.development")
data class DevelopmentProperties(val mode: String = DevelopmentMode.POC.configValue) {
    val developmentMode: DevelopmentMode = DevelopmentMode.fromConfigValue(mode)
}

/**
 * The bound `phrasematch.admin.*` settings: the administrator grant list, as
 * the operator writes it.
 *
 * [principalIds] is the raw comma-separated list — the same spelling
 * `phrasematch.google.client-ids` uses, so one environment variable can carry
 * one list and blanks around the entries are the operator's to leave or
 * remove. [grantedPrincipalIds] is that list parsed: trimmed, deduplicated by
 * the [Set], and each entry held to the UUID form a session principal id has.
 * Parsing happens while the bean is constructed, so a mistyped id fails
 * context startup naming the entry instead of quietly enrolling nobody —
 * a deployment can be missing its administrators, but not because a grant was
 * unreadable. An unset or blank list grants nothing.
 */
@ConfigurationProperties(prefix = "phrasematch.admin")
data class AdminGrantProperties(val principalIds: String = "") {
    val grantedPrincipalIds: Set<UUID> = parsePrincipalIds(principalIds)

    private companion object {
        private fun parsePrincipalIds(configured: String): Set<UUID> =
            configured.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { entry ->
                    try {
                        UUID.fromString(entry)
                    } catch (failure: IllegalArgumentException) {
                        throw IllegalArgumentException(
                            "phrasematch.admin.principal-ids must list principal ids as UUIDs, got '$entry'",
                            failure,
                        )
                    }
                }
                .toSet()
    }
}

/** Registers the two settings above so both are bound and validated at startup. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DevelopmentProperties::class, AdminGrantProperties::class)
class AdminAuthorizationConfiguration

/**
 * A caller the administrator boundary accepted: the [principal] its current
 * session credential resolves to, now typed as an authorized administrator so
 * a route that holds one did not arrive at it by trusting a header of its own.
 * [requireAdmin] issues it and refuses every principal the enrolled list does
 * not name, so this type carrying the resolved session is also the record of
 * *who* the accepted caller was — what an administrative action is audited
 * against.
 */
data class AdminPrincipal(val principal: SessionPrincipal)

/**
 * The verdict that a resolved principal holds no current administrator grant:
 * the grant list does not name it, which covers both "never enrolled" and
 * "enrolled, then revoked by removing the id from the setting" because a grant
 * is the setting's entry and nothing else.
 *
 * This is deliberately not a subclass of the HTTP tree's `ApiException`:
 * identity has no edge towards http, and it is the boundary's own verdict,
 * which `AdminAccessFilter` answers with the code's envelope — the way
 * [GoogleTokenRejectedException] stays the sign-in seam's verdict rather than
 * becoming a storage failure.
 */
class AdminRequiredException(message: String) : RuntimeException(message)

/**
 * The authority check itself: it turns a resolved [SessionPrincipal] into an
 * [AdminPrincipal], and refuses anyone the enrolled list does not currently
 * name.
 *
 * The check is stateless beyond the enrolled set, which is bound at startup, so
 * a changed list applies from the next backend restart; it consults no session
 * store of its own because the caller's credential has already been resolved by
 * the time this runs — authentication first, authority second, and never the
 * other way around.
 */
@Service
class AdminAuthorization(private val grants: AdminGrantProperties) {

    /**
     * The [AdminPrincipal] for [principal], or [AdminRequiredException] when
     * no enrolled principal matches it. The message names the rule rather than
     * the caller's secret: a principal id is not confidential, but the
     * envelope should say what is missing rather than recite the id back.
     */
    fun requireAdmin(principal: SessionPrincipal): AdminPrincipal {
        if (principal.principalId !in grants.grantedPrincipalIds) {
            throw AdminRequiredException(
                "this route needs an administrator grant, which the signed-in principal does not hold",
            )
        }
        return AdminPrincipal(principal)
    }
}
