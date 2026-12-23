package dev.phrasematch.android.account

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.phrasematch.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The log tag every sign-in transition is reported under. */
private const val ACCOUNT_LOG_TAG = "PhraseMatchAccount"

/** What the Settings account section shows (GH-257, part of #4).
 *
 *  [signedIn] mirrors this backend's session owner: it is true only while the
 *  stored session is the caller's account, and it can turn true from a
 *  sign-in that lands after this state was first composed. [inProgress] is one
 *  sign-in attempt in flight. [failed] is the last attempt ending in something
 *  other than success or a user cancellation — a cancellation shows nothing,
 *  so it never sets this. [configured] is whether this build carries a Google
 *  client id at all ([BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID]); with none, the
 *  sign-in button is disabled and the section says the feature is not
 *  configured. */
data class AccountUiState(
    val signedIn: Boolean = false,
    val inProgress: Boolean = false,
    val failed: Boolean = false,
    val configured: Boolean = BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID.isNotEmpty(),
)

/** Drives the Settings account section's one action (GH-257, part of #4):
 *  [signIn], the Google exchange the [AccountSessionManager] walks.
 *
 *  The signed-in half of [state] is derived from the session owner's own
 *  [AccountSessionManager.state] — collected from construction, so a session
 *  that arrives signed in (a stored account session) or turns signed in (an
 *  exchange that lands) is reflected without this type deciding anything
 *  itself. The attempt half is written around the one [signIn] call:
 *  `inProgress` and a cleared `failed` are published *before* the provider is
 *  asked for a token, so the screen shows the attempt while the credential
 *  manager's sheet is up, and the terminal write publishes `inProgress` back
 *  to false — a [GoogleSignInCancelled] silently (signedIn stays whatever the
 *  session owner says, failed stays false), any other failure as `failed`.
 *  A coroutine cancellation is rethrown after resetting `inProgress`, like
 *  every other guarded path here.
 *
 *  @param account the session owner this backend's sign-in runs through.
 *  @param idTokenProvider the identity provider the minted nonce goes to; the
 *      JVM tests replace it with a fake, production with the credential
 *      manager (see [AccountViewModelFactory]). */
class AccountViewModel(
    private val account: AccountSessionManager,
    private val idTokenProvider: GoogleIdTokenProvider,
    private val emitLog: (String) -> Unit = { line -> Log.d(ACCOUNT_LOG_TAG, line) },
) : ViewModel() {

    private val _state = MutableStateFlow(AccountUiState())

    /** Everything the account section shows, current and every later change. */
    val state: StateFlow<AccountUiState> = _state.asStateFlow()

    /** Everything asynchronous this type observes. Its dispatching on
     *  [Dispatchers.Main] is cancelled with the view model in [onCleared]. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        workScope.launch {
            account.state.collect { accountState ->
                _state.update { it.copy(signedIn = accountState == AccountState.SignedIn) }
            }
        }
    }

    /** [signIn] in the view model's own scope, so the attempt and its outcome
     *  survive the screen being recreated (a rotation). */
    fun startSignIn(activityContext: Context) {
        workScope.launch { signIn(activityContext) }
    }

    /** Run one sign-in against [account]:the session owner mints the nonce
     *  and walks the exchange, and [idTokenProvider] supplies the ID token
     *  for the nonce it is handed.
     *
     *  Publishes the attempt first, then the outcome: a cancellation of the
     *  Google sheet leaves nothing on screen, any other failure sets
     *  [AccountUiState.failed], and a success needs no write here — the
     *  session owner's own state is what turns [AccountUiState.signedIn] true.
     *  A failure is never retried. */
    suspend fun signIn(activityContext: Context) {
        _state.update { it.copy(inProgress = true, failed = false) }
        emitLog("sign-in started")
        try {
            account.signIn { nonce -> idTokenProvider.idToken(activityContext, nonce) }
            _state.update { it.copy(inProgress = false, failed = false) }
            emitLog("sign-in completed")
        } catch (cancelled: GoogleSignInCancelled) {
            // The user closed the sheet: not a failure, nothing to show.
            _state.update { it.copy(inProgress = false, failed = false) }
            emitLog("sign-in cancelled")
        } catch (cancellation: CancellationException) {
            _state.update { it.copy(inProgress = false) }
            throw cancellation
        } catch (failure: Throwable) {
            _state.update { it.copy(inProgress = false, failed = true) }
            // The class only: a message could carry a token or an address.
            emitLog("sign-in failed: ${failure.javaClass.simpleName}")
        }
    }

    override fun onCleared() {
        workScope.cancel()
        super.onCleared()
    }
}

/** Builds the [AccountViewModel] of one backend session: the session's own
 *  [AccountSessionManager][BackendSession.account] and the real credential
 *  manager provider. One factory instance belongs to one session — the
 *  caller keys the ViewModel by the session identity, so a replaced backend
 *  gets a fresh view model that can never read another backend's stored
 *  credential. */
class AccountViewModelFactory(
    private val account: AccountSessionManager,
    private val idTokenProvider: GoogleIdTokenProvider = CredentialManagerIdTokenProvider(),
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        AccountViewModel(account, idTokenProvider) as T
}