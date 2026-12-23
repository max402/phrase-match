package dev.phrasematch.android.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The bootstrap ViewModel holding the lookup input as a [StateFlow].
 *
 *  Superseded for the live lookup surface by the per-session
 *  [LookupViewModel](GH-58/8), which owns the input inside the screen state;
 *  kept because the bootstrap JVM test pins its shape. */
class MainViewModel : ViewModel() {
    private val _lookupInput = MutableStateFlow("")
    val lookupInput: StateFlow<String> = _lookupInput.asStateFlow()

    fun updateLookupInput(value: String) {
        _lookupInput.value = value
    }
}

/** The app's root (GH-58/8): the [AppNavigation] host over the
 *  application-owned container, wrapped in the app theme.
 *
 *  The container is read from the running application, so every host — the
 *  launch activity or an instrumentation launch through the test seam —
 *  renders the same settings, session and lookup state the rest of the
 *  process uses.
 *
 *  [unconfigured] and [onOpenSettings] are optional host overrides: with
 *  neither, the unconfigured banner and the Settings action are derived
 *  from the container itself. A host without the application container at
 *  all (a preview, a plain Compose harness) keeps the settings affordance
 *  the host supplies and renders nothing else. */
@Composable
fun PhraseMatchApp(
    unconfigured: Boolean? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val applicationContext = LocalContext.current.applicationContext
    val container = remember {
        (applicationContext as? PhraseMatchApplication)?.container
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            if (container == null) {
                HostSuppliedSettings(
                    unconfigured = unconfigured,
                    onOpenSettings = onOpenSettings,
                )
            } else {
                AppNavigation(
                    container = container,
                    unconfigured = unconfigured,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

/** The settings affordance a host supplies when no application container is
 *  reachable: the unconfigured notice and the host's own Settings action,
 *  and nothing else. */
@Composable
private fun HostSuppliedSettings(
    unconfigured: Boolean?,
    onOpenSettings: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (unconfigured == true) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier.testTag("settings.unconfigured"),
            )
        }
        onOpenSettings?.let { open ->
            Button(
                onClick = open,
                modifier = Modifier.testTag("settings.open"),
            ) { Text(stringResource(R.string.settings_open)) }
        }
    }
}
