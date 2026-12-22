package dev.phrasematch.android.configuration

import kotlinx.coroutines.flow.Flow

/** Where the one application-owned settings value lives.
 *
 *  [settings] emits the effective settings: what was last saved, or the
 *  store's injected defaults on a first launch that has never saved
 *  anything. Saving an [AppSettings] with a null `baseUrl` is meaningful —
 *  it is an *explicit clear*, distinct from first launch — and it survives
 *  restarts, so a development URL a user removed is never restored as a
 *  default.
 *
 *  [save] persists the complete settings value in one atomic step: either
 *  every part of it is stored or nothing is, and a failure throws with the
 *  previously stored value intact. */
interface SettingsStore {

    /** The effective settings, current and future values, as one flow. */
    val settings: Flow<AppSettings>

    /** Persist [settings] atomically. Throws when persistence fails, leaving
     *  the stored value unchanged. */
    suspend fun save(settings: AppSettings)
}
