package dev.phrasematch.android.sharing

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.R
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.app.LookupViewModelFactory
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.lookup.LookupViewModel
import dev.phrasematch.android.settings.SettingsActivity
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The compact lookup screen another app opens (GH-58.11, issue #85).
 *
 * # Why this is its own activity
 *
 * A writer reaches PhraseMatch from a Share sheet or a text-selection menu while
 * they are in the middle of something else. Reusing `MainActivity` for that
 * would mean either replacing what they already had on that screen — a draft
 * they had typed, a result they were reading — or making one screen hold two
 * lookups at once. This activity owns its own [LookupViewModel] in its own
 * ViewModelStore, so whatever the main activity holds is untouched by anything
 * done here, and Done finishes back to the app that shared the text instead of
 * leaving the writer inside PhraseMatch.
 *
 * Both activities read the *same* application-owned [AppContainer] through the
 * application instance — the one settings store, the one backend session, the
 * one Room database — so a lookup completed here lands in the same device
 * history the main activity shows, and an endpoint configured in Settings is
 * this screen's session as soon as the container publishes it.
 *
 * # What an intent may be
 *
 * Two `DEFAULT`-category filters: `ACTION_SEND` and `ACTION_PROCESS_TEXT`, each
 * accepting `text/plain` only. Each action's own extra is what becomes the
 * field's text, [IncomingTextParser] is the only decision about a hand-off, and
 * [readIncoming] is this activity's only reading of the Intent — it reads the
 * extras and the `ClipData` defensively and never dereferences a URI, so an
 * attachment or a `content://`-only hand-off is refused rather than opened.
 *
 * # What receiving text does, and does not, do
 *
 * Prefilling is not submitting: a hand-off puts text in the field and sends
 * nothing. A lookup stays an explicit act, run by the same coordinator the main
 * screen uses, under the same phrase-admission rule — so a blank, overlong or
 * control-character-laden hand-off is refused by that rule, in the main
 * screen's own words, when the writer submits it.
 *
 * A genuinely new intent — a second share while this screen is already up — is a
 * new lookup, never a repaint of the old one: [SharedLookupHost] retires the
 * running operation and adopts a fresh view model, so the previous hand-off's
 * result cannot be shown beside the new text. A configuration change is not a
 * new intent, and the host is what keeps that distinction true across recreation:
 * it survives with the request it was running and the field's text intact, and
 * it is what stops the launch intent from being read a second time.
 *
 * # What leaving returns
 *
 * Done, and Back, stop what the current shared lookup still has in flight and
 * finish without setting a result Intent at all, so the app that shared the text
 * keeps the selection it had: this activity never answers a text-selection
 * request with replacement text, whether the caller asked for an editable or a
 * read-only hand-off. */
class TextLookupActivity : ComponentActivity() {

    /** The application-owned container this activity's view model is built from. */
    private val container: AppContainer
        get() = (application as PhraseMatchApplication).container

    /** The host the compact screen renders from, owned by this activity.
     *
     *  The store's default key means a configuration change hands back the *same*
     *  host — and with it the same running [LookupViewModel] and the same field
     *  text — which is what makes rotation preserve an in-flight shared lookup
     *  without sending it a second time. */
    private val host: SharedLookupHost by lazy {
        ViewModelProvider(this, SharedLookupHost.Factory(container))[SharedLookupHost::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The launch intent is read once per hand-off: a recreated activity has a
        // host that already read it, and reading it again would put the shared
        // text back over whatever the writer had changed the field to.
        if (!host.hasIncoming) host.deliver(readIncoming(intent))

        // Back does what Done does. Registering the callback is how this activity
        // makes that true under predictive back, where the system asks the app
        // what a back press means instead of assuming a plain finish.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = leave()
            },
        )

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                    SharedLookupRoute(
                        container = container,
                        host = host,
                        onOpenSettings = ::openSettings,
                        onDone = ::leave,
                    )
                }
            }
        }
    }

    /** Take a hand-off delivered to this running instance as a new lookup.
     *
     *  The platform routes a repeat share here because the activity is `singleTop`
     *  — which is why this override exists at all — and every delivery is treated
     *  as genuinely new: the previous shared lookup is cancelled and its state
     *  retired, and the new text is prefilled once. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        host.deliver(readIncoming(intent))
    }

    // ---- leaving and configuring ----------------------------------------------

    /** Stop what the current shared lookup has in flight, and go back to the app
     *  that handed the text over.
     *
     *  No result Intent is set — not for Done, not for Back, and never
     *  `EXTRA_PROCESS_TEXT` — so a caller that started this activity for a result
     *  gets the ordinary cancelled result with no data and keeps its selection. */
    private fun leave() {
        host.stopCurrentLookup()
        finish()
    }

    /** The app's real Settings screen, over the same container this lookup runs
     *  against.
     *
     *  An unconfigured hand-off reaches it from beside its refusal. Saving an
     *  endpoint republishes the container's session, [SharedLookupHost] adopts
     *  it, and the writer comes back to a field that is ready to submit. */
    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    // ---- reading the intent ----------------------------------------------------

    /** Read [intent] as one piece of plain text, safely.
     *
     *  Neither the extras nor the clip is guaranteed readable: an app can put a
     *  Parcelable in the bundle that this class loader cannot resolve, which the
     *  platform reports as a `BadParcelableException` *thrown from the first
     *  read* rather than as an absent value, and a malformed clip cannot be
     *  walked at all. Both are reported as [IncomingTextRejection.UNREADABLE_INTENT]
     *  instead of being allowed to crash the hand-off.
     *
     *  Clip items are *counted*, never resolved: `getText()` reports the
     *  plain-text representation an item already carries, and an item that holds
     *  only a URI stays something this app refuses. Nothing here opens a URI, so
     *  an attachment cannot make this activity read another app's provider.
     *
     *  An extra plus one `ClipData` item carrying the same text is counted as one
     *  item, because that is how the platform delivers a single shared value —
     *  the extra and the clip are two representations of one thing, not two
     *  things to look up. */
    private fun readIncoming(intent: Intent): Result<IncomingText> {
        val action = intent.action
        val extraName = when (action) {
            Intent.ACTION_SEND -> Intent.EXTRA_TEXT
            Intent.ACTION_PROCESS_TEXT -> Intent.EXTRA_PROCESS_TEXT
            else -> null
        }

        val text: CharSequence?
        val hasStream: Boolean
        try {
            text = if (extraName == null) null else intent.getCharSequenceExtra(extraName)
            hasStream = intent.hasExtra(Intent.EXTRA_STREAM)
        } catch (unreadable: RuntimeException) {
            return unreadableIntent()
        }

        val plainTexts = mutableListOf<String>()
        var nonPlainTextItems = 0
        try {
            val clip: ClipData? = intent.clipData
            if (clip != null) {
                for (index in 0 until clip.itemCount) {
                    val item = clip.getItemAt(index)
                    val itemText = item?.text?.toString()
                    // An item that carries a URI or an Intent alongside its text is
                    // not a plain-text hand-off: its attachment is the reason it was
                    // shared, and this activity refuses rather than ignores it.
                    if (itemText == null || item.uri != null || item.intent != null) {
                        nonPlainTextItems += 1
                    } else {
                        plainTexts += itemText
                    }
                }
            }
        } catch (unreadable: RuntimeException) {
            return unreadableIntent()
        }

        val oneValueTwoRepresentations =
            text != null && plainTexts.size == 1 && plainTexts[0] == text.toString()
        val itemCount = if (oneValueTwoRepresentations) {
            1
        } else {
            (if (text != null) 1 else 0) + plainTexts.size
        }

        return IncomingTextParser.parse(
            action = action,
            mimeType = intent.type,
            text = text,
            hasAttachments = hasStream || nonPlainTextItems > 0,
            itemCount = itemCount,
        )
    }

    private fun unreadableIntent(): Result<IncomingText> =
        Result.failure(IncomingTextRejectedException(IncomingTextRejection.UNREADABLE_INTENT))
}

/** Owns the one shared lookup this compact activity is showing (GH-58.11,
 *  issue #85).
 *
 * # Why a host owns the view model
 *
 * [LookupViewModel] is one submission's owner and has no reset: starting a clean
 * lookup means making a fresh one, and stopping the old one means closing it. A
 * hand-off from another app needs exactly that — a new intent must not inherit
 * the previous hand-off's result — while a configuration change must not.
 * Holding the current view model in a host that outlives the activity is what
 * separates the two: the host survives recreation and hands back the same running
 * view model, and only a real delivery replaces it.
 *
 * The host also owns the field's text across a *session* replacement. Changing
 * backend cancels the session a lookup was running against (issue #79), and the
 * view model built for that session goes with it; the text the writer is looking
 * at is not something the session produced, so it is carried onto the fresh view
 * model built from the new session. A target-only change never gets here, because
 * it keeps the session — and the running lookup — alive.
 *
 * # What it never does
 *
 * It never submits. Prefilling, adopting a session and rotating a device all
 * leave the request count where it was: only an explicit submission on the screen
 * sends anything. */
class SharedLookupHost(
    private val container: AppContainer,
    private val clock: Clock = Clock.systemUTC(),
) : ViewModel() {

    /** The view model one backend session runs this screen's lookup against —
     *  the app's own coordinator, built through the same factory the main
     *  activity's lookup destination uses. */
    private val newLookup: (BackendSession?) -> LookupViewModel = { session ->
        LookupViewModelFactory(session, container.networkMonitor, clock)
            .create(LookupViewModel::class.java)
    }

    /** Hosts the session observation. [Dispatchers.Main.immediate] so a delivery
     *  and a session change land on the screen in the order they happened, with
     *  no posted step in between that a rotation could interleave with. */
    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var incomingRead = false

    private val _rejection = MutableStateFlow<IncomingTextRejection?>(null)

    /** Why the current hand-off was refused, or null when it carried usable text. */
    val rejection: StateFlow<IncomingTextRejection?> = _rejection.asStateFlow()

    private val _lookup = MutableStateFlow(newLookup(container.session.value))

    /** The view model the screen renders, and which every action below acts on.
     *
     *  Replaced — never reset in place — when a new hand-off arrives or when the
     *  session it was built from is replaced. */
    val lookup: StateFlow<LookupViewModel> = _lookup.asStateFlow()

    /** The session identity [lookup] was built from, or null for no session. */
    private var lookupSessionId: UUID? = container.session.value?.id

    /** True once the launch intent has been read, so a recreated activity does not
     *  read it a second time and prefill over the writer's own edits. */
    val hasIncoming: Boolean
        get() = incomingRead

    init {
        hostScope.launch {
            container.session.collect(::onSession)
        }
    }

    /** Take one hand-off as the lookup this screen is now showing.
     *
     *  The previous operation is retired first — its stream, its cache read and
     *  its screen state — so nothing the retired hand-off had in flight can land
     *  beside the new text. A refusal leaves the field empty rather than keeping
     *  the retired hand-off's text, because that text belongs to a lookup this
     *  screen is no longer showing. */
    fun deliver(result: Result<IncomingText>) {
        incomingRead = true
        val delivered = result.getOrNull()
        _rejection.value = (result.exceptionOrNull() as? IncomingTextRejectedException)?.rejection
        adopt(session = container.session.value, phrase = delivered?.phrase.orEmpty())
    }

    /** Replace the current lookup with one built from [session], keeping the text
     *  the field holds.
     *
     *  Only a *different* backend reaches here: an equivalent spelling and every
     *  target-only change keep the live session, and with it this view model and
     *  any request it is running. The view model of a cancelled session has
     *  already had everything it started cancelled with it, so closing it here is
     *  tidiness rather than the cancellation itself. */
    private fun onSession(session: BackendSession?) {
        if (session?.id == lookupSessionId) return
        adopt(session, _lookup.value.state.value.phrase)
    }

    /** Close the view model being replaced and publish the one built from
     *  [session] holding [phrase], in that order, so no observer ever sees the
     *  replacement's empty field before its text. */
    private fun adopt(session: BackendSession?, phrase: String) {
        val previous = _lookup.value
        val next = newLookup(session)
        next.setPhrase(phrase)
        lookupSessionId = session?.id
        _lookup.value = next
        previous.close()
    }

    /** Put [phrase] in the field. Nothing else changes: typing neither starts a
     *  lookup nor discards what the last one produced. */
    fun setPhrase(phrase: String) {
        _lookup.value.setPhrase(phrase)
    }

    /** Submit exactly what the field holds. */
    fun submit() {
        val current = _lookup.value
        current.submit(current.state.value.phrase)
    }

    /** Stop watching the running lookup, and stop it. */
    fun cancel() {
        _lookup.value.cancel()
    }

    /** Ask for the last submission again, on explicit action only. */
    fun retry() {
        _lookup.value.retry()
    }

    /** Leave: end what the current lookup has in flight.
     *
     *  [LookupViewModel.cancel] retires the submission and closes its stream while
     *  the view model itself stays open, so a write its completion already started
     *  keeps running and finishes its device-history row. Closing does take that
     *  write with it — [adopt] closes the view model it replaces and [onCleared]
     *  closes the last one, and [LookupViewModel.close] cancels the scope those
     *  writes run on — so a row still in flight when a new hand-off arrives or the
     *  activity is destroyed for good is cancelled rather than completed. */
    fun stopCurrentLookup() {
        _lookup.value.cancel()
    }

    override fun onCleared() {
        hostScope.cancel()
        _lookup.value.close()
    }

    /** Rebuilds this host from the container of the process it runs in.
     *
     *  A configuration change mints a new activity and a new factory, but the
     *  retained ViewModelStore still holds the host, so the factory runs only for
     *  a first creation. */
    class Factory(
        private val container: AppContainer,
        private val clock: Clock = Clock.systemUTC(),
    ) : ViewModelProvider.Factory {

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SharedLookupHost(container, clock) as T
    }
}

/** The compact screen over [container]'s live settings and [host]'s current
 *  lookup.
 *
 *  Settings are collected lifecycle-awarely from the same container the main
 *  activity and Settings write, so a hand-off that arrives before the settings
 *  store has read its first value simply shows the field and an empty result
 *  surface until they land; the session, and the coordinator built from it,
 *  follow through [SharedLookupHost]. */
@Composable
private fun SharedLookupRoute(
    container: AppContainer,
    host: SharedLookupHost,
    onOpenSettings: () -> Unit,
    onDone: () -> Unit,
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val lookupViewModel by host.lookup.collectAsStateWithLifecycle()
    val state by lookupViewModel.state.collectAsStateWithLifecycle()
    val rejection by host.rejection.collectAsStateWithLifecycle()

    SharedLookupScreen(
        state = state,
        targets = settings.targets,
        onPhraseChange = host::setPhrase,
        onSubmit = host::submit,
        onCancel = host::cancel,
        onRetry = host::retry,
        onDone = onDone,
        intentError = rejection?.let(::errorMessage),
        onSettings = onOpenSettings,
    )
}

/** The localized reason for one refused hand-off.
 *
 *  Wording names the situation only: another app's selection never appears in the
 *  message this app shows about it, the same rule the settings errors follow. */
@StringRes
private fun errorMessage(rejection: IncomingTextRejection): Int = when (rejection) {
    IncomingTextRejection.MISSING_TEXT -> R.string.share_error_missing_text
    IncomingTextRejection.NOT_PLAIN_TEXT -> R.string.share_error_not_plain_text
    IncomingTextRejection.MULTIPLE_ITEMS -> R.string.share_error_multiple_items
    IncomingTextRejection.UNSUPPORTED_ACTION -> R.string.share_error_unsupported_action
    IncomingTextRejection.UNSUPPORTED_MIME_TYPE -> R.string.share_error_unsupported_mime
    IncomingTextRejection.UNREADABLE_INTENT -> R.string.share_error_unreadable
}
