package dev.phrasematch.android.network

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.EndpointRejection
import dev.phrasematch.android.configuration.InvalidEndpointException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// Strict endpoint parsing and the canonical backendKey (GH-126, AC1): the
// ticket's normalization example, prefix preservation onto the contract's
// request paths, the http-locality policy (loopback, RFC 1918, .local), and
// every named rejection — credentials, query, fragment, invalid host, and
// port. All of it is pure syntax: nothing here can reach the network.

class BackendEndpointTest {

    private fun rejection(raw: String): EndpointRejection {
        val failure = assertThrows(InvalidEndpointException::class.java) {
            BackendEndpoint.parse(raw)
        }
        assertEquals(raw, failure.raw)
        return failure.rejection
    }

    // ---- normalization and the canonical key (AC1) --------------------------

    @Test
    fun ticketExampleNormalizesToTheCanonicalKey() {
        val endpoint = BackendEndpoint.parse("https://PILOT.example.org:443/pm/")
        assertEquals("https://pilot.example.org/pm", endpoint.backendKey)
        assertEquals("/pm", endpoint.baseUrl.encodedPath)
    }

    @Test
    fun historyRouteIsBuiltUnderThePreservedPrefix() {
        val endpoint = BackendEndpoint.parse("https://PILOT.example.org:443/pm/")
        val url = endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments("api/v1/history")
            .build()
        assertEquals("https://pilot.example.org/pm/api/v1/history", url.toString())
    }

    @Test
    fun equivalentSpellingsProduceOneEndpoint() {
        val canonical = BackendEndpoint.parse("https://pilot.example.org/pm")
        assertEquals(canonical, BackendEndpoint.parse("https://PILOT.example.org:443/pm/"))
        assertEquals(canonical, BackendEndpoint.parse("https://pilot.example.org:443/pm"))
        assertEquals("https://pilot.example.org/pm", canonical.backendKey)
    }

    @Test
    fun defaultPortsAreDropped() {
        assertEquals("https://example.org", BackendEndpoint.parse("https://example.org:443").backendKey)
        assertEquals("http://localhost", BackendEndpoint.parse("http://localhost:80").backendKey)
        assertEquals("http://127.0.0.1:8080", BackendEndpoint.parse("http://127.0.0.1:8080").backendKey)
    }

    @Test
    fun nonDefaultPortIsPreserved() {
        assertEquals(
            "https://example.org:8443/pm",
            BackendEndpoint.parse("https://example.org:8443/pm").backendKey,
        )
    }

    @Test
    fun rootPathNormalizesToNoPath() {
        assertEquals("https://example.org", BackendEndpoint.parse("https://example.org/").backendKey)
        assertEquals("https://example.org", BackendEndpoint.parse("https://example.org///").backendKey)
    }

    @Test
    fun nonRootPathKeepsCaseAndEscapesVerbatim() {
        val endpoint = BackendEndpoint.parse("https://example.org/PM/a%2Fb")
        assertEquals("https://example.org/PM/a%2Fb", endpoint.backendKey)
        assertEquals("/PM/a%2Fb", endpoint.baseUrl.encodedPath)
    }

    @Test
    fun escapedDelimitersInPathAreNotConfusedWithQueryOrFragment() {
        // %3F and %23 are escaped data, not the literal "?" and "#" delimiters.
        val endpoint = BackendEndpoint.parse("https://example.org/a%3Fb%c2%23c")
        assertEquals("https://example.org/a%3Fb%c2%23c", endpoint.backendKey)
    }

    @Test
    fun upperCaseSchemeAndHostAreLowerCased() {
        assertEquals(
            "https://pilot.example.org/PM",
            BackendEndpoint.parse("HTTPS://Pilot.Example.ORG/PM").backendKey,
        )
    }

    @Test
    fun zeroPaddedDefaultPortIsCanonicalized() {
        assertEquals("https://example.org", BackendEndpoint.parse("https://example.org:00443").backendKey)
    }

    // ---- the http locality policy --------------------------------------------

    @Test
    fun httpIsAcceptedForLoopbackHosts() {
        for (raw in listOf(
            "http://localhost:8080/pm",
            "http://127.0.0.1/pm",
            "http://[::1]/pm",
            "http://[0:0:0:0:0:0:0:1]/pm",
        )) {
            BackendEndpoint.parse(raw)
        }
        assertEquals("http://localhost:8080/pm", BackendEndpoint.parse("http://localhost:8080/pm").backendKey)
        assertEquals("http://[::1]/pm", BackendEndpoint.parse("http://[::1]/pm").backendKey)
    }

    @Test
    fun httpIsAcceptedForRfc1918Ipv4Literals() {
        for (raw in listOf(
            "http://10.1.2.3/pm",
            "http://172.16.0.1",
            "http://172.31.255.255",
            "http://192.168.0.1",
        )) {
            BackendEndpoint.parse(raw)
        }
    }

    @Test
    fun httpIsAcceptedForLocalNames() {
        BackendEndpoint.parse("http://macstudio.local/pm")
        BackendEndpoint.parse("http://macstudio.local.")
        // A validated DNS root dot is ignored for the policy check.
        assertEquals(
            "http://macstudio.local./pm",
            BackendEndpoint.parse("http://macstudio.local./pm").backendKey,
        )
    }

    @Test
    fun httpIsRefusedForPublicHosts() {
        assertEquals(
            EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP,
            rejection("http://example.org/pm"),
        )
        assertEquals(
            EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP,
            rejection("http://8.8.8.8"),
        )
        assertEquals(
            EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP,
            rejection("http://sub.example.org"),
        )
    }

    @Test
    fun httpIsRefusedForIpv4OutsideRfc1918() {
        for (raw in listOf(
            "http://172.15.0.1",
            "http://172.32.0.1",
            "http://11.0.0.1",
            "http://192.169.1.1",
            "http://128.0.0.1",
        )) {
            assertEquals(raw, EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP, rejection(raw))
        }
    }

    @Test
    fun httpsIsAcceptedForAnyValidHost() {
        for (raw in listOf(
            "https://example.org",
            "https://8.8.8.8",
            "https://sub.example.org/pm",
            "https://[2001:db8::1]/pm",
        )) {
            BackendEndpoint.parse(raw)
        }
    }

    // ---- the named rejections -------------------------------------------------

    @Test
    fun credentialsAreRejected() {
        assertEquals(
            EndpointRejection.CREDENTIALS_NOT_ALLOWED,
            rejection("https://user@example.org"),
        )
        assertEquals(
            EndpointRejection.CREDENTIALS_NOT_ALLOWED,
            rejection("https://user:pass@example.org"),
        )
        assertEquals(
            EndpointRejection.CREDENTIALS_NOT_ALLOWED,
            rejection("http://u:p@127.0.0.1:8080/pm"),
        )
        // An @ in the path is not credentials: the authority ends at the first "/".
        BackendEndpoint.parse("https://example.org/a@b")
    }

    @Test
    fun queryIsRejected() {
        assertEquals(EndpointRejection.QUERY_NOT_ALLOWED, rejection("https://example.org?a=b"))
        assertEquals(
            EndpointRejection.QUERY_NOT_ALLOWED,
            rejection("https://example.org/pm?a=b"),
        )
    }

    @Test
    fun fragmentIsRejected() {
        assertEquals(EndpointRejection.FRAGMENT_NOT_ALLOWED, rejection("https://example.org#f"))
        assertEquals(
            EndpointRejection.FRAGMENT_NOT_ALLOWED,
            rejection("https://example.org/pm#f"),
        )
    }

    @Test
    fun otherSchemesAreRejected() {
        assertEquals(EndpointRejection.SCHEME_NOT_ALLOWED, rejection("ftp://example.org"))
        assertEquals(EndpointRejection.SCHEME_NOT_ALLOWED, rejection("ws://example.org"))
    }

    @Test
    fun nonAbsoluteUrlsAreRejected() {
        assertEquals(EndpointRejection.NOT_ABSOLUTE_URL, rejection(""))
        assertEquals(EndpointRejection.NOT_ABSOLUTE_URL, rejection("example.org"))
        assertEquals(EndpointRejection.NOT_ABSOLUTE_URL, rejection("example.org/pm"))
        assertEquals(EndpointRejection.NOT_ABSOLUTE_URL, rejection("/pm"))
        assertEquals(EndpointRejection.NOT_ABSOLUTE_URL, rejection("1p://example.org"))
    }

    @Test
    fun invalidHostsAreRejected() {
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https:///pm"))
        // Dotted numbers that are not valid IPv4 literals read as addresses.
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://999.1.1.1"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://1.2.3"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://1.2.3.4.5"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://ex..org"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://-bad.org"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://bad-.org"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://exa mple.org"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://host:80:90"))
        // Bracketed IPv6: unclosed, empty, and non-literal interiors.
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://[::1"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://[]"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://[hello world]"))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://[::1]x:80/pm"))
    }

    @Test
    fun invalidPortsAreRejected() {
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:0"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:70000"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:abc"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:443.5"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:-1"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("https://example.org:99999999999999999999"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("http://localhost:"))
        assertEquals(EndpointRejection.INVALID_PORT, rejection("http://[::1]:"))
    }

    @Test
    fun repeatedRootDotsAreRejected() {
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://pilot.example.org.."))
        assertEquals(EndpointRejection.INVALID_HOST, rejection("https://pilot.example.org../pm"))
    }

    @Test
    fun aSingleRootDotIsPreservedInTheKey() {
        assertEquals(
            "https://pilot.example.org./pm",
            BackendEndpoint.parse("https://pilot.example.org./pm").backendKey,
        )
    }

    @Test
    fun controlCharactersInPathAreRejected() {
        assertEquals(EndpointRejection.INVALID_PATH, rejection("https://example.org/a\tb"))
        assertEquals(EndpointRejection.INVALID_PATH, rejection("https://example.org/a\u0000b"))
    }

    @Test
    fun pathsOkHttpWouldRewriteAreRejected() {
        for (raw in listOf(
            "https://example.org/pm ",
            "https://example.org/a/../b",
            "https://example.org/./pm",
        )) {
            assertEquals(raw, EndpointRejection.INVALID_PATH, rejection(raw))
        }
    }

    // ---- IPv6 literals ---------------------------------------------------------

    @Test
    fun longFormIpv6ProducesTheCanonicalKey() {
        val endpoint = BackendEndpoint.parse("https://[0000:0:0:0:0:0:0:0001]:8443/pm")
        assertEquals("https://[::1]:8443/pm", endpoint.backendKey)
        assertEquals(BackendEndpoint.parse("https://[::1]:8443/pm"), endpoint)
    }

    @Test
    fun ipv6LoopbackIsPreservedAndLocalityCheckedOnParsedBytes() {
        assertEquals(
            "https://[::1]:8443/pm",
            BackendEndpoint.parse("https://[::1]:8443/pm").backendKey,
        )
        // Every textual spelling of ::1 is the loopback address.
        BackendEndpoint.parse("http://[0:0:0:0:0:0:0:1]/pm")
        assertEquals(
            EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP,
            rejection("http://[2001:db8::1]/pm"),
        )
        BackendEndpoint.parse("https://[2001:db8::1]/pm")
    }

    @Test
    fun leadingZeroIpv4IsAcceptedAsALiteral() {
        // 01.2.3.4 is a valid dotted quad; it is accepted as an address, not
        // reinterpreted as a name.
        BackendEndpoint.parse("https://01.2.3.4/pm")
    }
}