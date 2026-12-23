package dev.phrasematch.android.onboarding

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.phrasematch.android.R
import dev.phrasematch.android.app.AppContainer
import kotlinx.coroutines.launch

/** The first-launch gate around the app's content.
 *
 *  While the container has not loaded its settings yet, an empty Surface is
 *  shown — nothing half-configured flickers past. While the stored settings
 *  say onboarding is not done, [OnboardingScreen] takes the window over the
 *  preselected source from those settings; Continue persists the choice
 *  through [AppContainer.apply], and a failed save keeps the screen up with
 *  the host's explanation. Once `onboardingDone` is stored, [content] runs —
 *  the gate never blocks a launch it has already seen through. */
@Composable
fun OnboardingGate(container: AppContainer, content: @Composable () -> Unit) {
    val settingsLoaded by container.settingsLoaded.collectAsStateWithLifecycle()
    val settings by container.settings.collectAsStateWithLifecycle()

    if (!settingsLoaded) {
        Surface(modifier = Modifier.fillMaxSize()) {}
        return
    }

    if (settings.onboardingDone) {
        content()
        return
    }

    var error: String? by remember { mutableStateOf(null) }
    val saveFailureMessage = stringResource(R.string.onboarding_error)
    val scope = rememberCoroutineScope()

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            OnboardingScreen(
                preselectedSource = settings.sourceLanguage,
                onContinue = { source, targets ->
                    scope.launch {
                        val result = container.apply(
                            settings.copy(
                                sourceLanguage = source,
                                targets = targets,
                                onboardingDone = true,
                            ),
                        )
                        error = if (result.isSuccess) {
                            null
                        } else {
                            saveFailureMessage
                        }
                    }
                },
                error = error,
            )
        }
    }
}