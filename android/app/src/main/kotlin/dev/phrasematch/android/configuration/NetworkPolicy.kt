package dev.phrasematch.android.configuration

/** The endpoint the platform's *installed* network security configuration
 *  refuses in cleartext, so the app can name the host and blame the policy
 *  before any socket is opened. */
class InstalledCleartextException(val host: String) : IllegalStateException(
    "cleartext traffic to \"$host\" is not permitted by the network security " +
        "configuration installed with this build",
)

/** The app's model of the cleartext policy installed with this build.
 *
 *  HTTPS is always permitted and needs no allowance here at all: the platform
 *  validates certificates through its normal trust system — the client is
 *  [newHttpClient], which sets no custom SSL socket factory, no trust
 *  manager and no certificate pin, and the installed configuration declares
 *  no custom trust anchors.
 *
 *  Plain HTTP needs a matching exact-host entry in the installed
 *  configuration, and the installed configuration is generated from exactly
 *  the two sources this class knows: the committed baseline of loopback hosts
 *  (`localhost` and `127.0.0.1` — what `adb reverse` and host-side
 *  development reach) plus the exact-host development exceptions generated
 *  from the `pmLocalHttpHosts` build property (see
 *  `app/build.gradle.kts`). The lists match host-for-host, so
 *  [checkInstalled] refusing a host predicts the platform refusing it, and
 *  nothing in this design opens a wildcard or subdomain-wide cleartext hole:
 *  a host on the list permits exactly that host, never a subdomain of it.
 *
 *  A local-only host the build was not told about — a LAN address typed on a
 *  build generated without it — gets [InstalledCleartextException] at
 *  settings-apply time, before the first request, instead of an opaque
 *  transport failure later. */
class NetworkPolicy(val cleartextHosts: Set<String>) {

    /** Whether the installed configuration permits cleartext to [host]:
     *  exact, case-insensitive match, with a DNS root dot ignored on either
     *  side — the same equality a `<domain includeSubdomains="false">` entry
     *  has. */
    fun permitsCleartext(host: String): Boolean {
        val needle = host.lowercase().removeSuffix(".")
        return cleartextHosts.any { it.lowercase().removeSuffix(".") == needle }
    }

    /** Throw [InstalledCleartextException] when [endpoint] is plain HTTP
     *  against a host the installed configuration does not permit. HTTPS
     *  endpoints and permitted hosts pass silently. */
    fun checkInstalled(endpoint: BackendEndpoint) {
        val scheme = endpoint.baseUrl.scheme
        if (scheme == "https") return
        val host = endpoint.baseUrl.host
        if (!permitsCleartext(host)) throw InstalledCleartextException(host)
    }

    /** A policy for the *installed* configuration of this build: the
     *  committed loopback baseline plus the exact hosts generated from the
     *  `pmLocalHttpHosts` property — passed here as the machine-readable
     *  comma-separated string baked into `BuildConfig.PM_LOCAL_HTTP_HOSTS`,
     *  empty on any build that supplied no property. */
    fun withGeneratedHosts(generatedHosts: String): NetworkPolicy =
        NetworkPolicy(
            cleartextHosts = cleartextHosts + parseHostList(generatedHosts),
        )

    /** Split a comma-separated host list the way the build script and
     *  `BuildConfig` carry it: trimmed entries, empty entries dropped,
     *  lower-cased. */
    fun parseHostList(raw: String): Set<String> =
        raw.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    companion object {

        /** The hosts `res/xml/network_security_config.xml` commits as its
         *  cleartext allowance: development loopback, exactly. */
        val BASELINE_HOSTS: Set<String> = setOf("localhost", "127.0.0.1")

        /** The policy of a build that was generated with [generatedHosts]
         *  (see [withGeneratedHosts]). */
        fun installed(generatedHosts: String = ""): NetworkPolicy =
            NetworkPolicy(BASELINE_HOSTS).withGeneratedHosts(generatedHosts)
    }
}
