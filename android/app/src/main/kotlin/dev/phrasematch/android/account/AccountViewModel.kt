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
 *  configured.
 *
 *  [restoreOffered] is GH-299's pending question: the last sign-in met the
 *  backend's `account_deletion_pending` offer, so the section asks the writer
 *  whether to restore the account. It is never true alongside a failed or an
 *  in-flight attempt. */
data class AccountUiState(
    val signedIn: Boolean = false,
    val inProgress: Boolean = false,
    val failed: Boolean = false,
    val configured: Boolean = BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID.isNotEmpty(),
    val restoreOffered: Boolean = false,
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
 *  GH-299 adds the account's restore offer: a sign-in that meets the
 *  `account_deletion_pending` 409 raises [AccountUiState.restoreOffered] and
 *  holds the refused request, and the two answers are [confirmRestore] and
 *  [declineRestore]. The dialog never runs inside the session owner's mutex —
 *  the request is held while the writer decides.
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

    /** GH-299: the request the backend offered to restore, held while the
     *  dialog is open. In memory only, never logged and never persisted: if
     *  this process dies the offer is lost and the writer signs in again.
     *  Cleared when a restore is confirmed or declined, and by any new sign-in. */
    private var pendingRestore: PendingRestore? = null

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
     *  A failure is never retried.
     *
     *  GH-299: an attempt that meets the backend's restore offer is not a
     *  failure — it leaves [AccountUiState.restoreOffered] true with the
     *  request held for [confirmRestore]. Any new attempt drops an offer this
     *  one has not answered yet. */
    suspend fun signIn(activityContext: Context) {
        pendingRestore = null
        _state.update { it.copy(inProgress = true, failed = false, restoreOffered = false) }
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
        } catch (pending: AccountDeletionPending) {
            // GH-299: the account is awaiting deletion inside its recovery
            // window. Nothing failed and nothing was stored; the writer decides.
            pendingRestore = pending.restore
            _state.update { it.copy(inProgress = false, failed = false, restoreOffered = true) }
            emitLog("sign-in offered a restore")
        } catch (failure: Throwable) {
            _state.update { it.copy(inProgress = false, failed = true) }
            // The class only: a message could carry a token or an address.
            emitLog("sign-in failed: ${failure.javaClass.simpleName}")
        }
    }

    /** Carry out the writer's confirmation of the restore offer (GH-299).
     *
     *  Does nothing when nothing is pending. Otherwise the held request is
     *  taken and the field cleared *before* the request goes out, so a second
     *  confirmation cannot send it twice, and the dialog closes. The restore
     *  then runs in the view model's own scope: a success needs no write here —
     *  the session owner's own state turns [AccountUiState.signedIn] true —
     *  and any other failure sets [AccountUiState.failed] without being retried.
     *  A coroutine cancellation is rethrown after resetting `inProgress`. */
    fun confirmRestore() {
        workScope.launch {
            val pending = pendingRestore ?: return@launch
            pendingRestore = null
            _state.update { it.copy(restoreOffered = false, inProgress = true) }
            emitLog("restore confirmed")
            try {
                account.restore(pending)
                _state.update { it.copy(inProgress = false) }
                emitLog("restore completed")
            } catch (cancellation: CancellationException) {
                _state.update { it.copy(inProgress = false) }
                throw cancellation
            } catch (failure: Throwable) {
                _state.update { it.copy(inProgress = false, failed = true) }
                // The class only: a message could carry a token or an address.
                emitLog("restore failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    /** Drop the restore offer without answering it (GH-299): the held request
     *  goes, the dialog closes, and no request is made — the writer stays on
     *  the session this installation already has. */
    fun declineRestore() {
        pendingRestore = null
        _state.update { it.copy(restoreOffered = false) }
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