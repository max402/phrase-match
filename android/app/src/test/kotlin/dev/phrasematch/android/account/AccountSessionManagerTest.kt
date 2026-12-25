package dev.phrasematch.android.account

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-255 (issue #255, part of #4) on the JVM: the per-backend session owner.
 *
 * Every acceptance criterion is proved against fakes that record everything
 * they were asked to do into one shared trace, so each test states the exact
 * sequence of store reads, writes and clears and of identity-client calls —
 * which is also how "no request", "never retried" and "the previous session is
 * kept" are proved: a retried or extra call shows up in the same list.
 *
 * The clock is pinned to [NOW] so an expiry exactly equal to the current instant
 * is expressible, and both stores and clients are the fakes: the Keystore store
 * and the OkHttp client are instrumented and JVM-tested by their own tickets.
 */
class AccountSessionManagerTest {

    // ---- AC1: concurrent callers create one session --------------------------

    @Test
    fun concurrentCallersCreateOneSession() = runTest(UnconfinedTestDispatcher()) {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val gate = CompletableDeferred<Unit>()
        client.anonymousGate = gate
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val first = async { manager.session() }
        val second = async { manager.session() }

        // Both callers are now parked: the first inside the creation request it
        // started, the second behind the mutex rather than starting a second one.
        assertEquals(listOf("store read $BACKEND_KEY", "client createAnonymous"), trace)

        gate.complete(Unit)
        val created = first.await()

        assertEquals("the waiting caller gets the session the first one created", created, second.await())
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "store read $BACKEND_KEY",
            ),
            trace,
        )
        assertEquals(
            "the created session is stored as this installation's",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            storedSession(store),
        )
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- AC2: a live stored session is reused with no request ----------------

    @Test
    fun unexpiredSessionIsReused() {
        val trace = mutableListOf<String>()
        val live = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, live)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val session = runBlocking { manager.session() }

        assertEquals(live, session)
        assertEquals("reusing a live session makes no request at all", listOf("store read $BACKEND_KEY"), trace)
        assertEquals(live, storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- AC3: a session expiring now is replaced -----------------------------

    @Test
    fun expiredSessionIsReplaced() {
        val trace = mutableListOf<String>()
        // The backend's sessions are valid *until* expiresAt, so an instant
        // equal to now is already gone: the one stored here expires exactly then.
        val expiringNow = StoredSession(ANONYMOUS_PRINCIPAL, "gone-anon", NOW, isAccount = false)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, expiringNow)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val replacement = runBlocking { manager.session() }

        assertEquals(StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false), replacement)
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
            ),
            trace,
        )
        assertEquals(replacement, storedSession(store))
    }

    @Test
    fun aSessionThatExpiredEarlierIsReplacedToo() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(
            trace,
            StoredSession(ANONYMOUS_PRINCIPAL, "gone-anon", "2025-12-31T23:59:59Z", isAccount = false),
        )
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val replacement = runBlocking { manager.session() }

        assertEquals(StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false), replacement)
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
            ),
            trace,
        )
    }

    @Test
    fun anUnreadableStoredExpiryIsReplacedNotTrusted() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        // A stored expiry that is not a canonical UTC instant at all — a value
        // some other writer put in the file — cannot be compared against now.
        val store = FakeSessionStore(
            trace,
            StoredSession(ANONYMOUS_PRINCIPAL, "odd-anon", "2026-01-31T00:00", isAccount = false),
        )
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val replacement = runBlocking { manager.session() }

        assertEquals(StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false), replacement)
        assertEquals(
            "a session this build cannot read its expiry from is replaced, never presented",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            storedSession(store),
        )
        assertEquals(1, client.createAnonymousCalls)
    }

    // ---- AC4: sign-in walks nonce, token provider, exchange -------------------

    @Test
    fun signInRunsNonceTokenExchange() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val signedIn = runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }

        assertEquals(
            "the account session the backend issued is what sign-in returns",
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true),
            signedIn,
        )
        assertEquals(
            "nonce, then the ID token for that nonce, then the exchange, then the store",
            listOf(
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            trace,
        )
        assertEquals(StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true), storedSession(store))
        assertEquals("a stored unexpired account session is SignedIn", AccountState.SignedIn, manager.state.value)
    }

    @Test
    fun signInMintsTheAnonymousSessionItNeedsFirst() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val signedIn = runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }

        assertEquals(StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true), signedIn)
        assertEquals(
            "the session a cold start needs is created before the nonce is minted for it",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            trace,
        )
        assertEquals(AccountState.SignedIn, manager.state.value)
    }

    @Test
    fun signInNeverWalksAStaleCredential() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(
            trace,
            StoredSession(ANONYMOUS_PRINCIPAL, "gone-anon", NOW, isAccount = false),
        )
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }

        assertEquals(
            "the nonce and the exchange both run on the fresh session, not the expired one",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            trace,
        )
    }

    // ---- AC5: a rejected exchange keeps the stored session -------------------

    @Test
    fun rejectedExchangeKeepsTheSession() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply { exchangeFailure = ClientFailure.Http(401, null) }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals(401, failure.status)
        assertNull(failure.error)
        assertEquals(
            "the failure surfaces as it came, retried by nobody and followed by no store change",
            listOf(
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            trace,
        )
        assertEquals("the session the user can still use is untouched", base, storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun aRejectedExchangeKeepsAStoredAccountSignedIn() {
        val trace = mutableListOf<String>()
        val account = StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)
        val client = FakeIdentityClient(trace).apply { exchangeFailure = ClientFailure.Http(401, null) }
        val store = FakeSessionStore(trace, account)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        runBlocking { manager.refresh() }
        assertEquals(AccountState.SignedIn, manager.state.value)

        assertThrows(ClientFailure.Http::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals("a refused exchange does not sign the user out", account, storedSession(store))
        assertEquals(AccountState.SignedIn, manager.state.value)
        assertEquals(
            "the nonce and exchange ran once each on the stored account credential, and nothing was written",
            listOf(
                "store read $BACKEND_KEY",
                "store read $BACKEND_KEY",
                "client googleNonce acct-1",
                "idToken nonce-1",
                "client exchangeGoogle acct-1 token-for-nonce-1",
            ),
            trace,
        )
    }

    @Test
    fun aRejectedNonceClearsTheSessionTheBackendNoLongerKnows() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "gone-anon", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply { nonceFailure = ClientFailure.Http(401, null) }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals(401, failure.status)
        assertEquals(
            "the unknown credential goes, and the exchange route is never reached",
            listOf(
                "store read $BACKEND_KEY",
                "client googleNonce gone-anon",
                "store clear $BACKEND_KEY",
            ),
            trace,
        )
        assertNull("nothing is left to authenticate as", storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun aNonceFailureThatIsNotA401KeepsTheSession() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply { nonceFailure = ClientFailure.Unreachable }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        assertThrows(ClientFailure.Unreachable::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals(
            listOf("store read $BACKEND_KEY", "client googleNonce anon-1"),
            trace,
        )
        assertEquals("an unreachable backend is no reason to drop a live session", base, storedSession(store))
    }

    @Test
    fun aFailedSessionCreationIsNotRetried() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace).apply { anonymousFailure = ClientFailure.Unreachable }
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        assertThrows(ClientFailure.Unreachable::class.java) { runBlocking { manager.session() } }

        assertEquals(listOf("store read $BACKEND_KEY", "client createAnonymous"), trace)
        assertNull(storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun anExpiredAccountStopsBeingSignedInWhenItsReplacementFails() {
        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace).apply { anonymousFailure = ClientFailure.Unreachable }
        val store = FakeSessionStore(
            trace,
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true),
        )
        var now = Instant.parse(NOW)
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = now
        }
        val manager = AccountSessionManager(BACKEND_KEY, client, store, clock)

        runBlocking { manager.refresh() }
        assertEquals(AccountState.SignedIn, manager.state.value)

        now = Instant.parse(LATER)
        assertThrows(ClientFailure.Unreachable::class.java) { runBlocking { manager.session() } }

        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun cancellingTheCallerStopsSignInWithoutTouchingTheStore() = runTest(UnconfinedTestDispatcher()) {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace)
        val gate = CompletableDeferred<Unit>()
        client.nonceGate = gate
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val signAttempt = async { manager.signIn { nonce -> mintToken(trace, nonce) } }
        assertEquals(listOf("store read $BACKEND_KEY", "client googleNonce anon-1"), trace)

        signAttempt.cancel()
        // The backend would have answered the nonce request; the caller is gone, and
        // a resumed-but-cancelled nonce call must not write or clear anything.
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue("the sign-in attempt ended as a cancellation", signAttempt.isCancelled)
        assertEquals(
            "nothing after the cancelled nonce call ran — no token, no exchange, no store change",
            listOf("store read $BACKEND_KEY", "client googleNonce anon-1"),
            trace,
        )
        assertEquals("a cancelled sign-in keeps the stored session", base, storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- GH-299 AC2: the restore offer is thrown, not stored -------------------

    @Test
    fun pendingDeletionOffersRestoreAndStoresNothing() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply {
            exchangeFailure = ClientFailure.Http(
                409,
                ApiError("account_deletion_pending", "confirm to restore it", false),
            )
        }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val pending = assertThrows(AccountDeletionPending::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals(
            "the offer replays the very credential the exchange ran on",
            base.credential,
            pending.restore.credential,
        )
        assertEquals(
            "and the very ID token it refused with",
            "token-for-nonce-1",
            pending.restore.idToken,
        )
        assertEquals(
            "the exchange ran once and wrote nothing, and no restore was sent",
            listOf(
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            trace,
        )
        assertEquals("the stored session stays the anonymous one", base, storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun anOfferWithoutTheEnvelopeCodeStaysAPlainHttpFailure() {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply {
            // A 409 whose code this client does not read as an offer.
            exchangeFailure = ClientFailure.Http(409, null)
        }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { manager.signIn { nonce -> mintToken(trace, nonce) } }
        }

        assertEquals(409, failure.status)
        assertEquals(base, storedSession(store))
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            trace,
        )
    }

    // ---- GH-299 AC3: the confirmed restore stores the account session ----------

    @Test
    fun restoreStoresTheAccountSession() = runBlocking {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val restored = manager.restore(PendingRestore("anon-1", "token-for-nonce-1"))

        assertEquals(StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true), restored)
        assertEquals(
            "the refused request is posted to the restore route once, then stored",
            listOf(
                "client restoreGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
            ),
            trace,
        )
        assertEquals(
            "the restored account session is what the store now holds",
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true),
            storedSession(store),
        )
        assertEquals(AccountState.SignedIn, manager.state.value)
    }

    @Test
    fun aFailedRestoreKeepsTheSessionAndIsNotRetried() = runBlocking {
        val trace = mutableListOf<String>()
        val base = StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)
        val client = FakeIdentityClient(trace).apply {
            restoreFailure = ClientFailure.Http(401, null)
        }
        val store = FakeSessionStore(trace, base)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { manager.restore(PendingRestore("anon-1", "token-for-nonce-1")) }
        }

        assertEquals(401, failure.status)
        assertEquals(
            "the restore route ran once and nothing else",
            listOf("client restoreGoogle anon-1 token-for-nonce-1"),
            trace,
        )
        assertEquals("the session the user can still use is untouched", base, storedSession(store))
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- AC6: invalidate only clears the credential it was given -------------

    @Test
    fun invalidateIgnoresAStaleCredential() {
        val trace = mutableListOf<String>()
        val account = StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, account)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        runBlocking { manager.refresh() }
        assertEquals(AccountState.SignedIn, manager.state.value)

        runBlocking { manager.invalidate("a-different-sessions-credential") }

        assertEquals(
            "a credential that is not the stored one changes nothing: no clear, no write, no request",
            listOf("store read $BACKEND_KEY", "store read $BACKEND_KEY"),
            trace,
        )
        assertEquals(account, storedSession(store))
        assertEquals("the signed-in state survives a stale credential", AccountState.SignedIn, manager.state.value)

        runBlocking { manager.invalidate("acct-1") }

        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "store read $BACKEND_KEY",
                "store read $BACKEND_KEY",
                "store clear $BACKEND_KEY",
            ),
            trace,
        )
        assertNull("the matching credential is dropped", storedSession(store))
        assertEquals("dropping the account session leaves Anonymous", AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun invalidatingWithNothingStoredClearsNothing() {
        val trace = mutableListOf<String>()
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, FakeIdentityClient(trace), store, pinnedClock())

        runBlocking { manager.invalidate("anon-1") }

        assertEquals(listOf("store read $BACKEND_KEY"), trace)
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- refresh: the store's verdict, with no request ------------------------

    @Test
    fun refreshReadsTheStoreWithoutARequest() {
        val trace = mutableListOf<String>()
        val account = StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace, account)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        runBlocking { manager.refresh() }

        assertEquals(listOf("store read $BACKEND_KEY"), trace)
        assertEquals(0, client.requestCount)
        assertEquals("a stored unexpired account session reads as signed in", AccountState.SignedIn, manager.state.value)
    }

    // ---- what state may say --------------------------------------------------

    @Test
    fun stateReportsSignedInOnlyForALiveAccountSession() {
        // An unexpired account session: signed in.
        assertEquals(
            stateForStored(StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)),
            AccountState.SignedIn,
        )
        // The same account session at or past its expiry: nobody's signed-in state any more.
        assertEquals(
            stateForStored(StoredSession(ACCOUNT_PRINCIPAL, "acct-1", NOW, isAccount = true)),
            AccountState.Anonymous,
        )
        // A live session that is this installation's anonymous one.
        assertEquals(
            stateForStored(StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false)),
            AccountState.Anonymous,
        )
        // Nothing stored at all.
        assertEquals(stateForStored(null), AccountState.Anonymous)
    }

    @Test
    fun aFreshManagerStartsAnonymousUntilItHasReadTheStore() {
        val trace = mutableListOf<String>()
        val store = FakeSessionStore(
            trace,
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true),
        )
        val manager = AccountSessionManager(BACKEND_KEY, FakeIdentityClient(trace), store, pinnedClock())

        assertEquals("nothing has been read yet, so nothing is claimed", AccountState.Anonymous, manager.state.value)

        runBlocking { manager.refresh() }
        assertEquals(AccountState.SignedIn, manager.state.value)
    }

    // ---- helpers ---------------------------------------------------------------

    /** The instant every clock here is pinned to. */
    private fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

    /** Hands a minted nonce to the fake ID-token provider, recording the call. */
    private fun mintToken(trace: MutableList<String>, nonce: String): String {
        trace += "idToken $nonce"
        return "token-for-$nonce"
    }

    /** The session [store] holds for [BACKEND_KEY], read without joining the trace. */
    private fun storedSession(store: FakeSessionStore): StoredSession? = store.snapshot()

    /** The state a fresh manager reports once it has read [session] from its store. */
    private fun stateForStored(session: StoredSession?): AccountState {
        val trace = mutableListOf<String>()
        val store = FakeSessionStore(trace, session)
        val manager = AccountSessionManager(BACKEND_KEY, FakeIdentityClient(trace), store, pinnedClock())
        runBlocking { manager.refresh() }
        return manager.state.value
    }

    /** The identity client under test is told about, with every call recorded into [trace]. */
    private class FakeIdentityClient(private val trace: MutableList<String>) : IdentityClient {

        /** Set to park [createAnonymous] until the test completes it. */
        var anonymousGate: CompletableDeferred<Unit>? = null

        /** Set to park [googleNonce] until the test completes it. */
        var nonceGate: CompletableDeferred<Unit>? = null

        /** Set to make the named route refuse with this failure. */
        var anonymousFailure: Throwable? = null
        var nonceFailure: Throwable? = null
        var exchangeFailure: Throwable? = null
        var restoreFailure: Throwable? = null

        /** The session each creation route answers with. */
        var anonymousSession = IssuedSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER)
        var accountSession = IssuedSession(ACCOUNT_PRINCIPAL, "acct-1", LATER)
        var nonce = IssuedNonce("nonce-1", LATER)

        /** How many anonymous sessions were created, for the one-session rules. */
        var createAnonymousCalls = 0
            private set

        /** Every request made here, anonymous creations included. */
        var requestCount = 0
            private set

        override suspend fun createAnonymous(): IssuedSession {
            trace += "client createAnonymous"
            createAnonymousCalls += 1
            requestCount += 1
            anonymousGate?.await()
            anonymousFailure?.let { throw it }
            return anonymousSession
        }

        override suspend fun current(credential: String): CurrentSession {
            trace += "client current $credential"
            throw UnsupportedOperationException("the session owner resolves no credential itself")
        }

        override suspend fun googleNonce(credential: String): IssuedNonce {
            trace += "client googleNonce $credential"
            requestCount += 1
            nonceGate?.await()
            nonceFailure?.let { throw it }
            return nonce
        }

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client exchangeGoogle $credential $idToken"
            requestCount += 1
            exchangeFailure?.let { throw it }
            return accountSession
        }

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client restoreGoogle $credential $idToken"
            requestCount += 1
            restoreFailure?.let { throw it }
            return accountSession
        }

        override suspend fun deleteAccount(credential: String) {
            trace += "client deleteAccount $credential"
            throw UnsupportedOperationException("the session owner deletes no account itself")
        }
    }

    /** The session store under test is told about, recording into the same [trace]. */
    private class FakeSessionStore(
        private val trace: MutableList<String>,
        initial: StoredSession? = null,
    ) : SessionCredentialStore {

        private var stored: StoredSession? = initial

        /** The stored session as it stands now, without joining the trace. */
        fun snapshot(): StoredSession? = stored

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the manager asked for another backend: $backendKey" }
            trace += "store read $backendKey"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the manager wrote another backend: $backendKey" }
            trace += "store write $backendKey ${session.credential} " +
                (if (session.isAccount) "account" else "anonymous")
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the manager cleared another backend: $backendKey" }
            trace += "store clear $backendKey"
            stored = null
        }
    }

    private companion object {

        /** The one backend every manager here owns. */
        const val BACKEND_KEY = "https://pilot.example.org/pm"

        /** The instant every clock here is pinned to, in the backend's canonical UTC form. */
        const val NOW = "2026-01-01T00:00:00Z"

        /** An instant still ahead of [NOW]: 30 days of session life, as the backend issues it. */
        const val LATER = "2026-01-31T00:00:00Z"

        const val ANONYMOUS_PRINCIPAL = "11111111-1111-1111-1111-111111111111"
        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
    }
}
