package dev.phrasematch.android.configuration

import android.content.Context
import android.net.ConnectivityManager
import android.security.NetworkSecurityPolicy
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.hasTestTag
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.BuildConfig
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.app.PhraseMatchApp
import dev.phrasematch.android.settings.SettingsScreen
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58/5 (issue #79) on device: the one application-owned Preferences
 * DataStore's persistence, the first-launch/explicit-clear distinction,
 * settings-only contents with proper instance cleanup, the network security
 * configuration actually installed in the built APK, the two network
 * permissions, the connectivity monitor's no-validation rule, and the
 * Settings screen and its affordance on the lookup screen.
 *
 * Store files live in unique `filesDir/junit-store-tests/<uuid>` paths so
 * each test opens (and closes) its own DataStore instance — a second live
 * instance on one file is an error DataStore forbids, and every test here
 * closes its instance before finishing, which is what "isolated instance
 * cleanup" means.
 */
@RunWith(AndroidJUnit4::class)
class SettingsStoreTest {

    // One Compose rule for the whole class: two ComposeTestRules active in
    // one class fight over the compose root registry ("Test not setup
    // properly"). The MainActivity test launches the real activity through
    // ActivityScenario instead, and this rule's registry picks up its
    // compose root like any other window.
    @get:Rule
    val composeRule = createComposeRule()

    // ---- DataStore persistence and lifecycle --------------------------------

    @Test
    fun savedSettingsSurviveStoreRecreationAfterInstanceCleanup() {
        val file = newStoreFile()
        val emulatorDefaults = AppSettings("http://127.0.0.1:8080")
        try {
            val first = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                // First launch: injected defaults, nothing written.
                assertEquals(emulatorDefaults, first.settings.first())
                first.save(AppSettings("https://pilot.example.org", TargetVisibility.GERMAN))
            }
            first.close()

            // Reopening the same file is only possible because the first
            // instance was closed — DataStore permits one live instance per
            // file. (AC1 + isolated instance cleanup.)
            val second = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                assertEquals(
                    AppSettings("https://pilot.example.org", TargetVisibility.GERMAN),
                    second.settings.first(),
                )
            }
            second.close()
        } finally {
            deleteStoreFiles(file)
        }
    }

    @Test
    fun explicitlyClearedUrlStaysUnconfiguredAfterRecreation() {
        val file = newStoreFile()
        val emulatorDefaults = AppSettings("http://127.0.0.1:8080")
        try {
            val first = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                first.save(AppSettings("http://192.168.1.40:8080", TargetVisibility.ENGLISH))
                first.save(AppSettings(null, TargetVisibility.ENGLISH))
            }
            first.close()

            val second = DataStoreSettingsStore.create(file, emulatorDefaults)
            runBlocking {
                // AC2: the removed development URL is *not* restored as the
                // emulator default — an explicit clear survives restarts.
                assertEquals(AppSettings(null, TargetVisibility.ENGLISH), second.settings.first())
            }
            second.close()
        } finally {
            deleteStoreFiles(file)
        }
    }

    @Test
    fun firstLaunchOnThisDebugEmulatorDefaultsToLoopbackForwardingWithBothTargets() {
        val file = newStoreFile()
        val defaults = AppSettings(
            baseUrl = AppSettings.debugEmulatorDefaultBaseUrl(
                isDebugBuild = BuildConfig.DEBUG,
                isEmulatorHardware = true,
            ),
        )
        try {
            val store = DataStoreSettingsStore.create(file, defaults)
            runBlocking {
                // AC4: the Debug-emulator default is loopback for `adb
                // reverse`, and the visible targets default to BOTH.
                assertTrue(BuildConfig.DEBUG)
                assertEquals(AppSettings("http://127.0.0.1:8080"), store.settings.first())
                assertEquals(TargetVisibility.BOTH, store.settings.first().targets)
            }
            store.close()
        } finally {
            deleteStoreFiles(file)
        }
    }

    @Test
    fun dataStoreContainsNothingButSettings() {
        val file = newStoreFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )
        val store = DataStoreSettingsStore(
            dataStore,
            AppSettings("http://127.0.0.1:8080"),
            scope,
        )
        try {
            runBlocking {
                store.save(AppSettings("https://pilot.example.org", TargetVisibility.BOTH))
                assertEquals(
                    setOf(
                        "settings_saved",
                        "base_url",
                        "targets",
                        "source_language",
                        "onboarding_done",
                    ),
                    dataStore.data.first().asMap().keys.map { it.name }.toSet(),
                )
                store.save(AppSettings(null, TargetVisibility.GERMAN))
                // AC16: even a cleared URL keeps only the settings keys.
                assertEquals(
                    setOf(
                        "settings_saved",
                        "targets",
                        "source_language",
                        "onboarding_done",
                    ),
                    dataStore.data.first().asMap().keys.map { it.name }.toSet(),
                )
            }
        } finally {
            store.close()
            deleteStoreFiles(file)
        }
    }

    // ---- the installed platform configuration --------------------------------

    @Test
    fun installedPolicyDeniesCleartextByDefaultAndPermitsOnlyExactLocalHosts() {
        // NetworkSecurityPolicy is the platform reading of the network
        // security configuration installed with this APK — exactly what the
        // app asks before it ever opens a socket.
        val policy = NetworkSecurityPolicy.getInstance()

        // AC8: no application-wide cleartext allowance.
        assertFalse("cleartext must be denied by default", policy.isCleartextTrafficPermitted())

        // AC4/loopback: the development loopback pair is permitted exactly.
        assertTrue(policy.isCleartextTrafficPermitted("127.0.0.1"))
        assertTrue(policy.isCleartextTrafficPermitted("localhost"))

        // AC6/AC7 installed side: every other queried host is denied —
        // public hosts, unlisted local hosts, and neighbours of a permitted
        // host alike (includeSubdomains is false on every entry, so even
        // under localhost there is no subdomain-wide hole).
        for (host in listOf(
            "api.example.org",
            "192.168.1.40",
            "10.0.2.2",
            "sub.localhost",
            "127.0.0.2",
        )) {
            if (host in BuildConfig.PM_LOCAL_HTTP_HOSTS.split(',').map { it.trim() }) continue
            assertFalse("cleartext to $host must be refused", policy.isCleartextTrafficPermitted(host))
        }

        // Whatever the build supplied as generated exceptions is permitted,
        // host-for-host, matching NetworkPolicy's model of this file.
        for (host in BuildConfig.PM_LOCAL_HTTP_HOSTS.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            assertTrue("generated exception for $host must be installed", policy.isCleartextTrafficPermitted(host))
        }
    }

    @Test
    fun platformRefusesCleartextToAnUnlistedHostAndAllowsLoopback() {
        val client = OkHttpClient.Builder().callTimeout(10.seconds).build()

        // TEST-NET-1: never a PhraseMatch backend, never on the list.
        val refused = runCatching {
            client.newCall(Request.Builder().url("http://192.0.2.100:8080/").build()).execute().close()
        }.exceptionOrNull()
        assertNotNull("cleartext to an unlisted host must fail", refused)
        assertTrue(
            "expected an installed-policy cleartext refusal, got: $refused",
            generateSequence(refused as Throwable?) { it.cause }
                .any { it.message?.contains("cleartext", ignoreCase = true) == true },
        )

        // The loopback development host is permitted: this connection gets
        // past the policy and fails only at the socket (nothing listens on
        // the reserved port 1).
        val loopback = runCatching {
            client.newCall(Request.Builder().url("http://127.0.0.1:1/").build()).execute().close()
        }.exceptionOrNull()
        assertNotNull("nothing listens on 127.0.0.1:1", loopback)
        val loopbackChain = generateSequence(loopback as Throwable?) { it.cause }.toList()
        assertFalse(
            "loopback cleartext must be permitted, got: $loopback",
            loopbackChain.any { it.message?.contains("cleartext", ignoreCase = true) == true },
        )
        assertTrue(
            "expected a socket-level failure for permitted loopback cleartext, got: $loopback",
            loopbackChain.any { it is java.net.SocketException || it is java.io.IOException },
        )
    }

    @Test
    fun applicationRequestsOnlyTheTwoNetworkPermissions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS,
        )
        // AGP auto-injects the app-scoped
        // `…DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` signature stub into
        // every debug build; what the *application* requests is everything
        // else, and that must be exactly the two network permissions.
        val applicationPermissions = (info.requestedPermissions ?: emptyArray())
            .filterNot { it.endsWith("DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION") }
            .toSet()
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
            ),
            applicationPermissions,
        )
    }

    // ---- connectivity monitor -------------------------------------------------

    @Test
    fun monitorReportsTheAvailableNetworkWithoutConsultingInternetValidation() {
        val app = instrumentationContext().applicationContext
        val monitor = AndroidNetworkMonitor(app)
        try {
            // The emulator has one network (its route to the host machine);
            // `adb reverse` loopback rides it. NET_CAPABILITY_VALIDATED may
            // or may not be set on it — either way the monitor reads the
            // network as connected, because validation is not its question
            // (AC14: a local network without public-internet validation
            // remains usable).
            val connectivityManager = app.getSystemService(ConnectivityManager::class.java)
            val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            assertNotNull("the test emulator must have a network", capabilities)
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { assertTrue(monitor.connected.first()) } }
            assertTrue(monitor.connected.value)
        } finally {
            monitor.close()
        }
        // Closing unregisters the callback without disturbing the last state.
        assertTrue(monitor.connected.value)
    }

    // ---- the Settings affordance and screen ------------------------------------

    @Test
    fun unconfiguredInstallationOffersSettings() {
        var opened = 0
        composeRule.setContent {
            PhraseMatchApp(unconfigured = true, onOpenSettings = { opened += 1 })
        }
        // AC3: an unconfigured installation says so and offers Settings.
        composeRule.onNodeWithTag("settings.unconfigured").assertExists()
        composeRule.onNodeWithTag("settings.open").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun launchedMainActivityOffersSettingsAlongsideTheLookupField() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // A fresh install meets the first-launch onboarding (GH-256);
            // an installation that already completed it goes straight to
            // the lookup screen. Both end at the same place.
            clickContinueIfOnboardingIsShown()
            composeRule.onNodeWithTag("lookup.input").assertExists()
            composeRule.onNodeWithTag("settings.open").assertExists()
        }
    }

    // ---- the onboarding fields --------------------------------------------------

    @Test
    fun sourceLanguageAndOnboardingFlagSurviveReopen() {
        val file = newStoreFile()
        val defaults = AppSettings("http://127.0.0.1:8080")
        try {
            val first = DataStoreSettingsStore.create(file, defaults)
            runBlocking {
                first.save(
                    AppSettings(
                        baseUrl = "https://pilot.example.org",
                        targets = TargetVisibility.GERMAN,
                        sourceLanguage = "ru",
                        onboardingDone = false,
                    ),
                )
            }
            first.close()

            // Reopening is only possible because the first instance was
            // closed — DataStore permits one live instance per file.
            val second = DataStoreSettingsStore.create(file, defaults)
            runBlocking {
                // AC8: the source language and the onboarding flag come
                // back exactly as they were saved.
                assertEquals(
                    AppSettings(
                        baseUrl = "https://pilot.example.org",
                        targets = TargetVisibility.GERMAN,
                        sourceLanguage = "ru",
                        onboardingDone = false,
                    ),
                    second.settings.first(),
                )
            }
            second.close()
        } finally {
            deleteStoreFiles(file)
        }
    }

    @Test
    fun storeSavedBeforeOnboardingReadsAsDone() {
        val file = newStoreFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )
        val store = DataStoreSettingsStore(
            dataStore,
            AppSettings("http://127.0.0.1:8080"),
            scope,
        )
        try {
            runBlocking {
                // A save from a build that predates the onboarding fields:
                // only the old keys exist in the file.
                dataStore.edit { preferences ->
                    preferences[booleanPreferencesKey("settings_saved")] = true
                    preferences[stringPreferencesKey("base_url")] = "https://legacy.example.org"
                    preferences[stringPreferencesKey("targets")] = TargetVisibility.GERMAN.name
                }
                val settings = store.settings.first()
                // AC9: the missing source language reads as the first
                // supported one and the missing flag as onboarding done —
                // an existing installation is never sent back through
                // onboarding, and its stored URL and targets survive.
                assertEquals("ru", settings.sourceLanguage)
                assertTrue(settings.onboardingDone)
                assertEquals("https://legacy.example.org", settings.baseUrl)
                assertEquals(TargetVisibility.GERMAN, settings.targets)
            }
        } finally {
            store.close()
            deleteStoreFiles(file)
        }
    }

    @Test
    fun settingsScreenSaveKeepsOnboardingFields() {
        val saved = mutableListOf<AppSettings>()
        composeRule.setContent {
            SettingsScreen(
                settings = AppSettings(
                    baseUrl = "https://pilot.example.org",
                    targets = TargetVisibility.GERMAN,
                    sourceLanguage = "ru",
                    onboardingDone = false,
                ),
                onSave = { saved += it },
                onBack = {},
            )
        }

        // AC10: Save hands over the settings it was given, the onboarding
        // fields untouched.
        composeRule.onNodeWithTag("settings.save").performClick()
        assertEquals(
            AppSettings(
                baseUrl = "https://pilot.example.org",
                targets = TargetVisibility.GERMAN,
                sourceLanguage = "ru",
                onboardingDone = false,
            ),
            saved.last(),
        )

        // The explicit Clear action nulls only the URL — the onboarding
        // fields stay exactly as they were given.
        composeRule.onNodeWithTag("settings.clear").performClick()
        assertEquals(
            AppSettings(
                baseUrl = null,
                targets = TargetVisibility.GERMAN,
                sourceLanguage = "ru",
                onboardingDone = false,
            ),
            saved.last(),
        )
    }

    @Test
    fun settingsScreenEditsUrlPicksTargetsClearsAndReportsRejection() {
        val saved = mutableListOf<AppSettings>()
        var backs = 0
        composeRule.setContent {
            SettingsScreen(
                settings = AppSettings("https://pilot.example.org", TargetVisibility.GERMAN),
                onSave = { candidate -> saved += candidate },
                onBack = { backs += 1 },
            )
        }

        // The field starts with exactly what the store holds.
        val urlField = composeRule.onNodeWithTag("settings.url")
        urlField.assert(hasText("pilot.example.org", substring = true))

        composeRule.onNodeWithTag("settings.targets.english").performClick()
        composeRule.onNodeWithTag("settings.save").performClick()
        assertEquals(AppSettings("https://pilot.example.org", TargetVisibility.ENGLISH), saved.last())

        // Change the URL with the semantics-based clear and a fresh typing,
        // asserting the field settled before pressing Save. Both clicks after
        // the edit go through the node's OnClick action: see the helper.
        urlField.performTextClearance()
        urlField.assert(hasText(""))
        urlField.performTextInput("https://beta.example.org")
        urlField.assert(hasText("beta.example.org", substring = true))
        clickThroughOnClickAction(composeRule.onNodeWithTag("settings.save"))
        assertEquals(
            "the field was showing https://beta.example.org, so Save must hand over exactly that",
            AppSettings("https://beta.example.org", TargetVisibility.ENGLISH),
            saved.last(),
        )

        // The explicit Clear action sends a null URL.
        clickThroughOnClickAction(composeRule.onNodeWithTag("settings.clear"))
        assertEquals(
            "every click above must reach onSave, so a lost click is visible in this diff",
            listOf(
                AppSettings("https://pilot.example.org", TargetVisibility.ENGLISH),
                AppSettings("https://beta.example.org", TargetVisibility.ENGLISH),
                AppSettings(null, TargetVisibility.ENGLISH),
            ),
            saved.toList(),
        )

        clickThroughOnClickAction(composeRule.onNodeWithTag("settings.back"))
        assertEquals(1, backs)
    }

    @Test
    fun settingsScreenSurfacesTheHostProvidedRejectionMessage() {
        composeRule.setContent {
            SettingsScreen(
                settings = AppSettings(null),
                onSave = {},
                onBack = {},
                error = "Cleartext to 192.168.1.40 is not permitted by this build's network security configuration.",
            )
        }
        composeRule.onNodeWithTag("settings.error")
            .assert(hasText("192.168.1.40", substring = true))
    }

    // ---- helpers ----------------------------------------------------------------

    /** Completes the first-launch onboarding when the launched activity is
     *  showing it, and waits for the lookup screen either way: a fresh
     *  install meets onboarding, an installation that already completed it
     *  goes straight to lookup, and which of the two this is depends only
     *  on what ran before. */
    private fun clickContinueIfOnboardingIsShown() {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasTestTag("onboarding.continue"))
                .fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodes(hasTestTag("lookup.input"))
                    .fetchSemanticsNodes().isNotEmpty()
        }
        val onboardingShown = composeRule.onAllNodes(hasTestTag("onboarding.continue"))
            .fetchSemanticsNodes().isNotEmpty()
        if (onboardingShown) {
            composeRule.onNodeWithTag("onboarding.continue").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(hasTestTag("lookup.input"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    /** Clicks a node through its OnClick accessibility action.
     *
     *  The Settings test uses this for every click that follows a text edit.
     *  `performClick()` injects a touch at the node's centre, and after the
     *  URL field was edited that touch was swallowed now and then — the click
     *  disappeared with no complaint from the framework and the save simply
     *  never arrived. Invoking the node's own accessibility action runs the
     *  same `onClick` handler without a window hit test, so nothing can eat
     *  it. Nothing about the screen changes: a real tap takes the same path
     *  through the same handler. */
    private fun clickThroughOnClickAction(node: SemanticsNodeInteraction) {
        val onClick = node.fetchSemanticsNode("looking for the click target")
            .config
            .getOrNull(SemanticsActions.OnClick)
            ?.action
        composeRule.runOnIdle {
            checkNotNull(onClick) { "the node carries no OnClick action" }.invoke()
        }
        composeRule.waitForIdle()
    }

    private fun instrumentationContext(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    private fun newStoreFile(): File {
        val dir = File(
            instrumentationContext().filesDir,
            "junit-store-tests/${UUID.randomUUID()}",
        )
        dir.mkdirs()
        return File(dir, "settings.preferences_pb")
    }

    private fun deleteStoreFiles(file: File) {
        file.delete()
        File(file.absolutePath + ".lock").delete()
        file.parentFile?.delete()
    }
}
