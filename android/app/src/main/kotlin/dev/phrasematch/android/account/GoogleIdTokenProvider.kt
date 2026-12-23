package dev.phrasematch.android.account

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import dev.phrasematch.android.BuildConfig

/** Hands the backend's single-use sign-in nonce to the identity provider and
 *  returns the Google ID token minted for it (GH-257, part of #4).
 *
 *  The provider is the one piece of the sign-in exchange a JVM test replaces
 *  with a fake: CI has no Google account, so [AccountViewModel] takes one of
 *  these and decides nothing itself. The [activityContext] travels with the
 *  request because the credential manager shows its sheet on an activity,
 *  which is why the implementation never captures a context of its own. */
fun interface GoogleIdTokenProvider {
    suspend fun idToken(activityContext: Context, nonce: String): String
}

/** The user closed the Google sign-in sheet without choosing an account.
 *  The caller reports nothing for it: a cancellation is not a failure. */
class GoogleSignInCancelled : Exception()

/** The real [GoogleIdTokenProvider]: the credential manager's
 *  GetSignInWithGoogleOption flow, carrying the minted nonce and the build's
 *  Google OAuth client id ([BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID], supplied
 *  with `-PpmGoogleServerClientId`) as the request's audience.
 *
 *  The credential manager's own cancellation exception becomes
 *  [GoogleSignInCancelled]; every other credential-manager failure surfaces
 *  as it came, so the caller reports it as a sign-in failure. An answer that
 *  is not one of the Google ID token credential types — the plain one or the
 *  sign-in-with-Google subtype — is an unexpected shape, not a cancellation,
 *  and fails the same way. */
class CredentialManagerIdTokenProvider : GoogleIdTokenProvider {

    override suspend fun idToken(activityContext: Context, nonce: String): String {
        val credentialManager = CredentialManager.create(activityContext)
        val request = GetCredentialRequest(
            listOf(
                GetSignInWithGoogleOption.Builder(BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID)
                    .setNonce(nonce)
                    .build(),
            ),
        )
        val credential = try {
            credentialManager.getCredential(activityContext, request).credential
        } catch (cancelled: GetCredentialCancellationException) {
            throw GoogleSignInCancelled()
        }
        return if (credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL ||
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL
        ) {
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } else {
            error("the credential manager answered with ${credential.type}, not a Google ID token")
        }
    }
}