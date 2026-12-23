package dev.phrasematch.android.configuration

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.phrasematch.android.onboarding.SUPPORTED_SOURCE_LANGUAGES
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

/** The one application-owned [SettingsStore]: a Preferences DataStore holding
 *  nothing but the settings value.
 *
 *  First launch and an explicit clear are distinct states and the store is
 *  what tells them apart. Nothing ever saved leaves the stored keys empty,
 *  and an empty store means *first launch*: [settings] then emits the
 *  injected [defaults] (a Debug emulator's loopback URL; null everywhere
 *  else). The first save writes a marker alongside the value, so a later
 *  `AppSettings(null)` save is an explicit clear that survives every
 *  restart — the removed development URL is never resurrected as the
 *  default.
 *
 *  [save] writes marker, URL and targets inside one `edit` block: DataStore
 *  commits the whole [Preferences] snapshot, so the complete settings value
 *  lands atomically or not at all. Nothing else is ever stored here — cards,
 *  history and sessions have their own homes, and credentials never enter
 *  this file.
 *
 *  DataStore enforces one instance per file in a process, so production code
 *  creates exactly one — through [createDefault], in the application
 *  container — while tests inject their own file and defaults through
 *  [create]. */
class DataStoreSettingsStore(
    private val dataStore: DataStore<Preferences>,
    private val defaults: AppSettings,
    private val dataStoreScope: CoroutineScope,
) : SettingsStore {

    override val settings: Flow<AppSettings> =
        dataStore.data.map { preferences -> decode(preferences) ?: defaults }

    override suspend fun save(settings: AppSettings) {
        dataStore.edit { preferences ->
            preferences[KeySaved] = true
            val baseUrl = settings.baseUrl
            if (baseUrl == null) {
                preferences.remove(KeyBaseUrl)
            } else {
                preferences[KeyBaseUrl] = baseUrl
            }
            preferences[KeyTargets] = settings.targets.name
            preferences[KeySourceLanguage] = settings.sourceLanguage
            preferences[KeyOnboardingDone] = settings.onboardingDone
        }
    }

    /** Release this store's DataStore instance so a test can delete the file
     *  or re-open it: DataStore expects one live instance per file, and an
     *  instance whose scope is still running is still using it. Cancelling
     *  the scope this store was created with detaches the instance — but
     *  cancelling alone does not: DataStore removes the file from its set of
     *  active files only when the scope's job has *completed*, which happens
     *  asynchronously after `cancel()` returns, on whichever thread finishes
     *  the last child. A re-open that reads the file before that moment sees
     *  the stale entry and fails with "multiple DataStores active for the
     *  same file". So [close] also waits for the job to complete: when it
     *  returns, the file is released and the next instance can open it. */
    fun close() {
        val job = dataStoreScope.coroutineContext[Job]
        dataStoreScope.cancel()
        runBlocking { job?.join() }
    }

    /** The stored settings, or null when nothing has ever been saved —
     *  first launch, which is where [defaults] apply instead. A store saved
     *  before the onboarding fields existed carries only the old keys: the
     *  missing source language reads as the first supported one and the
     *  missing flag as onboarding done, so an existing installation is never
     *  sent back through onboarding. A stored source this build no longer
     *  supports reads as the first supported one, the same rule a saved
     *  value that no longer parses follows. */
    private fun decode(preferences: Preferences): AppSettings? {
        if (preferences[KeySaved] != true) return null
        val storedTargets = preferences[KeyTargets]
        val storedSource = preferences[KeySourceLanguage]
        return AppSettings(
            baseUrl = preferences[KeyBaseUrl],
            targets = TargetVisibility.entries.firstOrNull { it.name == storedTargets }
                ?: TargetVisibility.BOTH,
            sourceLanguage = SUPPORTED_SOURCE_LANGUAGES.firstOrNull { it == storedSource }
                ?: SUPPORTED_SOURCE_LANGUAGES.first(),
            onboardingDone = preferences[KeyOnboardingDone] ?: true,
        )
    }

    companion object {

        private val KeySaved = booleanPreferencesKey("settings_saved")
        private val KeyBaseUrl = stringPreferencesKey("base_url")
        private val KeyTargets = stringPreferencesKey("targets")
        private val KeySourceLanguage = stringPreferencesKey("source_language")
        private val KeyOnboardingDone = booleanPreferencesKey("onboarding_done")

        /** The file [createDefault] opens, in the same
         *  `filesDir/datastore/` location the `preferencesDataStore` delegate
         *  uses, under a name that says what it holds. */
        const val DEFAULT_FILE_NAME: String = "phrasematch_settings.preferences_pb"

        /** The application installation's store: the default file, with the
         *  defaults the caller computed for this build and hardware (see
         *  [AppSettings.debugEmulatorDefaultBaseUrl]). */
        fun createDefault(context: Context, defaults: AppSettings): DataStoreSettingsStore =
            create(
                file = File(context.applicationContext.filesDir, "datastore/$DEFAULT_FILE_NAME"),
                defaults = defaults,
            )

        /** A store over exactly [file] with exactly [defaults] — the
         *  injectable storage location and defaults for tests. Every call
         *  creates another DataStore instance, so the caller must [close] it
         *  before another store opens the same file. */
        fun create(
            file: File,
            defaults: AppSettings,
            scope: CoroutineScope? = null,
        ): DataStoreSettingsStore {
            val dataStoreScope = scope ?: CoroutineScope(SupervisorJob())
            val dataStore = PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { file },
            )
            return DataStoreSettingsStore(dataStore, defaults, dataStoreScope)
        }
    }
}
