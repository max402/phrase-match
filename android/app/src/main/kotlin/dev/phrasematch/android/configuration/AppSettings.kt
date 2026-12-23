package dev.phrasematch.android.configuration

/** Which target languages the app shows. A target-only change never replaces
 *  a [BackendSession][BackendSession] — the backend, and everything running
 *  against it, is unchanged. */
enum class TargetVisibility { BOTH, GERMAN, ENGLISH }

/** Everything the user configures: the backend base URL as they typed it (or
 *  null when unconfigured), the visible targets, the source language to write
 *  in, and whether the first-launch onboarding has been completed.
 *
 *  [baseUrl] is stored verbatim so the Settings field can show exactly what
 *  was entered; it is validated and normalized only when a session is built
 *  from it (see [BackendEndpoint.parse]). Defaults to showing both targets.
 *  [sourceLanguage] defaults to the only supported source today and
 *  [onboardingDone] to true so every caller that is not the first-launch
 *  path starts past onboarding. */
data class AppSettings(
    val baseUrl: String?,
    val targets: TargetVisibility = TargetVisibility.BOTH,
    val sourceLanguage: String = "ru",
    val onboardingDone: Boolean = true,
) {

    companion object {

        /** The URL a Debug build on emulator hardware defaults to: plain
         *  http on the loopback address, where `adb reverse` forwarding
         *  delivers a host machine's backend to the emulator's own
         *  `127.0.0.1`. Every other installation — a physical device, or a
         *  non-Debug build — starts unconfigured (null) rather than guessing
         *  an address, and no hosted endpoint is ever hard-coded. */
        fun debugEmulatorDefaultBaseUrl(
            isDebugBuild: Boolean,
            isEmulatorHardware: Boolean,
        ): String? =
            if (isDebugBuild && isEmulatorHardware) "http://127.0.0.1:8080" else null
    }
}
