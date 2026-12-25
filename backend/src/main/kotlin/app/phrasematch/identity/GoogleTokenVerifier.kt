package app.phrasematch.identity

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * GH-159: one Google ID token in, the verified identity an account session is
 * issued for out.
 *
 * The verification policy this ticket settles on, recorded as the answers to
 * its open questions (owner decision 2026-12-20, "all defaults" — the simplest
 * reading, restated in the public issue) together with the owner's 2026-12-23
 * decision on this PR that the sign-in must carry a server-issued nonce:
 *
 * - **Audience.** The token's `aud` must name at least one of the client IDs
 *   the deployment configures: `phrasematch.google.client-ids`, a
 *   comma-separated list whose environment setting is
 *   `PHRASEMATCH_GOOGLE_CLIENT_IDS`. A web client ID and an Android client ID
 *   sit in the one allowlist, which is what lets the same account sign in from
 *   either. An unset list is empty, and an empty allowlist matches nothing: a
 *   deployment with no configured audience refuses every exchange rather than
 *   accepting tokens issued for somebody else.
 * - **Issuer.** Exactly [ISSUERS] — the `https`-prefixed and bare spellings
 *   Google itself publishes.
 * - **Times.** `exp` is required and must still lie in the future against the
 *   injected [Clock]; `nbf` is honored when the token carries it. [CLOCK_SKEW]
 *   of tolerance absorbs ordinary client/server clock drift. Expiry is judged
 *   on this clock, never on database time, so it is deterministic under test.
 * - **Subject.** `sub` is required and non-blank; it is the stable verified
 *   provider subject the account is keyed on.
 * - **Email.** A token that explicitly asserts an unverified email
 *   (`email_verified` false) is refused, because the account's display profile
 *   shows that address. A token carrying no email assertion is accepted with a
 *   null profile field: the subject, not the address, is the identity.
 * - **Nonce.** Server-issued, single use, and bound to the calling session:
 *   the caller first asks `POST /api/v1/sessions/google/nonce` for a nonce of
 *   its own, which lives [GoogleAccountExchange.NONCE_TTL] — five minutes — and
 *   is spendable once, by the principal it was issued to. The sign-in is
 *   accepted only when this claim is exactly that nonce. This verifier only
 *   reads the claim — [VerifiedGoogleIdentity.nonce], null when the token
 *   carries none — because whether that nonce is still unexpired, still unused
 *   and issued to the calling principal is a database fact, judged by
 *   [GoogleAccountExchange] inside its own transaction; `azp`, `hd`, `locale`
 *   and `picture` are not evaluated. A captured token therefore cannot be
 *   replayed: the first exchange that used its nonce consumed it.
 * - **Signature.** RS256 only, verified against Google's published key for the
 *   token's `kid` before any claim is read. The algorithm comes from the
 *   signed header and is pinned *before* the key is chosen, so a token asking
 *   for another algorithm — `none`, or an HS256 MAC checked against a public
 *   RSA key — is refused instead of trusted.
 *
 * The server holds no Google client secret: it checks the ID token's signature
 * and audience directly rather than running an authorization-code exchange, so
 * the only verifier configuration is the audience allowlist.
 *
 * [GoogleTokenVerifier] is the seam [GoogleAccountExchange] works through.
 * Production uses [GoogleIdTokenVerifier]; a test replaces the bean with a
 * deterministic fake, which is what keeps real Google credentials out of CI.
 * [GoogleSigningKeys] is the seam underneath it, so [GoogleIdTokenVerifier]'s
 * own signature and claims checks are testable against a locally generated key
 * pair with no network and no Google credential.
 */

/**
 * The account identity one verified Google ID token asserts. [subject] is the
 * stable verified provider subject the account is keyed on; [email] and
 * [displayName] are the mutable display profile, null when the token asserted
 * nothing. [nonce] is the token's `nonce` claim, null when it carries none:
 * this is the only nonce check a verifier makes, because whether that nonce is
 * one this server issued — to this caller, unused and unexpired — is answered
 * from the nonce table, in [GoogleAccountExchange]'s transaction.
 */
data class VerifiedGoogleIdentity(
    val subject: String,
    val email: String?,
    val displayName: String?,
    val nonce: String? = null,
)

/**
 * An ID token that failed signature verification or the claims policy. It
 * carries no detail about Google's response, only which check refused: the
 * route answers it with the same 401 envelope as any other authentication
 * failure, and the caller's credential is not echoed back into it.
 */
class GoogleTokenRejectedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The verification seam: an ID token in, a verified identity out. */
fun interface GoogleTokenVerifier {
    /** [GoogleTokenRejectedException] when the token is unsigned, unverifiable, or outside the policy. */
    fun verify(idToken: String): VerifiedGoogleIdentity
}

/** Where a verifier finds the Google signing key a token's `kid` names. */
fun interface GoogleSigningKeys {
    /** The RSA key Google signed with for [keyId], or `null` when no key carries that id. */
    fun key(keyId: String): RSAKey?
}

/**
 * The production [GoogleTokenVerifier]: [SignedJWT] parsing, the pinned-RS256
 * signature check against [GoogleSigningKeys], then the claims policy the file
 * KDoc records. Claims are read only from the payload whose signature has
 * already verified, so an unverifiable payload never reaches the policy.
 */
class GoogleIdTokenVerifier(
    configuredClientIds: String,
    private val signingKeys: GoogleSigningKeys,
    private val clock: Clock,
) : GoogleTokenVerifier {

    /**
     * The audience allowlist: the comma-separated client IDs the deployment
     * names, blank entries dropped. Empty by default, and an empty allowlist
     * accepts no token at all — the fail-closed reading of "the token must be
     * issued for one of our clients".
     */
    private val allowedAudiences: Set<String> =
        configuredClientIds.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    override fun verify(idToken: String): VerifiedGoogleIdentity {
        val signed = parseSigned(idToken)
        val header = signed.header
        val algorithm = header.algorithm
            ?: throw GoogleTokenRejectedException("the ID token's header names no signature algorithm")
        if (algorithm != JWSAlgorithm.RS256) {
            throw GoogleTokenRejectedException("the ID token is signed with $algorithm, only RS256 is accepted")
        }
        val keyId = header.keyID
            ?: throw GoogleTokenRejectedException("the ID token's header carries no kid")
        val key = signingKeys.key(keyId)
            ?: throw GoogleTokenRejectedException("no Google signing key is published for kid \"$keyId\"")

        val verified = try {
            signed.verify(RSASSAVerifier(key))
        } catch (failure: Exception) {
            throw GoogleTokenRejectedException("the ID token's signature could not be checked", failure)
        }
        if (!verified) throw GoogleTokenRejectedException("the ID token's signature does not verify")

        val claims = parseClaims(signed)
        checkClaims(claims)
        return VerifiedGoogleIdentity(
            subject = claims.subject!!, // checkClaims has already required it non-blank
            email = textClaim(claims, "email"),
            displayName = textClaim(claims, "name"),
            nonce = textClaim(claims, "nonce"),
        )
    }

    private fun parseSigned(idToken: String): SignedJWT =
        try {
            SignedJWT.parse(idToken)
        } catch (failure: Exception) {
            throw GoogleTokenRejectedException("the ID token is not a signed JWS token", failure)
        }

    private fun parseClaims(signed: SignedJWT): JWTClaimsSet =
        try {
            signed.jwtClaimsSet
        } catch (failure: Exception) {
            throw GoogleTokenRejectedException("the ID token's claims are not a JSON object", failure)
        }

    /** The claims policy: issuer, audience, times, and subject, in that order. */
    private fun checkClaims(claims: JWTClaimsSet) {
        val issuer = claims.issuer
        if (issuer !in ISSUERS) {
            throw GoogleTokenRejectedException("the ID token is issued by \"$issuer\", not by Google")
        }
        val audience = claims.audience.orEmpty().filter { it.isNotBlank() }
        if (audience.isEmpty()) {
            throw GoogleTokenRejectedException("the ID token carries no audience")
        }
        if (audience.none { it in allowedAudiences }) {
            throw GoogleTokenRejectedException("the ID token's audience is not one of this deployment's client IDs")
        }

        val now = clock.instant()
        val expiresAt = claims.expirationTime?.toInstant()
            ?: throw GoogleTokenRejectedException("the ID token carries no expiry")
        if (!expiresAt.isAfter(now.minus(CLOCK_SKEW))) {
            throw GoogleTokenRejectedException("the ID token has expired")
        }
        claims.notBeforeTime?.toInstant()?.let { notBefore ->
            if (notBefore.isAfter(now.plus(CLOCK_SKEW))) {
                throw GoogleTokenRejectedException("the ID token is not valid yet")
            }
        }

        if (claims.subject.isNullOrBlank()) {
            throw GoogleTokenRejectedException("the ID token carries no subject")
        }
        // Absent means "the token asserted nothing about the address", which a
        // null profile field already represents; false, or a value that is not
        // a boolean at all, means the address is not trustworthy.
        val emailVerified = try {
            claims.getBooleanClaim("email_verified")
        } catch (failure: Exception) {
            throw GoogleTokenRejectedException("the ID token's email_verified claim is not a boolean", failure)
        }
        if (emailVerified == false) {
            throw GoogleTokenRejectedException("the ID token's email is not verified")
        }
    }

    /** A text claim trimmed to null: absent, non-text, or blank all mean "not asserted". */
    private fun textClaim(claims: JWTClaimsSet, name: String): String? =
        try {
            claims.getStringClaim(name)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (failure: Exception) {
            null
        }

    companion object {
        /** The two issuer spellings Google publishes for the same authority. */
        val ISSUERS: Set<String> = setOf("https://accounts.google.com", "accounts.google.com")

        /** Clock-drift tolerance on `exp` and `nbf`: one minute. */
        val CLOCK_SKEW: Duration = Duration.ofMinutes(1)
    }
}

/**
 * Google's published signing keys, read from the public JWKS document at
 * [RemoteGoogleSigningKeys.JWKS_URL] and cached: Google rotates these keys on
 * a roughly half-day schedule, so one cached set serves every token until a
 * token names a `kid` the cache does not know, which refreshes it once.
 *
 * Reading the key document needs no Google credential — it is a public key
 * document — so this class has no secret to hold. A read failure refuses the
 * exchange as [GoogleTokenRejectedException], which the route answers as the
 * same 401 an unverifiable token gets: the client's next sign-in tries again,
 * and the refusal says nothing about a token the caller already holds. Whether
 * this deserves its own retryable 503 code is open, and this change does not
 * add one.
 */
class RemoteGoogleSigningKeys(
    private val jwksUrl: URI = JWKS_URL,
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
) : GoogleSigningKeys {

    private val cached = AtomicReference<Map<String, RSAKey>>(emptyMap())

    override fun key(keyId: String): RSAKey? = cached.get()[keyId] ?: refresh()[keyId]

    private fun refresh(): Map<String, RSAKey> {
        val body = fetch()
        val keys = try {
            JWKSet.parse(body).keys.filterIsInstance<RSAKey>()
        } catch (failure: Exception) {
            throw GoogleTokenRejectedException("Google's signing-key document is not a JWKS", failure)
        }
        val byId = keys.mapNotNull { key -> key.keyID?.let { it to key } }.toMap()
        cached.set(byId)
        return byId
    }

    private fun fetch(): String =
        try {
            val response = httpClient.send(
                HttpRequest.newBuilder(jwksUrl).GET().timeout(Duration.ofSeconds(5)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (response.statusCode() != 200) {
                throw GoogleTokenRejectedException("Google's signing-key document answered HTTP ${response.statusCode()}")
            }
            response.body()
        } catch (failure: GoogleTokenRejectedException) {
            throw failure
        } catch (failure: IOException) {
            throw GoogleTokenRejectedException("Google's signing keys could not be read", failure)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw GoogleTokenRejectedException("reading Google's signing keys was interrupted", failure)
        }

    companion object {
        /** Google's published JWKS endpoint: a public key document, no credential. */
        val JWKS_URL: URI = URI.create("https://www.googleapis.com/oauth2/v3/certs")
    }
}

/**
 * The verifier's collaborators. The audience allowlist is the only verifier
 * configuration; the key document needs none. Both beans exist whether or not
 * the allowlist is set, so the exchange route is always wired — with no
 * configured audience it simply refuses every token, which is the
 * fail-closed behavior the file KDoc records.
 */
@Configuration
class GoogleVerificationConfiguration {

    @Bean
    fun googleSigningKeys(): GoogleSigningKeys = RemoteGoogleSigningKeys()

    @Bean
    fun googleTokenVerifier(
        @Value("\${phrasematch.google.client-ids:}") configuredClientIds: String,
        signingKeys: GoogleSigningKeys,
        clock: Clock,
    ): GoogleTokenVerifier = GoogleIdTokenVerifier(configuredClientIds, signingKeys, clock)
}
