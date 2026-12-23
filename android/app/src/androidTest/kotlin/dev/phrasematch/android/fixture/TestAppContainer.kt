package dev.phrasematch.android.fixture

import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.BuildConfig
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.configuration.SettingsStore
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import dev.phrasematch.android.persistence.RoomCardStore
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// The instrumentation test container (GH-58 split, issue #130).
//
// The production container is a fixed recipe — the app's own DataStore, the
// app's own database file, the platform's connectivity callbacks — and a test
// needs three of those chosen by the test instead: the endpoint of a fixture
// server that binds an ephemeral port, a database file of its own so no test
// reads another's rows, and an online status it sets rather than overhears.
// This container supplies exactly those three and keeps everything else
// production: the same `AppContainer` session rules, the same
// `OkHttpPhraseMatchClient` on a real OkHttp client with the contract's
// deadlines, the same `RoomCardStore` over a real Room database file, the same
// `NetworkPolicy` this build installed. Nothing in the app is swapped out for
// a fake transport or an in-memory cache, which is the point: the seam's whole
// purpose is to prove the pieces that ship are the pieces that work.
//
// The settings store is the one replaced dependency besides connectivity, and
// for a reason that is not convenience: a fixture endpoint carries a port that
// changes every test, so the injected endpoint must *be* the stored value at
// construction, and no earlier test's saved URL may surface as this test's
// default. DataStore has its own on-device test (issue #79); the harness here
// reads settings from a store that starts at the endpoint it was given.

/**
 * The test-owned backend session a launched activity and a test body share.
 *
 * Construct one per test with a database name that test owns alone, and
 * [close] it when the test is done: the settings collector is ended, the
 * session's scope is cancelled, the Room handles are closed, and — when this
 * container was the installed one — the application is put back the way it was
 * found. Reopening the same file is the same constructor called again with the
 * same [databaseName] after the first container closed — which is how a test
 * exercises "close the dependencies and come back offline to the same
 * database" without any special reopen hook, and why the name is a
 * constructor argument rather than something this class invents.
 *
 * While a container is open it is *installed*: [TestApplicationSeam] publishes
 * its [appContainer] as the container of the Application the instrumentation
 * runner created, so an activity a test launches — `MainActivity` through a
 * Compose rule, or any other — builds its ViewModel from this session and
 * reads and writes this database. Closing uninstalls it, and only the
 * container the seam still holds restores what the application built — closing
 * an older one while a newer one is open changes nothing.
 *
 * @param databaseName the file this container opens, through
 *     [PhraseMatchDatabase.open] in the application under test. Supply a name
 *     no other test uses (a counter and a nano-time suffix, as the persistence
 *     tests do) and delete the file afterwards: isolation between tests is the
 *     caller's rule, and this class is what keeps it possible.
 * @param endpoint the injected backend — normally a [FixtureBackend]'s URL —
 *     parsed as [BackendEndpoint.parse] parses anything the user types. It
 *     becomes the stored setting, so the session is built from it through the
 *     same validation a typed URL goes through.
 * @param initiallyOffline the connectivity the container starts with, as the
 *     device would report it: offline means the app sees no network before the
 *     first request, not that requests are refused.
 */
class TestAppContainer(
    val databaseName: String,
    val endpoint: BackendEndpoint,
    initiallyOffline: Boolean,
) : Closeable {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** This container's own Room database, opened on [databaseName] in the
     *  application under test: a real file, with the app's real schema, real
     *  WAL sidecars and the app's real migration set.
     *
     *  Room opens the file lazily, on the first statement, so a container that
     *  never touches the store never creates one — and [close] releases the
     *  handles a test did open, which is what lets the next container reopen
     *  the same path. */
    val database: PhraseMatchDatabase =
        PhraseMatchDatabase.open(instrumentation.targetContext, databaseName)

    private val connectivity = ControlledNetworkMonitor(online = !initiallyOffline)
    private val settingsStore = InMemorySettingsStore(AppSettings(endpoint.baseUrl.toString()))

    /** The scope that hosts [AppContainer]'s settings collector.
     *
     *  Unconfined on purpose: the stored endpoint is what the injected store
     *  holds from the first emission, so [session] is a session — not a
     *  placeholder waiting for a dispatcher to get round to the store. This
     *  container owns the scope, so [close] ends it: a collector left alive
     *  behind a closed container rebuilds a session — over a database it has
     *  already closed — the moment anything that outlived the test saves
     *  another endpoint. */
    private val containerScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** The production [AppContainer], wired to this test's endpoint, database
     *  and connectivity.
     *
     *  Its settings are collected on [containerScope], which this container
     *  ends when it closes. */
    val appContainer: AppContainer = AppContainer(
        settingsStore = settingsStore,
        networkMonitor = connectivity,
        networkPolicy = NetworkPolicy.installed(BuildConfig.PM_LOCAL_HTTP_HOSTS),
        clientFactory = { candidate ->
            OkHttpPhraseMatchClient(ClientConfiguration(candidate))
        },
        storeFactory = { scopedDatabase, backendKey ->
            RoomCardStore(requireNotNull(scopedDatabase), backendKey)
        },
        database = database,
        containerScope = containerScope,
    )

    init {
        TestApplicationSeam.install(this)
    }

    /** The session the injected endpoint produced: the real client, the
     *  backend-scoped Room store and the cancellable scope of operations
     *  started against this backend. */
    val session: BackendSession
        get() = requireNotNull(appContainer.session.value) {
            "the injected endpoint ${endpoint.backendKey} built no session"
        }

    /** Whether the app currently sees a network, as this container reports it. */
    val isOffline: Boolean
        get() = !appContainer.networkMonitor.connected.value

    /** Move the device's connectivity, leaving the endpoint, the session and
     *  the database alone.
     *
     *  Offline is a *state*, not a policy: the session and its client keep
     *  working, and what changes is what the app believes about the network
     *  before it decides to try. */
    fun setOffline(offline: Boolean) {
        connectivity.setOnline(!offline)
    }

    /** Cancel everything this container was running, close its database, and
     *  uninstall it from the application.
     *
     *  The container's own scope goes first — it is what hosts the settings
     *  collector, and a closed container must not react to a later save — then
     *  the current session's scope, then the database.
     *
     *  Idempotent. It closes handles rather than deleting files: the test that
     *  named the file decides when the file goes, and a reopen needs it
     *  present. */
    override fun close() {
        TestApplicationSeam.uninstall(this)
        containerScope.cancel()
        appContainer.session.value?.scope?.cancel()
        runCatching { database.close() }
    }

    /** The connectivity source a test drives, for the assertions that read it
     *  directly. */
    private class ControlledNetworkMonitor(online: Boolean) : NetworkMonitor {

        private val state = MutableStateFlow(online)

        override val connected: StateFlow<Boolean> = state.asStateFlow()

        fun setOnline(value: Boolean) {
            state.value = value
        }
    }

    /** A [SettingsStore] that starts at one value and keeps whatever it is
     *  told, on the calling thread.
     *
     *  Emission is synchronous because the container collects it unconfined:
     *  saving a candidate lands in the session on the thread that saved it, so
     *  a test that changes settings sees the session it asked for as soon as
     *  `save` returns, with no dispatcher race to wait out. */
    private class InMemorySettingsStore(initial: AppSettings) : SettingsStore {

        private val state = MutableStateFlow(initial)

        override val settings: Flow<AppSettings> = state

        override suspend fun save(settings: AppSettings) {
            state.value = settings
        }
    }
}
