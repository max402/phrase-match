package dev.phrasematch.android.app

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.configuration.SettingsStore
import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The application-owned owner of settings and the current backend session,
 *  shared by every activity through the application instance.
 *
 *  One [SettingsStore] (which persists the settings and decides first-launch
 *  defaults), one [PhraseMatchDatabase] (backend scopes are column values in
 *  it, never files), and one [NetworkMonitor] are held here and never
 *  recreated behind a dependency graph; recreating an [AppViewModel] or an
 *  activity re-reads the same store and keeps the same session. The client
 *  and each backend-scoped [CardStore] come from constructor-injected
 *  factories, so a JVM test can inject fakes while production injects OkHttp
 *  and Room.
 *
 *  ## How a change lands
 *
 *  [apply] parses and normalizes the candidate endpoint, checks it against
 *  the [NetworkPolicy] installed with this build, and only then persists —
 *  invalid input, an unapproved cleartext host, or a persistence failure all
 *  return a failure and leave both the settings and the session exactly as
 *  they were. Persisted state re-enters through the store's own flow, so the
 *  session can only ever reflect what is actually stored.
 *
 *  A persisted settings value replaces the session only when its normalized
 *  [BackendEndpoint.backendKey] names a *different* backend: equivalent
 *  spellings of one backend keep the session — its id, client, store and
 *  scope — untouched, and target-only changes keep it too, active operations
 *  included. A real replacement creates a fresh session (new id, new scope)
 *  and cancels the previous scope, clearing the backend-specific visible
 *  state that flows from it; an explicit clear cancels the session and drops
 *  to none.
 *
 *  ## Dirty drafts
 *
 *  A change that would replace the backend while a draft editor registered
 *  through [registerDirtyDraft] is dirty waits instead: [apply] records it as
 *  [pendingSettings] without persisting, cancelling, or replacing anything,
 *  and the user decides through [confirmBackendChange] (persist and replace
 *  now) or [cancelBackendChange] (keep the old settings, draft, and session
 *  untouched). A target-only change never needs confirmation — the draft's
 *  backend is not moving.
 *
 *  [apply], [confirmBackendChange] and the store-driven session rebuild share
 *  one [Mutex], so concurrent changes serialize in submission order.
 *
 *  @param settingsStore the single settings store; its flow is the only
 *      source of truth for [settings] and for what a session may be built
 *      from.
 *  @param networkMonitor the shared connectivity source; it is exposed, read
 *      by no logic here that starts requests.
 *  @param networkPolicy the app's model of the installed cleartext policy,
 *      consulted before a candidate is persisted.
 *  @param clientFactory builds the [PhraseMatchClient] for one validated
 *      endpoint.
 *  @param storeFactory builds the [CardStore] for one backend scope, given
 *      the shared database and the normalized backend key.
 *  @param database the one Room database every scope shares; null only in
 *      JVM tests, where no framework SQLite can exist and the injected
 *      [storeFactory] fakes never need it.
 *  @param containerScope hosts the settings collection; pass a test
 *      dispatcher's scope to drive changes deterministically.
 *  @param sessionScopeFactory makes the cancellable scope of each new
 *      session.
 *  @param newSessionId makes each session's identity.
 *  @param accountFactory builds the [AccountSessionManager] that owns one
 *      backend's stored session (GH-255, part of #4). It is called once per new
 *      session, with that session's validated endpoint, so an owner never sees
 *      another backend's stored credential. Null — the default — wires no
 *      session owner, which is what a test that exercises no session feature
 *      gets. */
class AppContainer(
    private val settingsStore: SettingsStore,
    val networkMonitor: NetworkMonitor,
    private val networkPolicy: NetworkPolicy,
    private val clientFactory: (BackendEndpoint) -> PhraseMatchClient,
    private val storeFactory: (PhraseMatchDatabase?, String) -> CardStore,
    private val database: PhraseMatchDatabase?,
    private val containerScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    private val sessionScopeFactory: () -> CoroutineScope = { CoroutineScope(SupervisorJob()) },
    private val newSessionId: () -> UUID = { UUID.randomUUID() },
    private val accountFactory: (BackendEndpoint) -> AccountSessionManager? = { null },
) {

    private val _settings = MutableStateFlow(AppSettings(null))
    private val _session = MutableStateFlow<BackendSession?>(null)
    private val _pendingSettings = MutableStateFlow<AppSettings?>(null)

    /** The persisted settings as they stood after the last successful change;
     *  the first emission of the store — its defaults on a first launch —
     *  replaces the pre-load placeholder. */
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)

    /** False while [settings] still holds the pre-load placeholder. */
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    /** The current session, or null while unconfigured. */
    val session: StateFlow<BackendSession?> = _session.asStateFlow()

    /** A backend change waiting on the user's confirmation, or null when no
     *  change is pending. */
    val pendingSettings: StateFlow<AppSettings?> = _pendingSettings.asStateFlow()

    /** Editors with unsaved work, registered by the draft editor of each
     *  activity; while any is dirty, a backend *change* waits for
     *  confirmation. */
    private val dirtyOwners: MutableSet<UUID> = Collections.synchronizedSet(mutableSetOf())

    private val changeMutex = Mutex()

    init {
        containerScope.launch {
            settingsStore.settings.collect { persisted -> onSettingsPersisted(persisted) }
        }
    }

    /** Register the dirty state of the editor identified by [owner]. */
    fun registerDirtyDraft(owner: UUID, dirty: Boolean) {
        synchronized(dirtyOwners) {
            if (dirty) dirtyOwners.add(owner) else dirtyOwners.remove(owner)
        }
    }

    /** Validate [settings], then persist it — and with it, the session change
     *  it implies.
     *
     *  Returns a failure, changing nothing at all, when the URL is not a
     *  valid endpoint ([InvalidEndpointException][dev.phrasematch.android.configuration.InvalidEndpointException]),
     *  when the installed policy refuses its cleartext host
     *  ([InstalledCleartextException][dev.phrasematch.android.configuration.InstalledCleartextException]),
     *  or when persistence itself fails. A backend *change* while a dirty
     *  draft is registered returns success and waits instead: nothing is
     *  persisted, cancelled or replaced until [confirmBackendChange]. */
    suspend fun apply(settings: AppSettings): Result<Unit> =
        changeMutex.withLock {
            runCatching {
                val newKey = candidateEndpoint(settings)?.backendKey
                val currentKey = _session.value?.endpoint?.backendKey
                // A change of backend — to another one or to none, which
                // would cancel the session — waits for confirmation while a
                // draft is dirty; a target-only or equivalent change does not.
                if (newKey != currentKey && hasDirtyDraft()) {
                    _pendingSettings.value = settings
                    return@runCatching
                }
                settingsStore.save(settings)
                _pendingSettings.value = null
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** Commit the pending backend change: persist it, which replaces the
     *  session, and clear the request. A no-op success when none is pending. */
    suspend fun confirmBackendChange(): Result<Unit> =
        changeMutex.withLock {
            val pending = _pendingSettings.value ?: return@withLock Result.success(Unit)
            runCatching {
                settingsStore.save(pending)
                _pendingSettings.value = null
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** Drop the pending backend change: the stored settings, the session, and
     *  the draft all stay exactly as they are. */
    fun cancelBackendChange() {
        _pendingSettings.value = null
    }

    private suspend fun candidateEndpoint(settings: AppSettings): BackendEndpoint? {
        val raw = settings.baseUrl ?: return null
        val endpoint = BackendEndpoint.parse(raw)
        networkPolicy.checkInstalled(endpoint)
        return endpoint
    }

    private fun hasDirtyDraft(): Boolean =
        synchronized(dirtyOwners) { dirtyOwners.isNotEmpty() }

    /** Bring the session in line with what the store just confirmed.
     *
     *  Same backend key — including an equivalent spelling and every
     *  target-only change — keeps the live session. A different key, or no
     *  key at all, cancels the old scope and either creates the fresh session
     *  or drops to none. Serialized with [apply] under [changeMutex]. */
    private suspend fun onSettingsPersisted(persisted: AppSettings) {
        changeMutex.withLock {
            _settings.value = persisted
            _settingsLoaded.value = true
            // A stored value that no longer parses, or whose cleartext host
            // this build's installed policy refuses (saved by a build with
            // more exceptions), gets no session here without killing the
            // settings collection: the user fixes it in Settings, and the raw
            // value stays visible to do that with.
            val endpoint = runCatching { candidateEndpoint(persisted) }.getOrNull()
            val previous = _session.value
            if (previous != null && endpoint != null &&
                previous.endpoint.backendKey == endpoint.backendKey
            ) {
                return
            }
            if (previous != null) previous.scope.cancel()
            _session.value = endpoint?.let { newSession(it) }
        }
    }

    private fun newSession(endpoint: BackendEndpoint): BackendSession =
        BackendSession(
            id = newSessionId(),
            endpoint = endpoint,
            client = clientFactory(endpoint),
            store = storeFactory(database, endpoint.backendKey),
            scope = sessionScopeFactory(),
            account = accountFactory(endpoint),
        )
}
