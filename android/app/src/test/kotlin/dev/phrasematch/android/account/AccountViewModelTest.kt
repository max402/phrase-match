package dev.phrasematch.android.account

import android.content.ContextWrapper
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-257 (issue #257, part of #4) on the JVM: the Settings account section's
 * view model over the real [AccountSessionManager].
 *
 * The sign-in exchange runs through the production session owner — a fake
 * identity client and a fake session store record every call into one shared
 * trace, and the fake [GoogleIdTokenProvider] records the nonce it was handed
 * and whether the attempt had already been published. That trace is what
 * proves the ACs: "the provider received the server's nonce" is the recorded
 * nonce equal to the one the fake backend minted, and the silent and failed
 * outcomes are the final [AccountUiState] beside the exact calls that ran.
 *
 * CI has no Google account, so the credential-manager provider is never used
 * here.
 */
class AccountViewModelTest {

    // ---- AC1: a successful sign-in ends signed in with the server's nonce --

    @Test
    fun signInPassesTheNonceAndEndsSignedIn() = accountTest { harness ->
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the provider was handed the nonce the backend minted for this session",
            "nonce-1",
            harness.providerSeenNonce,
        )
        assertTrue(
            "the attempt was published before the provider was called, so the screen " +
                "shows it while the credential manager's sheet is up",
            harness.inProgressWhenProviderCalled,
        )
        assertEquals(
            "session, nonce, ID token for that nonce, exchange, account session stored",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            harness.trace,
        )
        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
    }

    // ---- AC2: a cancelled sign-in is silent ---------------------------------

    @Test
    fun cancelledSignInIsSilent() = accountTest { harness ->
        harness.providerFailure = GoogleSignInCancelled()

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the cancelled attempt stops at the provider: no exchange, no store change",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
            ),
            harness.trace,
        )
        assertFalse("a cancellation signs nobody in", harness.state.signedIn)
        assertFalse("a cancellation is not a failure: nothing is shown", harness.state.failed)
        assertFalse(harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- AC3: a rejected exchange fails without staying in flight -----------

    @Test
    fun rejectedExchangeShowsFailure() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(401, null)

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the rejected exchange ran once and wrote no account session",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("a rejected exchange is a failure the section shows", harness.state.failed)
        assertFalse("the attempt is over, so nothing is in flight", harness.state.inProgress)
        assertFalse(harness.state.signedIn)
        assertEquals(
            "the session the user can still use is untouched",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC4: the offer asks, it does not restore ----------------------

    @Test
    fun pendingDeletionAsksBeforeRestoring() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the exchange ran once and offered the restore: no restore request followed",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("the section asks whether to restore", harness.state.restoreOffered)
        assertFalse("the writer is not signed in yet", harness.state.signedIn)
        assertFalse("an offer is not a failure", harness.state.failed)
        assertFalse("the attempt is over, so nothing is in flight", harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
        assertEquals(
            "the session the writer can still use is untouched",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC5: confirming restores once ---------------------------------

    @Test
    fun confirmRestoreSignsIn() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        // Tapped twice: the request is taken and the field cleared before it
        // goes out, so the second tap has nothing left to send.
        harness.viewModel.confirmRestore()
        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "one restore request replays the refused exchange and stores its answer",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "client restoreGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            harness.trace,
        )
        assertTrue("the confirmed restore signs the writer in", harness.state.signedIn)
        assertFalse("the question is answered, so the dialog is gone", harness.state.restoreOffered)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
    }

    // ---- GH-299 AC6: declining sends nothing ----------------------------------

    @Test
    fun declineRestoreSendsNothing() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        harness.viewModel.declineRestore()
        // A confirmation arriving after the refusal has nothing left to send.
        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "the declined offer sends no restore request at all",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertFalse(harness.state.restoreOffered)
        assertFalse("declining signs nobody in", harness.state.signedIn)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
        assertEquals(
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC7: a refused restore is a failure ---------------------------

    @Test
    fun failedRestoreShowsError() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.client.restoreFailure = ClientFailure.Http(401, null)
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "the restore route ran once after the offer and is not retried",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "client restoreGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("a refused restore is a failure the section shows", harness.state.failed)
        assertFalse("the question is over, so the dialog is gone", harness.state.restoreOffered)
        assertFalse("the refused restore signed nobody in", harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- GH-299: a new sign-in drops an unanswered offer ----------------------

    @Test
    fun aNewSignInDropsTheUnansweredOffer() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        harness.client.exchangeFailure = null
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertFalse("the second attempt answered the question by replacing it", harness.state.restoreOffered)
        assertTrue(harness.state.signedIn)
        assertEquals(
            "the second attempt signed in without restoring the first offer",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            harness.trace,
        )
    }

    // ---- the screen's entry point -------------------------------------------

    @Test
    fun startSignInRunsTheAttemptInTheViewModelScope() = accountTest { harness ->
        harness.viewModel.startSignIn(ContextWrapper(null))
        advanceUntilIdle()

        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
    }

    // ---- harness ------------------------------------------------------------

    /** A JVM unit test has no Android runtime, and the fake provider never
     *  reads the context it is handed: an erased null stands in for one. The
     *  cast goes through a type parameter so the compiler inserts no null
     *  check on it. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> standIn(): T = null as T

    /** Run [body] against a [Harness] whose main dispatcher is the test
     *  dispatcher, letting the view model's collector attach before the body
     *  runs. */
    private fun accountTest(body: suspend TestScope.(Harness) -> Unit) {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val harness = Harness()
                advanceUntilIdle()
                body(harness)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** The production session owner over fakes, plus the fake provider and
     *  the view model under test — every collaborator recording into [trace]. */
    private inner class Harness {

        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        /** The nonce the fake provider was last handed. */
        var providerSeenNonce: String? = null

        /** Whether `inProgress` was already true when the provider was called. */
        var inProgressWhenProviderCalled: Boolean = false

        /** Set to make the fake provider fail; the exchange fails via [client]. */
        var providerFailure: Throwable? = null

        val provider = GoogleIdTokenProvider { _, nonce ->
            trace += "idToken $nonce"
            providerSeenNonce = nonce
            inProgressWhenProviderCalled = viewModel.state.value.inProgress
            providerFailure?.let { throw it }
            "token-for-$nonce"
        }

        /** The lines the view model logged, kept out of the call [trace]. */
        val logs = mutableListOf<String>()

        val viewModel: AccountViewModel = AccountViewModel(manager, provider) { logs += it }

        /** The state on screen right now, read from the flow itself. */
        val state: AccountUiState get() = viewModel.state.value
    }

    private fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

    /** The identity client under test is told about, recording into [trace]. */
    private class FakeIdentityClient(private val trace: MutableList<String>) : IdentityClient {

        /** Set to make the exchange route refuse with this failure. */
        var exchangeFailure: Throwable? = null

        /** Set to make the restore route refuse with this failure. */
        var restoreFailure: Throwable? = null

        override suspend fun createAnonymous(): IssuedSession {
            trace += "client createAnonymous"
            return IssuedSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER)
        }

        override suspend fun current(credential: String): CurrentSession {
            trace += "client current $credential"
            throw UnsupportedOperationException("the sign-in flow resolves no credential")
        }

        override suspend fun googleNonce(credential: String): IssuedNonce {
            trace += "client googleNonce $credential"
            return IssuedNonce("nonce-1", LATER)
        }

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client exchangeGoogle $credential $idToken"
            exchangeFailure?.let { throw it }
            return IssuedSession(ACCOUNT_PRINCIPAL, "acct-1", LATER)
        }

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client restoreGoogle $credential $idToken"
            restoreFailure?.let { throw it }
            return IssuedSession(ACCOUNT_PRINCIPAL, "acct-1", LATER)
        }
    }

    /** The session store under test is told about, recording into [trace]. */
    private class FakeSessionStore(private val trace: MutableList<String>) : SessionCredentialStore {

        private var stored: StoredSession? = null

        fun snapshot(): StoredSession? = stored

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the view model asked another backend: $backendKey" }
            trace += "store read $backendKey"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the view model wrote another backend: $backendKey" }
            trace += "store write $backendKey ${session.credential} " +
                (if (session.isAccount) "account" else "anonymous")
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the view model cleared another backend: $backendKey" }
            trace += "store clear $backendKey"
            stored = null
        }
    }

    private companion object {

        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val NOW = "2026-01-01T00:00:00Z"
        const val LATER = "2026-01-31T00:00:00Z"

        const val ANONYMOUS_PRINCIPAL = "11111111-1111-1111-1111-111111111111"
        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
    }
}