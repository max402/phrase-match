package dev.phrasematch.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.phrasematch.android.app.PhraseMatchApp

/** The lookup screen, hosted on the application-owned container: the content
 *  is [PhraseMatchApp], which reads the container from this process's
 *  application, collects settings and the session lifecycle-awarely, and
 *  runs the Navigation Compose host that starts at lookup (GH-58/8). The
 *  Settings action is part of that host, so an unconfigured installation
 *  always has the navigation that gets it a backend. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PhraseMatchApp()
        }
    }
}
