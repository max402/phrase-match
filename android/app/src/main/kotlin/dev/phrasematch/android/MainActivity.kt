package dev.phrasematch.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.phrasematch.android.app.PhraseMatchApp
import dev.phrasematch.android.onboarding.OnboardingGate

/** The lookup screen, hosted on the application-owned container: the content
 *  is [PhraseMatchApp], which reads the container from this process's
 *  application, collects settings and the session lifecycle-awarely, and
 *  runs the Navigation Compose host that starts at lookup (GH-58/8). The
 *  Settings action is part of that host, so an unconfigured installation
 *  always has the navigation that gets it a backend.
 *
 *  A first launch meets [OnboardingGate] first: the language choice is taken
 *  before the lookup screen, and once it is stored the gate steps aside for
 *  good. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OnboardingGate((application as PhraseMatchApplication).container) {
                PhraseMatchApp()
            }
        }
    }
}
