package dev.phrasematch.android.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.lookup.LookupScreen
import dev.phrasematch.android.lookup.LookupViewModel
import dev.phrasematch.android.settings.SettingsRoute
import java.time.Clock
import java.util.UUID

/** The app's navigation routes (GH-58/8).
 *
 *  The lookup route is the start destination and carries no arguments. The
 *  two card routes are reserved contracts for the implementation tickets —
 *  history (GH-58.9) and editor (GH-58.10) — and `cardId` is a UUID string:
 *  a UUID travels only through these destination arguments, never through
 *  any other route (AC14). Settings is bound for real. */
object AppRoutes {
    const val LOOKUP = "lookup"
    const val HISTORY = "history"
    const val HISTORY_CARD = "history/card/{cardId}"
    const val EDITOR = "editor/{cardId}"
    const val SETTINGS = "settings"

    /** The argument name every card route carries. */
    const val CARD_ID = "cardId"

    /** The editor route for one card. */
    fun editor(cardId: UUID): String = "editor/$cardId"

    /** The history-card route for one card. */
    fun historyCard(cardId: UUID): String = "history/card/$cardId"

    /** The `cardId` argument contract shared by both card routes. */
    val cardIdArgument = listOf(
        navArgument(CARD_ID) { type = NavType.StringType },
    )
}

/** Builds the [LookupViewModel] of one backend session: the session it looks
 *  up against, the device's connectivity, and the clock a completion is
 *  recorded at. One factory instance belongs to one session — the session
 *  identity is the ViewModel's key, so a replaced backend gets a fresh
 *  ViewModel and a target-only change keeps the running one. */
class LookupViewModelFactory(
    private val session: BackendSession?,
    private val networkMonitor: NetworkMonitor,
    private val clock: Clock,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        LookupViewModel(session, networkMonitor, clock) as T
}

/** The app's Navigation Compose host, starting at lookup (GH-58/8).
 *
 *  The host is wired to the application-owned [container]: settings, the
 *  session and their loaded flags are collected lifecycle-awarely here, and
 *  every destination reads the same container the Settings screen writes.
 *
 *  - the **lookup** destination builds one [LookupViewModel] per session
 *    identity through [LookupViewModelFactory]: the instance survives
 *    rotation, navigation back to lookup and target-only changes (all of
 *    which keep the session), and a replaced backend gets a fresh one;
 *  - the **settings** destination is the real Settings screen over the same
 *    container;
 *  - the **history** and **editor** routes are reserved contracts: their
 *    destinations hold a placeholder until GH-58.9 and GH-58.10 connect
 *    them, and the History action stays disabled until then.
 *
 *  Replacing the backend clears the previous session's navigation state:
 *  the stack pops back to lookup whenever the session identity changes.
 *
 *  [unconfigured] and [onOpenSettings] are host overrides for the unconfigured
 *  banner and the Settings action; with neither, both are derived from the
 *  container itself. */
@Composable
fun AppNavigation(
    container: AppContainer,
    unconfigured: Boolean? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val navController = rememberNavController()
    val settings by container.settings.collectAsStateWithLifecycle()
    val settingsLoaded by container.settingsLoaded.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()

    // A replaced backend clears the previous session's navigation state:
    // wherever the stack has wandered, it comes back to lookup. A recreation
    // keeps the current destination — rememberSaveable carries the last seen
    // backend key, which unlike the session id is the same in a new process,
    // and only a *changed* key pops the stack back to lookup. A session that
    // is merely not built yet (settings still loading) changes nothing.
    var seenBackendKey by rememberSaveable { mutableStateOf<String?>(null) }
    val backendKey = session?.endpoint?.backendKey
    val sessionPending = session == null && (!settingsLoaded || settings.baseUrl != null)
    LaunchedEffect(backendKey, sessionPending) {
        if (sessionPending) return@LaunchedEffect
        if (seenBackendKey != null && seenBackendKey != backendKey) {
            navController.popBackStack(AppRoutes.LOOKUP, inclusive = false)
        }
        seenBackendKey = backendKey
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        AppTopBar(navController = navController, onOpenSettings = onOpenSettings)

        NavHost(
            navController = navController,
            startDestination = AppRoutes.LOOKUP,
        ) {
            composable(AppRoutes.LOOKUP) {
                LookupDestination(
                    container = container,
                    navController = navController,
                    unconfiguredOverride = unconfigured,
                )
            }

            // Reserved contracts (GH-58.9, GH-58.10): the routes and their
            // cardId argument exist now; the screens arrive with their
            // implementation tickets.
            composable(AppRoutes.HISTORY) {
                ReservedDestination(
                    tag = "destination.history",
                    text = stringResource(R.string.reserved_history),
                )
            }
            composable(AppRoutes.HISTORY_CARD, arguments = AppRoutes.cardIdArgument) { entry ->
                ReservedDestination(
                    tag = "destination.historyCard",
                    text = stringResource(R.string.reserved_history_card, entry.cardId()),
                )
            }
            composable(AppRoutes.EDITOR, arguments = AppRoutes.cardIdArgument) { entry ->
                ReservedDestination(
                    tag = "destination.editor",
                    text = stringResource(R.string.reserved_editor, entry.cardId()),
                )
            }

            composable(AppRoutes.SETTINGS) {
                SettingsRoute(
                    viewModel = viewModel { AppViewModel(container) },
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}

/** The app's standing actions: History — disabled until GH-58.9 connects the
 *  history destination — and Settings, which the host may redirect. */
@Composable
private fun AppTopBar(
    navController: NavController,
    onOpenSettings: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = { navController.navigate(AppRoutes.HISTORY) },
            // The history destination arrives with its implementation
            // ticket; until then the action says where it is going and
            // stays pressed-out.
            enabled = false,
            modifier = Modifier.testTag("navigation.history"),
        ) { Text(stringResource(R.string.navigation_history)) }

        Button(
            onClick = onOpenSettings ?: {
                navController.navigate(AppRoutes.SETTINGS) { launchSingleTop = true }
            },
            modifier = Modifier.testTag("settings.open"),
        ) { Text(stringResource(R.string.settings_open)) }
    }
}

/** The lookup destination: one [LookupViewModel] per session identity over
 *  the container's live session, rendered by [LookupScreen].
 *
 *  The ViewModel's key *is* the session identity, which is what makes the
 *  preservation rules fall out of the framework instead of hand-rolled
 *  state: rotation, navigation back to lookup and a target-only change all
 *  keep the session — and with it the key, the instance, and the request
 *  running on it — while a replaced backend mints a new key and therefore a
 *  fresh ViewModel whose state starts empty.
 *
 *  The typed phrase is the one piece of the field that survives that
 *  replacement: a replaced backend clears what the previous session
 *  *produced* — results, progress, failures — not what the user typed, and
 *  the field also keeps its text across rotation and navigation for free
 *  through [rememberSaveable]. The container's session can arrive after the
 *  first composition (the settings store reads asynchronously), so the text
 *  is deliberately not read back from a ViewModel that a late session
 *  replacement would discard. */
@Composable
private fun LookupDestination(
    container: AppContainer,
    navController: NavController,
    unconfiguredOverride: Boolean?,
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val settingsLoaded by container.settingsLoaded.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()

    val lookupViewModel: LookupViewModel = viewModel(
        key = "lookup-${session?.id}",
        factory = LookupViewModelFactory(
            session = session,
            networkMonitor = container.networkMonitor,
            clock = Clock.systemUTC(),
        ),
    )

    val state by lookupViewModel.state.collectAsStateWithLifecycle()

    // The field's text, owned here so no ViewModel replacement can take it
    // away; every change still reaches the active ViewModel through
    // setPhrase, and submission sends exactly what is on screen.
    var phrase by rememberSaveable { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize()) {
        val showUnconfigured = unconfiguredOverride
            ?: (settingsLoaded && session == null)
        if (showUnconfigured) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("settings.unconfigured"),
            )
        }

        LookupScreen(
            state = state.copy(phrase = phrase),
            targets = settings.targets,
            onPhraseChange = { value ->
                phrase = value
                lookupViewModel.setPhrase(value)
            },
            onSubmit = { lookupViewModel.submit(phrase) },
            onCancel = lookupViewModel::cancel,
            onRetry = lookupViewModel::retry,
            onEdit = { cardId -> navController.navigate(AppRoutes.editor(cardId)) },
            onSettings = {
                navController.navigate(AppRoutes.SETTINGS) { launchSingleTop = true }
            },
        )
    }
}

/** The placeholder a reserved route shows until its implementation ticket
 *  connects the real screen. */
@Composable
private fun ReservedDestination(tag: String, text: String) {
    Text(
        text = text,
        modifier = Modifier
            .padding(16.dp)
            .testTag(tag),
    )
}

/** The `cardId` destination argument, as a string. */
private fun NavBackStackEntry.cardId(): String =
    arguments?.getString(AppRoutes.CARD_ID).orEmpty()
