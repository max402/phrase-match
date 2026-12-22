package dev.phrasematch.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.phrasematch.android.app.AppViewModel
import dev.phrasematch.android.app.PhraseMatchApp
import dev.phrasematch.android.settings.SettingsActivity

/** The lookup screen, hosted on the application-owned container: the Settings
 *  action is always offered (an unconfigured installation needs it to get a
 *  backend at all), and the session and settings the screen reads are the
 *  same ones the Settings screen writes. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhraseMatchApplication).container
        setContent {
            val viewModel = viewModel { AppViewModel(container) }
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
            PhraseMatchApp(
                unconfigured = settingsLoaded && settings.baseUrl == null,
                onOpenSettings = {
                    startActivity(Intent(this, SettingsActivity::class.java))
                },
            )
        }
    }
}
