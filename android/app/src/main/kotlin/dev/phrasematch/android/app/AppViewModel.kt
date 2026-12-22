package dev.phrasematch.android.app

import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendSession
import java.util.UUID
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow

/** The screen's window onto the application-owned [AppContainer].
 *
 *  Every activity creates its own instance, and every instance reads the
 *  same container — so settings, the session, and a pending backend-change
 *  confirmation look identical from the lookup screen and the Settings
 *  screen, and clearing a dependency graph (ViewModel recreation) re-reads
 *  the same store without touching the session. */
class AppViewModel(private val container: AppContainer) : ViewModel() {

    val settings: StateFlow<AppSettings> = container.settings

    val session: StateFlow<BackendSession?> = container.session

    /** False until the store's first value has replaced the placeholder. */
    val settingsLoaded: StateFlow<Boolean> = container.settingsLoaded

    /** A backend change waiting for confirmation, shared across activities. */
    val pendingSettings: StateFlow<AppSettings?> = container.pendingSettings

    suspend fun apply(settings: AppSettings): Result<Unit> = container.apply(settings)

    suspend fun confirmBackendChange(): Result<Unit> = container.confirmBackendChange()

    fun cancelBackendChange() = container.cancelBackendChange()

    fun registerDirtyDraft(owner: UUID, dirty: Boolean) =
        container.registerDirtyDraft(owner, dirty)
}
