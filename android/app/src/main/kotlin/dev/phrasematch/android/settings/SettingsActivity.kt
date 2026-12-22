package dev.phrasematch.android.settings

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.R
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
 *  renders as a confirm-or-keep dialog over the screen. */
@Composable
fun SettingsRoute(viewModel: AppViewModel, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsState()
    val pending by viewModel.pendingSettings.collectAsState()
    val scope = rememberCoroutineScope()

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
                    modifier = Modifier.testTag("settings.confirm"),
                ) { Text(stringResource(R.string.settings_confirm)) }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::cancelBackendChange,
                    modifier = Modifier.testTag("settings.cancel"),
                ) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}
