package dev.phrasematch.android.settings

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.R
import dev.phrasematch.android.account.AccountSection
import dev.phrasematch.android.account.AccountViewModel
import dev.phrasematch.android.account.AccountViewModelFactory
import dev.phrasematch.android.app.AppViewModel
import dev.phrasematch.android.configuration.InstalledCleartextException
import dev.phrasematch.android.configuration.InvalidEndpointException
import kotlinx.coroutines.launch

/** The Settings screen as its own activity, so it shares the
 *  application-owned container (settings, session and the pending
 *  confirmation) with [MainActivity][dev.phrasematch.android.MainActivity]
 *  instead of a private copy of it. */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhraseMatchApplication).container
        setContent {
            SettingsRoute(
                viewModel = viewModel { AppViewModel(container) },
                onBack = { finish() },
            )
        }
    }
}

/** The Settings screen plus the host behavior around it: saving routes
 *  through [AppViewModel.apply] and a rejection is shown in the screen as a
 *  localized message naming at most the host — never credentials; a pending
 *  backend change (registered while a draft was dirty, from any activity)
 *  renders as a confirm-or-keep dialog over the screen; and the account
 *  section (GH-257) renders above the settings — keyed to the live session,
 *  so with no session there is no section, and a replaced backend gets a
 *  fresh view model that can never show another backend's account. */
@Composable
fun SettingsRoute(viewModel: AppViewModel, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsState()
    val pending by viewModel.pendingSettings.collectAsState()
    val session by viewModel.session.collectAsState()
    val scope = rememberCoroutineScope()
    val activityContext = LocalContext.current

    var saveFailure by remember { mutableStateOf<Throwable?>(null) }
    val errorText = saveFailure?.let { failure ->
        when (failure) {
            // Generic on purpose: the raw input may carry credentials.
            is InvalidEndpointException ->
                stringResource(R.string.settings_error_invalid_endpoint)

            is InstalledCleartextException ->
                stringResource(R.string.settings_error_cleartext, failure.host)

            else -> stringResource(R.string.settings_error_persistence)
        }
    }

    // The padding consumes the insets, so SettingsScreen's own call below
    // does not pad a second time.
    Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
        // The account section exists only with a session: its sign-in runs
        // through that session's own account owner, and its view model is
        // keyed by the session identity (issue #79 replaces the session, and
        // with it this section, as one unit).
        val currentSession = session
        val account = currentSession?.account
        if (currentSession != null && account != null) {
            val accountViewModel: AccountViewModel = viewModel(
                key = "account-${currentSession.id}",
                factory = AccountViewModelFactory(account, currentSession.store),
            )
            val accountState by accountViewModel.state.collectAsState()
            // A stored account session must read as signed in after a restart:
            // the session owner starts Anonymous until it has read the store.
            LaunchedEffect(account) { account.refresh() }
            AccountSection(
                state = accountState,
                onSignIn = { accountViewModel.startSignIn(activityContext) },
                onDeleteAccount = { accountViewModel.startDeleteAccount() },
                onRestore = accountViewModel::confirmRestore,
                onDecline = accountViewModel::declineRestore,
            )
        }

        SettingsScreen(
            settings = settings,
            onSave = { candidate ->
                saveFailure = null
                scope.launch {
                    viewModel.apply(candidate).onFailure { failure -> saveFailure = failure }
                }
            },
            onBack = onBack,
            error = errorText,
        )
    }

    if (pending != null) {
        AlertDialog(
            onDismissRequest = viewModel::cancelBackendChange,
            title = { Text(stringResource(R.string.settings_confirm_title)) },
            text = { Text(stringResource(R.string.settings_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            viewModel.confirmBackendChange().onFailure { failure ->
                                saveFailure = failure
                            }
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("settings.confirm"),
                ) { Text(stringResource(R.string.settings_confirm)) }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::cancelBackendChange,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("settings.cancel"),
                ) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}
