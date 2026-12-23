package dev.phrasematch.android.onboarding

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.BuildConfig
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.DataStoreSettingsStore
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import dev.phrasematch.android.persistence.PhraseMatchDatabase
import dev.phrasematch.android.persistence.RoomCardStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** GH-256: a launched [MainActivity] whose settings say onboarding is not
 *  done meets the onboarding screen first, and Continue stores the choice
 *  and opens the lookup screen with the chosen targets.
 *
 *  The test installs its own container — a real [DataStoreSettingsStore] on
 *  a file of its own whose injected defaults have `onboardingDone = false` —
 *  into the running application through the same `container` property the
 *  production container lives in, so the activity is launched exactly as a
 *  real first launch launches it and no other test's stored state leaks in. */
@RunWith(AndroidJUnit4::class)
class OnboardingGateTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun continueStoresChoiceAndOpensLookup() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val application = context.applicationContext as PhraseMatchApplication

        val databaseName = "onboarding-gate-${UUID.randomUUID()}"
        val database = PhraseMatchDatabase.open(context, databaseName)
        val storeFile = newStoreFile()
        val store = DataStoreSettingsStore.create(
            file = storeFile,
            defaults = AppSettings(
                baseUrl = "https://pilot.example.org",
                sourceLanguage = "ru",
                onboardingDone = false,
            ),
        )
        val containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val container = AppContainer(
            settingsStore = store,
            networkMonitor = FixedNetworkMonitor(online = true),
            networkPolicy = NetworkPolicy.installed(BuildConfig.PM_LOCAL_HTTP_HOSTS),
            clientFactory = { endpoint -> OkHttpPhraseMatchClient(ClientConfiguration(endpoint)) },
            storeFactory = { scopedDatabase, backendKey ->
                RoomCardStore(requireNotNull(scopedDatabase), backendKey)
            },
            database = database,
            containerScope = containerScope,
        )

        val original = installContainer(application, container)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                // AC11 first half: onboardingDone = false meets onboarding.
                composeRule.waitUntil(ONBOARDING_TIMEOUT_MILLIS) {
                    composeRule.onAllNodes(hasTestTag(ONBOARDING_CONTINUE_TAG))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag(ONBOARDING_CONTINUE_TAG).assertExists()

                // Choose GERMAN: uncheck English, then continue.
                composeRule.onNodeWithTag("onboarding.target.english").performClick()
                composeRule.onNodeWithTag(ONBOARDING_CONTINUE_TAG).performClick()

                // The stored choice opens the lookup screen.
                composeRule.waitUntil(ONBOARDING_TIMEOUT_MILLIS) {
                    composeRule.onAllNodes(hasTestTag(LOOKUP_INPUT_TAG))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag(LOOKUP_INPUT_TAG).assertExists()
            }

            // AC11 second half: the choice is stored — source language and
            // onboardingDone included, with the targets the user chose.
            runBlocking {
                val stored = store.settings.first()
                assertEquals("https://pilot.example.org", stored.baseUrl)
                assertEquals("ru", stored.sourceLanguage)
                assertEquals(TargetVisibility.GERMAN, stored.targets)
                assertTrue(stored.onboardingDone)
            }
        } finally {
            installContainer(application, original)
            containerScope.cancel()
            container.session.value?.scope?.cancel()
            runCatching { database.close() }
            store.close()
            deleteStoreFiles(storeFile)
            deleteDatabaseFiles(context, databaseName)
        }
    }

    // ---- helpers ----------------------------------------------------------------

    /** Publish [container] as the application's container and return the one
     *  that was there, so the test can hand the process back the way it
     *  found it. */
    private fun installContainer(
        application: PhraseMatchApplication,
        container: AppContainer,
    ): AppContainer {
        val field = PhraseMatchApplication::class.java.getDeclaredField("container")
        field.isAccessible = true
        val previous = field.get(application) as? AppContainer
        field.set(application, container)
        return checkNotNull(previous) { "the application had no container to restore" }
    }

    private fun newStoreFile(): File {
        val dir = File(
            InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
            "junit-onboarding-tests/${UUID.randomUUID()}",
        )
        dir.mkdirs()
        return File(dir, "settings.preferences_pb")
    }

    private fun deleteStoreFiles(file: File) {
        file.delete()
        File(file.absolutePath + ".lock").delete()
        file.parentFile?.delete()
    }

    private fun deleteDatabaseFiles(context: android.content.Context, name: String) {
        val db = context.getDatabasePath(name)
        db.delete()
        File(db.absolutePath + "-wal").delete()
        File(db.absolutePath + "-shm").delete()
        db.parentFile?.let { parent ->
            if (parent.list().orEmpty().isEmpty()) parent.delete()
        }
    }

    private class FixedNetworkMonitor(online: Boolean) : NetworkMonitor {
        private val state = MutableStateFlow(online)
        override val connected: StateFlow<Boolean> = state
    }

    private companion object {
        const val ONBOARDING_CONTINUE_TAG = "onboarding.continue"
        const val LOOKUP_INPUT_TAG = "lookup.input"
        const val ONBOARDING_TIMEOUT_MILLIS = 10_000L
    }
}