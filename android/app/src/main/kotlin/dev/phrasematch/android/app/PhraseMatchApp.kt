package dev.phrasematch.android.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.PhraseMatchApplication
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
 *  from the container itself. */
@Composable
fun PhraseMatchApp(
    unconfigured: Boolean? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val applicationContext = LocalContext.current.applicationContext
    val container = remember { (applicationContext as PhraseMatchApplication).container }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            AppNavigation(
                container = container,
                unconfigured = unconfigured,
                onOpenSettings = onOpenSettings,
            )
        }
    }
}
