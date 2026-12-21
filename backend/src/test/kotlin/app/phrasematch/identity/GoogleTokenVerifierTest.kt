package app.phrasematch.identity

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * GH-159's verifier suite: the claims policy and the signature rule of the
 * production [GoogleIdTokenVerifier], proven offline.
 *
 * Every token here is signed by a 2048-bit RSA key pair generated in this
 * suite and served by a [GoogleSigningKeys] the test supplies, so signature
 * verification runs for real with no Google credential, no network, and no
 * Docker — the same checks CI executes. The clock is fixed, so "expired" and
 * "not valid yet" are statements about an instant, not about when the test ran.
 *
 * The criteria these cases pin:
 * - a token issued for a configured client, correctly signed, yields its
 *   verified subject and display profile (the exchange's input);
 * - a wrong audience (AC2's first half) and an expired token (AC2's second
 *   half) are refused, and an empty configured allowlist refuses everything;
 * - nothing is trusted from an unverified payload: a tampered signature, a
 *   tampered payload, an unsigned token, an unknown `kid`, and a non-RS256
 *   algorithm are all refused;
 * - the issuer, subject, expiry, and unverified-email rules are each refused
 *   on their own, and both Google issuer spellings are accepted.
 *
 * [RemoteGoogleSigningKeys] — Google's published key document, its rotation
 * refresh, and its failure verdicts — is covered by the last three cases
 * against a loopback [HttpServer] serving a hand-written JWKS body.
 */
class GoogleTokenVerifierTest {

    private companion object {
        /** The instant every token's times are measured against. */
        val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")

        /** The two client IDs the test deployment configures, comma-separated. */
        const val WEB_CLIENT = "111111111111-web.apps.googleusercontent.com"
        const val ANDROID_CLIENT = "222222222222-android.apps.googleusercontent.com"
        const val OTHER_CLIENT = "333333333333-somebody-else.apps.googleusercontent.com"

        const val KEY_ID = "gh159-test-key"
        const val ROTATED_KEY_ID = "gh159-rotated-key"

        val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        val publicKey: RSAKey = RSAKey.Builder(keys.public as RSAPublicKey).keyID(KEY_ID).build()

        val rotatedPublicKey: RSAKey = RSAKey.Builder(keys.public as RSAPublicKey).keyID(ROTATED_KEY_ID).build()

        /** The seam that stands in for Google's published keys, offline. */
        val localKeys: GoogleSigningKeys = GoogleSigningKeys { keyId ->
            when (keyId) {
                KEY_ID -> publicKey
                ROTATED_KEY_ID -> rotatedPublicKey
                else -> null
            }
        }

        val fixedClock: Clock = Clock.fixed(NOW, ZoneOffset.UTC)

        /** The verifier under test, configured with this deployment's two client IDs. */
        fun verifier(clientIds: String = "$WEB_CLIENT, $ANDROID_CLIENT"): GoogleIdTokenVerifier =
            GoogleIdTokenVerifier(clientIds, localKeys, fixedClock)

        /** A well-formed Google-shaped claims set; [mutate] applies last, so a case can break one field. */
        fun claims(mutate: JWTClaimsSet.Builder.() -> Unit = {}): JWTClaimsSet =
            JWTClaimsSet.Builder()
                .issuer("https://accounts.google.com")
                .audience(listOf(WEB_CLIENT))
                .subject("118000000000000000000")
                .claim("email", "writer@example.com")
                .claim("email_verified", true)
                .claim("name", "Rowan Writer")
                .issueTime(Date.from(NOW.minusSeconds(60)))
                .expirationTime(Date.from(NOW.plus(Duration.ofHours(1))))
                .apply(mutate)
                .build()

        /** One RS256 token signed by this suite's own private key. */
        fun signedToken(claims: JWTClaimsSet, keyId: String = KEY_ID): String {
            val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(keyId).build()
            return SignedJWT(header, claims).apply { sign(RSASSASigner(keys.private)) }.serialize()
        }

        /** The JWKS body Google's endpoint serves, for one key. */
        fun jwksBody(vararg keys: RSAKey): String =
            keys.joinToString(prefix = """{"keys":[""", postfix = "]}") { key ->
                """{"kty":"RSA","kid":"${key.keyID}","use":"sig","alg":"RS256",""" +
                    """"n":"${key.modulus}","e":"${key.publicExponent}"}"""
            }

        /**
         * Serves [bodies] on loopback, one per request in order (the last body
         * repeats), and hands the URL to [block]. [status] lets a case answer
         * something other than 200.
         */
        fun withJwksServer(status: Int = 200, vararg bodies: String, block: (URI) -> Unit) {
            val served = AtomicInteger()
            val server = HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/certs") { exchange ->
                val body = bodies[minOf(served.getAndIncrement(), bodies.lastIndex)].toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (status == 200) body.size.toLong() else -1L)
                exchange.responseBody.use { output -> if (status == 200) output.write(body) }
            }
            server.start()
            try {
                block(URI.create("http://127.0.0.1:${server.address.port}/certs"))
            } finally {
                server.stop(0)
            }
        }
    }

    // ── the exchange's input: a verified identity ────────────────────────────

    @Test
    fun aCorrectlySignedTokenForAConfiguredClientYieldsItsSubjectAndProfile() {
        val token = signedToken(claims())

        val identity = verifier().verify(token)

        assertEquals("118000000000000000000", identity.subject, "the verified subject is the token's sub")
        assertEquals("writer@example.com", identity.email)
        assertEquals("Rowan Writer", identity.displayName)
    }

    @Test
    fun aTokenForTheOtherConfiguredClientIsAcceptedToo() {
        val token = signedToken(claims { audience(listOf(ANDROID_CLIENT)) })

        assertEquals("118000000000000000000", verifier().verify(token).subject, "the allowlist covers both clients")
    }

    @Test
    fun bothGoogleIssuerSpellingsAreAccepted() {
        for (issuer in listOf("https://accounts.google.com", "accounts.google.com")) {
            val token = signedToken(claims { this.issuer(issuer) })
            assertEquals(
                "118000000000000000000",
                verifier().verify(token).subject,
                "\"$issuer\" is an issuer Google publishes",
            )
        }
    }

    @Test
    fun aTokenAssertingNoProfileFieldsYieldsNullsNotBlanks() {
        val token = signedToken(
            claims {
                claim("email", null)
                claim("email_verified", null)
                claim("name", "   ")
            },
        )

        val identity = verifier().verify(token)

        assertNull(identity.email, "a token that asserts no email yields null")
        assertNull(identity.displayName, "a blank name is not an assertion either")
    }

    // ── AC2, first half: the audience ────────────────────────────────────────

    @Test
    fun aTokenIssuedForAnotherAudienceIsRefused() {
        val token = signedToken(claims { audience(listOf(OTHER_CLIENT)) })

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(token) }
        assertTrue(refusal.message!!.contains("audience"), "the refusal names the check that failed: ${refusal.message}")
    }

    @Test
    fun aTokenCarryingSeveralAudiencesIsAcceptedWhenOneIsConfigured() {
        val token = signedToken(claims { audience(listOf(OTHER_CLIENT, WEB_CLIENT)) })

        assertEquals("118000000000000000000", verifier().verify(token).subject, "one matching audience is enough")
    }

    @Test
    fun aDeploymentWithNoConfiguredAudienceRefusesEveryToken() {
        val token = signedToken(claims())

        assertFailsWith<GoogleTokenRejectedException> { verifier(clientIds = "").verify(token) }
        assertFailsWith<GoogleTokenRejectedException> {
            verifier(clientIds = " , ").verify(token)
        }
    }

    @Test
    fun aTokenFromAnotherIssuerIsRefused() {
        val token = signedToken(claims { this.issuer("https://api.example.com") })

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(token) }
        assertTrue(refusal.message!!.contains("issued by"), "the refusal names the issuer check: ${refusal.message}")
    }

    // ── AC2, second half: expiry, against the injected clock ─────────────────

    @Test
    fun anExpiredTokenIsRefusedAtTheInstantPastItsExpiry() {
        val token = signedToken(claims { expirationTime(Date.from(NOW.minusSeconds(61))) })

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(token) }
        assertTrue(refusal.message!!.contains("expired"), "the refusal names the expiry check: ${refusal.message}")
    }

    @Test
    fun aTokenExpiresWithTheConfiguredSkewAndNotBeforeItsSkew() {
        // Inside the one-minute tolerance the token is still valid; past it, it
        // is not. Both verdicts come from the injected clock, so they are fixed.
        val inside = signedToken(claims { expirationTime(Date.from(NOW.minus(GoogleIdTokenVerifier.CLOCK_SKEW).plusSeconds(1))) })
        assertEquals("118000000000000000000", verifier().verify(inside).subject, "inside the skew window the token holds")

        val outside = signedToken(claims { expirationTime(Date.from(NOW.minus(GoogleIdTokenVerifier.CLOCK_SKEW).minusSeconds(1))) })
        assertFailsWith<GoogleTokenRejectedException> { verifier().verify(outside) }
    }

    @Test
    fun aTokenNotYetValidIsRefusedAndItsNotBeforeWindowIsHonored() {
        val future = signedToken(claims { notBeforeTime(Date.from(NOW.plus(GoogleIdTokenVerifier.CLOCK_SKEW).plusSeconds(1))) })
        assertFailsWith<GoogleTokenRejectedException> { verifier().verify(future) }

        val withinWindow = signedToken(claims { notBeforeTime(Date.from(NOW.minusSeconds(1))) })
        assertEquals("118000000000000000000", verifier().verify(withinWindow).subject, "a past nbf is no obstacle")
    }

    @Test
    fun aTokenWithNoSubjectOrNoExpiryIsRefused() {
        for (claims in listOf(
            claims { subject(null) },
            claims { subject("   ") },
            claims { expirationTime(null) },
        )) {
            val token = signedToken(claims)
            assertFailsWith<GoogleTokenRejectedException> {
                verifier().verify(token)
            }
        }
    }

    @Test
    fun aTokenAssertingAnUnverifiedEmailIsRefused() {
        val unverified = signedToken(claims { claim("email_verified", false) })

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(unverified) }
        assertTrue(refusal.message!!.contains("not verified"), "the refusal names the email check: ${refusal.message}")

        // A non-boolean assertion is as untrustworthy as a false one.
        val notABoolean = signedToken(claims { claim("email_verified", "false") })
        assertFailsWith<GoogleTokenRejectedException> { verifier().verify(notABoolean) }
    }

    // ── nothing is trusted from an unverified payload ─────────────────────────

    @Test
    fun aTamperedSignatureIsRefused() {
        val token = signedToken(claims())
        val signature = token.substringAfterLast('.')
        // A middle character, not the last one: base64url leaves the unused
        // trailing bits of a 2048-bit signature free, so changing the last
        // character alone can decode back to the very same signature.
        val flipAt = signature.length / 2
        val flipped = if (signature[flipAt] == 'A') 'B' else 'A'
        val tamperedSignature = signature.substring(0, flipAt) + flipped + signature.substring(flipAt + 1)
        val tampered = token.substringBeforeLast('.') + "." + tamperedSignature

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(tampered) }
        assertTrue(refusal.message!!.contains("signature"), "the refusal names the signature check: ${refusal.message}")
    }

    @Test
    fun aTamperedPayloadIsRefusedEvenThoughItStillCarriesGoodClaims() {
        val original = signedToken(claims())
        // Only the payload changes: another subject's claims, correctly encoded
        // and correctly JSON, under the original header and signature. The
        // signature check refuses it, so the policy never reads the new subject.
        val tamperedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            claims { subject("999000000000000000000") }.toString().toByteArray(Charsets.UTF_8),
        )
        val tampered = original.substringBefore('.') + "." + tamperedPayload + "." + original.substringAfterLast('.')

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(tampered) }
        assertTrue(refusal.message!!.contains("signature"), "the tampered token is refused on its signature: ${refusal.message}")
        assertEquals(
            "118000000000000000000",
            verifier().verify(original).subject,
            "the untouched token still verifies, so the refusal above is about the payload bytes alone",
        )
    }

    @Test
    fun anUnsignedTokenIsRefused() {
        val plain = PlainJWT(claims()).serialize()

        assertFailsWith<GoogleTokenRejectedException> { verifier().verify(plain) }
    }

    @Test
    fun aTokenNamingAnUnknownKeyIsRefused() {
        val token = signedToken(claims(), keyId = "nobody-published-this-key")

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(token) }
        assertTrue(refusal.message!!.contains("kid"), "the refusal names the missing key: ${refusal.message}")
    }

    @Test
    fun aMacSignedTokenIsRefusedRatherThanCheckedAgainstThePublicKey() {
        // The algorithm-confusion case: an HS256 token that names the RSA key's
        // kid. The header's algorithm is pinned before any key is chosen, so
        // the public key is never used as an MAC secret.
        val secret = SecretKeySpec(ByteArray(32) { (it % 251).toByte() }, "HmacSHA256")
        val header = JWSHeader.Builder(JWSAlgorithm.HS256).keyID(KEY_ID).build()
        val token = SignedJWT(header, claims()).apply { sign(MACSigner(secret)) }.serialize()

        val refusal = assertFailsWith<GoogleTokenRejectedException> { verifier().verify(token) }
        assertTrue(refusal.message!!.contains("RS256"), "the refusal names the accepted algorithm: ${refusal.message}")
    }

    @Test
    fun aStringThatIsNotAJwtIsRefused() {
        for (candidate in listOf("", "not-a-token", "a.b", "a.b.c.d", "....")) {
            assertFailsWith<GoogleTokenRejectedException> {
                verifier().verify(candidate)
            }
        }
    }

    // ── Google's published keys, over the loopback HTTP seam ──────────────────

    @Test
    fun remoteKeysServeThePublishedKeyAndRefreshOnceForARotatedKid() {
        val firstBody = jwksBody(publicKey)
        val rotatedBody = jwksBody(rotatedPublicKey)
        val current = signedToken(claims())
        val rotated = signedToken(claims(), keyId = ROTATED_KEY_ID)

        withJwksServer(200, firstBody, rotatedBody) { url ->
            val remote = GoogleIdTokenVerifier(WEB_CLIENT, RemoteGoogleSigningKeys(url), fixedClock)

            // The first lookup fetches, and this token's kid is in that document.
            assertEquals("118000000000000000000", remote.verify(current).subject, "the published key verifies its token")

            // The rotated token's kid is not in the cached document: the miss
            // refetches, and the second document carries the new kid.
            assertEquals(
                "118000000000000000000",
                remote.verify(rotated).subject,
                "a kid the cache does not know refreshes it",
            )
        }
    }

    @Test
    fun remoteKeysRefuseTheExchangeWhenNothingServesTheKeyDocument() {
        val token = signedToken(claims())
        // Port 1: nothing listens there.
        val unreachable = URI.create("http://127.0.0.1:1/certs")

        val refusal = assertFailsWith<GoogleTokenRejectedException> {
            GoogleIdTokenVerifier(WEB_CLIENT, RemoteGoogleSigningKeys(unreachable), fixedClock).verify(token)
        }
        assertTrue(refusal.cause != null, "the refusal keeps why the read failed for the log, not for the wire")
    }

    @Test
    fun remoteKeysRefuseTheExchangeWhenTheKeyDocumentIsNotAnOkResponse() {
        val token = signedToken(claims())

        withJwksServer(503, """{"keys":[]}""") { url ->
            val refusal = assertFailsWith<GoogleTokenRejectedException> {
                GoogleIdTokenVerifier(WEB_CLIENT, RemoteGoogleSigningKeys(url), fixedClock).verify(token)
            }
            assertTrue(refusal.message!!.contains("503"), "the refusal records the status: ${refusal.message}")
        }
    }

    @Test
    fun remoteKeysRefuseAKeyDocumentThatIsNotJwks() {
        val token = signedToken(claims())

        withJwksServer(200, """{"keys":[{"kty":"EC","kid":"gh159-test-key"}]}""") { url ->
            assertFailsWith<GoogleTokenRejectedException> {
                GoogleIdTokenVerifier(WEB_CLIENT, RemoteGoogleSigningKeys(url), fixedClock).verify(token)
            }
        }
    }
}
