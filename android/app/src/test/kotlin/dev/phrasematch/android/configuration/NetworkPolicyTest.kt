package dev.phrasematch.android.configuration

import dev.phrasematch.android.network.ClientConfiguration
import kotlin.time.Duration.Companion.seconds
import dev.phrasematch.android.network.newHttpClient
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * GH-58/5 (issue #79) on the JVM: the app's model of the cleartext policy
 * installed with this build (loopback baseline plus exactly the generated
 * `pmLocalHttpHosts` hosts — exact-host matching, never a subdomain), and the
 * fact that HTTPS goes through the platform's normal TLS validation rather
 * than any custom trust the client might install.
 */
class NetworkPolicyTest {

    // ---- https needs nothing; http needs its exact host --------------------

    @Test
    fun httpsNeverNeedsACleartextAllowance() {
        val policy = NetworkPolicy(emptySet())
        policy.checkInstalled(BackendEndpoint.parse("https://api.example.org"))
        policy.checkInstalled(BackendEndpoint.parse("https://PILOT.example.org:443/pm/"))
        policy.checkInstalled(BackendEndpoint.parse("https://[::1]:8443"))
    }

    @Test
    fun loopbackBaselinePermitsLocalDevelopmentOverPlainHttp() {
        val policy = NetworkPolicy.installed("")
        policy.checkInstalled(BackendEndpoint.parse("http://127.0.0.1:8080"))
        policy.checkInstalled(BackendEndpoint.parse("http://localhost:8080"))
        policy.checkInstalled(BackendEndpoint.parse("http://LocalHost:8080"))
        assertTrue(policy.permitsCleartext("127.0.0.1."))
        assertFalse(policy.permitsCleartext("sub.localhost"))
    }

    @Test
    fun unapprovedLocalHostIsRefusedWithTheHostNamed() {
        val policy = NetworkPolicy.installed("")
        // The emulator alias reaches the host machine directly, so it is a
        // cleartext host like any other and must be listed to be used.
        val failure = runCatching {
            policy.checkInstalled(BackendEndpoint.parse("http://10.0.2.2:8080"))
        }.exceptionOrNull() as InstalledCleartextException
        assertEquals("10.0.2.2", failure.host)
        assertTrue(failure.message!!.contains("not permitted"))
    }

    @Test
    fun generatedExceptionsMatchExactlyThatHostAndNoOther() {
        val policy = NetworkPolicy.installed("192.168.1.40,mac-studio.local")
        policy.checkInstalled(BackendEndpoint.parse("http://192.168.1.40:8080"))
        policy.checkInstalled(BackendEndpoint.parse("http://MAC-STUDIO.local:8080"))

        // Not neighbours, not subdomains: exact hosts only, which is what the
        // generated `<domain includeSubdomains="false">` entries mean.
        assertEquals(
            setOf("localhost", "127.0.0.1", "192.168.1.40", "mac-studio.local"),
            policy.cleartextHosts,
        )
        for (raw in listOf(
            "http://192.168.1.41:8080",
            "http://192.168.1.4:8080",
            "http://sub.mac-studio.local:8080",
            "http://10.0.2.2:8080",
        )) {
            val failure = runCatching { policy.checkInstalled(BackendEndpoint.parse(raw)) }
                .exceptionOrNull() as InstalledCleartextException
            assertNotNull(failure.host)
        }
    }

    @Test
    fun hostListsAreParsedTheWayTheBuildCarriesThem() {
        assertEquals(
            setOf("a.local", "b.local"),
            NetworkPolicy.installed("").parseHostList(" A.Local ,, b.local, "),
        )
        assertEquals(emptySet<String>(), NetworkPolicy.installed("").parseHostList(""))
    }

    // ---- HTTPS rides the platform's normal certificate validation ----------

    @Test
    fun theAppClientInstallsNoCustomTlsConfiguration() {
        // The app's only client factory is newHttpClient. Every TLS knob it
        // must leave at the platform default, or "normal platform
        // certificate validation" is a lie: the verifier, the pin set and
        // the protocol list must be plain OkHttp defaults, and the trust
        // material must be the JDK's own provider classes — a custom SSL
        // socket factory or trust manager would carry a different class.
        val client: OkHttpClient = newHttpClient(
            ClientConfiguration(BackendEndpoint.parse("https://pilot.example.org")),
        )
        val platformDefaults = OkHttpClient()
        assertSame(
            "the default hostname verifier must be kept",
            platformDefaults.hostnameVerifier,
            client.hostnameVerifier,
        )
        assertEquals("no custom protocol list", platformDefaults.protocols, client.protocols)
        val trust = requireNotNull(client.x509TrustManager) {
            "a trust manager must be present for the platform to verify with"
        }
        assertTrue(
            "the SSL socket factory and trust manager must be the JDK platform defaults, got " +
                "${client.sslSocketFactory.javaClass.name} / ${trust.javaClass.name}",
            client.sslSocketFactory.javaClass.name.startsWith("sun.security.ssl.") &&
                trust.javaClass.name.startsWith("sun.security.ssl."),
        )
    }

    @Test
    fun httpsEndpointsFailClosedThroughThePlatformTlsStack() {
        // The same endpoint asked over https against a peer that answers plain
        // HTTP must fail with a TLS error from the platform stack: the client
        // neither downgrades to cleartext nor skips verification. The request
        // URL — not just the endpoint model — is https.
        //
        // A plain ServerSocket does the serving here rather than MockWebServer,
        // because this compat server has no TLS mode: asked for https, it reads
        // the ClientHello as the start of an HTTP request and never answers, so
        // the outcome was a race against the call deadline — the run before
        // this rewrite failed with `InterruptedIOException: timeout` rather than
        // a TLS error. This peer reads the hello and
        // answers HTTP immediately, which is deterministic. It reads those five
        // bytes for a second reason too: a client that had downgraded to
        // cleartext would open the socket with "GET /", not a TLS record.
        val server = ServerSocket(0)
        val port = server.localPort
        var firstBytes = ByteArray(0)
        val peer = Thread {
            try {
                server.accept().use { socket ->
                    val hello = ByteArray(5)
                    DataInputStream(socket.getInputStream()).readFully(hello)
                    firstBytes = hello
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    socket.getOutputStream().flush()
                }
            } catch (_: IOException) {
                // The peer hung up on us; the assertions below report that.
            }
        }
        peer.isDaemon = true
        peer.start()
        val failure: Throwable?
        try {
            val client: OkHttpClient = newHttpClient(
                ClientConfiguration(
                    BackendEndpoint.parse("https://127.0.0.1:$port"),
                    requestDeadline = 15.seconds,
                ),
            )
            failure = runCatching {
                client.newCall(
                    Request.Builder().url("https://127.0.0.1:$port/").build(),
                ).execute().use { it.body?.string() }
            }.exceptionOrNull()
        } finally {
            runCatching { server.close() }
            peer.join(5_000)
        }
        assertNotNull("an https client must fail closed against a non-TLS peer", failure)
        assertTrue(
            "expected a TLS failure, got: $failure",
            generateSequence(failure as Throwable?) { it.cause }
                .any { it is javax.net.ssl.SSLException },
        )
        assertTrue(
            "the client opened the plain socket with " +
                firstBytes.joinToString(" ") { "%02x".format(it.toInt()) } +
                ", so it tried TLS on that socket rather than downgrading to cleartext",
            firstBytes.size >= 2 && firstBytes[0] == 0x16.toByte() && firstBytes[1] == 0x03.toByte(),
        )
    }

    @Test
    fun cleartextTransportStillWorksWhenTlsIsNotRequested() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
        try {
            val client: OkHttpClient = newHttpClient(
                ClientConfiguration(
                    BackendEndpoint.parse("http://127.0.0.1:${server.port}"),
                    requestDeadline = 5.seconds,
                ),
            )
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body?.string())
            }
        } finally {
            runCatching { server.shutdown() }
        }
    }
}
