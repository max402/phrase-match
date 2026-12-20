package app.phrasematch.http

import app.phrasematch.domain.DomainJson
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.Ordered
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/**
 * T-008's request-guard suite: poc-plan §2's loopback access rule and §4's
 * pre-decode body cap, exercised by calling [ApiRequestGuard] exactly as the
 * container does — a request in, a response out, and a filter chain that records
 * whether the request was allowed downstream.
 *
 * The guard is driven directly rather than through a web context because every
 * decision here is made from request state the test can state exactly: the
 * authority in the `Host` header, the port the request arrived on, the presence
 * or absence of an `Origin`, and the bytes a request actually carries as opposed
 * to the length it declares. A `Content-Length` header a client lied about and a
 * chunked request that declares no length at all are the two cases §4's cap has
 * to survive, and both are unstatable through a request builder that derives the
 * length from the body — so those requests report their own declared length,
 * which is what a real chunked request does.
 *
 * Which requests the guard *sees* is decided by the container's filter mapping
 * (the decoded, normalized path), not by the guard — so it is asserted here as
 * a registration fact (the URL pattern, its async support, and its place in the
 * chain) and on a live server in [LookupControllerTest], which shows `/health`
 * unswept, and a percent-encoded spelling of an API route swept exactly like
 * the canonical one.
 *
 * Every refusal is asserted as a §4 envelope read from the response body —
 * exactly `{code,message,retryable}`, the code's own status, no retry promised
 * where §4 forbids it — and as a chain that never ran, because the point of
 * placing these checks before decoding is that nothing downstream of them
 * happens for a request that fails them.
 */
class ApiRequestGuardTest {

    private val guard = ApiRequestGuard()

    // --- authority (§2: require the service's own loopback Host and port) ------

    @Test
    fun `the service's own loopback host and port are allowed through`() {
        val run = filter(request(host = "127.0.0.1:8080", localPort = 8080))
        assertTrue(run.allowed, "a request to the service's own loopback address must reach the controller")
        assertNotARefusal(run)
    }

    @Test
    fun `localhost and the IPv6 loopback are loopback too`() {
        assertTrue(filter(request(host = "localhost:8080", localPort = 8080)).allowed)
        assertTrue(filter(request(host = "LOCALHOST:8080", localPort = 8080)).allowed) { "the host part of an authority is case-insensitive" }
        assertTrue(filter(request(host = "[::1]:8080", localPort = 8080)).allowed)
        assertTrue(filter(request(host = "[0:0:0:0:0:0:0:1]:8080", localPort = 8080)).allowed) {
            "::1 in its expanded spelling is the same address"
        }
        assertTrue(filter(request(host = "127.0.0.2:8080", localPort = 8080)).allowed) {
            "all of 127.0.0.0/8 is loopback on this machine"
        }
    }

    @Test
    fun `a host that is not a loopback literal answers the forbidden_origin envelope`() {
        for (host in listOf("phrasematch.example:8080", "127.example.com:8080", "0127.0.0.1:8080", "127.0.0.1.example:8080", "[::2]:8080")) {
            val run = filter(request(host = host, localPort = 8080))
            assertFalse(run.allowed, "Host: $host must not reach the controller")
            assertEnvelope(run, "forbidden_origin", 403, retryable = false) { "Host: $host" }
        }
    }

    @Test
    fun `a host name that could resolve to loopback is refused without resolving it`() {
        // DNS rebinding is the shape this check exists for: `phrasematch.localhost`
        // and any domain currently pointing at 127.0.0.1 resolve to loopback, and
        // accepting them would make the check a question about DNS rather than
        // about where the request actually came.
        val run = filter(request(host = "phrasematch.localhost:8080", localPort = 8080))
        assertFalse(run.allowed)
        assertEnvelope(run, "forbidden_origin", 403, retryable = false)
    }

    @Test
    fun `the port must be the port the request arrived on`() {
        val wrongPort = filter(request(host = "127.0.0.1:8081", localPort = 8080))
        assertFalse(wrongPort.allowed, "a request aimed at another port is not this service's own")
        assertEnvelope(wrongPort, "forbidden_origin", 403, retryable = false)

        // A host with no written port means the scheme's default port, so it only
        // matches a service actually serving on 80.
        assertTrue(filter(request(host = "127.0.0.1", localPort = 80)).allowed)
        assertFalse(filter(request(host = "127.0.0.1", localPort = 8080)).allowed) {
            "127.0.0.1 with no port is 127.0.0.1:80, not the port this service is on"
        }
    }

    @Test
    fun `an authority the guard cannot read is refused rather than guessed at`() {
        for (host in listOf("", "   ", ":8080", "127.0.0.1:notaport", "127.0.0.1:0", "127.0.0.1:65536", "[::1", "::1]")) {
            val run = filter(request(host = host, localPort = 8080))
            assertFalse(run.allowed, "Host: \"$host\" is not a readable authority")
            assertEnvelope(run, "forbidden_origin", 403, retryable = false) { "Host: \"$host\"" }
        }
    }

    @Test
    fun `a request that claims the Host header twice is refused`() {
        val request = request(host = "127.0.0.1:8080", localPort = 8080)
        request.addHeader("Host", "127.0.0.2:8080")
        val run = filter(request)
        assertFalse(run.allowed)
        assertEnvelope(run, "forbidden_origin", 403, retryable = false)
    }

    @Test
    fun `with no Host header the container's own authority is what is checked`() {
        // HTTP/1.1 always carries Host; this path covers requests that carry the
        // authority only as a server name, and it is held to the same rule.
        val loopback = request(localPort = 8080).apply {
            setServerName("localhost")
            setServerPort(8080)
        }
        assertTrue(filter(loopback).allowed)

        val foreign = request(localPort = 8080).apply {
            setServerName("phrasematch.example")
            setServerPort(8080)
        }
        assertFalse(filter(foreign).allowed)
        assertEnvelope(filter(foreign), "forbidden_origin", 403, retryable = false)
    }

    // --- origin (§2: no cross-origin access; native clients and the proxy carry none)

    @Test
    fun `a request with no Origin reaches the controller`() {
        // The macOS app sends no Origin, and the browser companion's proxy checks
        // the browser's Origin itself and leaves it off the upstream request.
        val run = filter(request(host = "127.0.0.1:8080", localPort = 8080))
        assertTrue(run.allowed)
    }

    @Test
    fun `an Origin naming the service's own origin is allowed`() {
        assertTrue(filter(request(host = "127.0.0.1:8080", localPort = 8080, origin = "http://127.0.0.1:8080")).allowed)
        assertTrue(filter(request(host = "127.0.0.1:80", localPort = 80, origin = "http://127.0.0.1")).allowed) {
            "no port and the scheme's default port are the same origin"
        }
        assertTrue(filter(request(host = "127.0.0.1:8080", localPort = 8080, origin = "HTTP://127.0.0.1:8080")).allowed) {
            "scheme and host are compared case-insensitively"
        }
        assertTrue(filter(request(host = "localhost:8080", localPort = 8080, origin = "http://localhost:8080")).allowed)
        assertTrue(filter(request(host = "[::1]:8080", localPort = 8080, origin = "http://[::1]:8080")).allowed)
    }

    @Test
    fun `an Origin naming any other origin answers forbidden_origin and stops the request`() {
        for (origin in listOf("http://127.0.0.1:5500", "http://localhost:8080", "null", "http://127.0.0.1", "https://127.0.0.1:8080", "http://127.0.0.1:8080/app", "*")) {
            val run = filter(request(host = "127.0.0.1:8080", localPort = 8080, origin = origin))
            assertFalse(run.allowed, "Origin: $origin is not this service's own origin")
            assertEnvelope(run, "forbidden_origin", 403, retryable = false) { "Origin: $origin" }
        }
    }

    @Test
    fun `an Origin sent twice with two different values is refused, and sent twice with one value is not`() {
        val ambiguous = request(host = "127.0.0.1:8080", localPort = 8080, origin = "http://127.0.0.1:5500")
        ambiguous.addHeader("Origin", "http://127.0.0.1:8080")
        assertFalse(filter(ambiguous).allowed)
        assertEnvelope(filter(ambiguous), "forbidden_origin", 403, retryable = false)

        val forwardedTwice = request(host = "127.0.0.1:8080", localPort = 8080, origin = "http://127.0.0.1:8080")
        forwardedTwice.addHeader("Origin", "http://127.0.0.1:8080")
        assertTrue(filter(forwardedTwice).allowed) { "a proxy that duplicated one value changed nothing" }
    }

    // --- registry (§4: API paths start at /api/v1, and GH-155 puts the v2
    // session routes behind the same guard; /health is plain liveness)
    //
    // The guard itself answers every request the container maps to it — on a
    // live server [LookupControllerTest] shows `/health` unswept and an
    // encoded spelling of an API route swept exactly like the canonical one.
    // What is checked here is the registry that decides *which* requests reach
    // the filter at all: the mapping the container matches decoded, normalized
    // paths against, its async support, and its place ahead of Boot's filters.

    @Test
    fun `the registration puts the guard on the api tree, async-supported, ahead of every application filter`() {
        val registration = StreamingHttpConfiguration().apiRequestGuard()
        assertEquals(
            setOf(StreamingHttpConfiguration.API_URL_PATTERN, StreamingHttpConfiguration.API_V2_URL_PATTERN),
            registration.urlPatterns,
        ) {
            "the guard must be registered for the /api/v1 and /api/v2 trees (GH-155 keeps the " +
                "loopback Host/Origin boundary on the v2 routes) and nothing else"
        }
        assertTrue(registration.isAsyncSupported) {
            "the lookup route starts MVC async request processing, which a non-async-supported filter would block"
        }
        assertEquals(Ordered.HIGHEST_PRECEDENCE, registration.order) {
            "the guard is registered first in the filter chain, ahead of every application filter; " +
                "Boot's form-content filter is switched off at this boundary " +
                "(spring.mvc.formcontent.filter.enabled in application.yml), so no ordered decoder is left " +
                "to read a form body ahead of §4's cap"
        }
    }

    // --- body cap (§4: cap request bodies at 32 KiB before decoding) -----------

    @Test
    fun `a body of exactly 32 KiB is allowed and reaches the controller intact`() {
        val body = ByteArray(API_MAX_BODY_BYTES) { 'a'.code.toByte() }
        val run = filter(request(host = "127.0.0.1:8080", localPort = 8080, body = body))
        assertTrue(run.allowed, "32 KiB is inside the cap §4 sets")
        val downstream = checkNotNull(run.downstreamRequest)
        assertEquals(body.toList(), downstream.inputStream.readAllBytes().toList()) { "the controller must read the same bytes" }
        assertEquals(API_MAX_BODY_BYTES.toLong(), downstream.contentLengthLong) { "the length downstream reports is the length the server measured" }
        assertEquals(API_MAX_BODY_BYTES, downstream.reader.use { it.readText().length }) { "the body is readable through the reader too" }
    }

    @Test
    fun `one byte above the cap answers payload_too_large and never reaches the controller`() {
        val run = filter(request(host = "127.0.0.1:8080", localPort = 8080, body = ByteArray(API_MAX_BODY_BYTES + 1) { 'a'.code.toByte() }))
        assertFalse(run.allowed)
        assertEnvelope(run, "payload_too_large", 413, retryable = false)
    }

    @Test
    fun `a chunked body is capped by the read, because a chunked request declares no length`() {
        val allowed = ByteArray(API_MAX_BODY_BYTES) { 'a'.code.toByte() }
        val allowedRun = filter(chunkedRequest(host = "127.0.0.1:8080", localPort = 8080, body = allowed))
        assertTrue(allowedRun.allowed, "a 32 KiB chunked body is within the cap")
        assertEquals(
            allowed.toList(),
            checkNotNull(allowedRun.downstreamRequest).inputStream.readAllBytes().toList(),
            "the whole chunked body must still be readable downstream",
        )

        val oversized = filter(chunkedRequest(host = "127.0.0.1:8080", localPort = 8080, body = ByteArray(API_MAX_BODY_BYTES + 4096) { 'a'.code.toByte() }))
        assertFalse(oversized.allowed, "a chunked body above the cap must be refused even with no Content-Length")
        assertEnvelope(oversized, "payload_too_large", 413, retryable = false)
    }

    @Test
    fun `a Content-Length the client lied about is capped by the read`() {
        // The request declares 5 bytes and carries 40 KiB: the header cannot be
        // the cap, because the header is the client's claim.
        val request = declaredLengthRequest(5L, host = "127.0.0.1:8080", localPort = 8080)
            .apply { setContent(ByteArray(API_MAX_BODY_BYTES + 4096) { 'a'.code.toByte() }) }
        val run = filter(request)
        assertFalse(run.allowed)
        assertEnvelope(run, "payload_too_large", 413, retryable = false)
    }

    @Test
    fun `a declared length above the cap is refused without reading a single body byte`() {
        // The point of consulting the header first is that an oversized body is
        // refused without buffering it: the service never pays for what it will
        // not accept.
        val request = ReadCountingRequest(host = "127.0.0.1:8080", localPort = 8080)
            .apply { setContent(ByteArray(API_MAX_BODY_BYTES + 4096) { 'a'.code.toByte() }) }
        val run = filter(request)
        assertFalse(run.allowed)
        assertEnvelope(run, "payload_too_large", 413, retryable = false)
        assertEquals(0, request.reads) { "a body that cannot fit must not be read at all" }
    }

    @Test
    fun `an oversized body is buffered at most one byte past the cap`() {
        // Reading MAX+1 and refusing is what bounds the cost of an attack: the
        // service's memory for an oversized request is the cap plus one, not
        // whatever size the client decided to send.
        val request = ReadCountingRequest(host = "127.0.0.1:8080", localPort = 8080)
            .apply { setContent(ByteArray(4 * API_MAX_BODY_BYTES) { 'a'.code.toByte() }) }
        // No declared length, so the read is the verdict.
        val oversized = object : ReadCountingRequest("127.0.0.1:8080", 8080) {
            init { setContent(ByteArray(4 * API_MAX_BODY_BYTES) { 'a'.code.toByte() }) }

            override fun getContentLengthLong(): Long = -1
            override fun getContentLength(): Int = -1
        }
        assertFalse(filter(oversized).allowed)
        assertTrue(oversized.reads <= API_MAX_BODY_BYTES + 1) {
            "the guard read ${oversized.reads} bytes of a ${4 * API_MAX_BODY_BYTES}-byte body"
        }
        assertEquals(0, request.reads)
    }

    @Test
    fun `an empty body is not oversized, and the guard leaves it for the controller to refuse`() {
        // §4's 400 for a body that is not one valid lookup document is the
        // controller's verdict; the cap is only about size.
        val run = filter(request(host = "127.0.0.1:8080", localPort = 8080, body = ByteArray(0)))
        assertTrue(run.allowed)
        assertEquals(0, checkNotNull(run.downstreamRequest).inputStream.readAllBytes().size)
    }

    /**
     * The cap is a rule about bytes, not about methods: a `GET` or `HEAD` that
     * declares or carries a body above the cap is refused exactly as a `POST` is,
     * by the declared length when the declaration is already over the cap (with
     * no body byte read) and by the bounded read when the request declares no
     * length at all (review round 1: exempting these methods left an oversized
     * body on a real API route uncapped).
     */
    @Test
    fun `a declared or unknown-length body above the cap is refused on GET and HEAD too`() {
        for (method in listOf("GET", "HEAD")) {
            val declared = ReadCountingRequest(host = "127.0.0.1:8080", localPort = 8080, method = method)
                .apply { setContent(ByteArray(API_MAX_BODY_BYTES + 4096) { 'a'.code.toByte() }) }
            val declaredRun = filter(declared)
            assertFalse(declaredRun.allowed, "$method declares a body above the cap, so the cap applies to it")
            assertEnvelope(declaredRun, "payload_too_large", 413, retryable = false) { "$method with a declared length" }
            assertEquals(0, declared.reads, "$method whose declared length is already over the cap must not be read at all")

            val oversized = ByteArray(API_MAX_BODY_BYTES + 4096) { 'a'.code.toByte() }
            val unknownLengthRun = filter(chunkedRequest(host = "127.0.0.1:8080", localPort = 8080, method = method, body = oversized))
            assertFalse(unknownLengthRun.allowed, "$method with no declared length is capped by the read of what it carries")
            assertEnvelope(unknownLengthRun, "payload_too_large", 413, retryable = false) { "$method with no declared length" }
        }
    }

    /**
     * The other side of the same rule: a request that carries no body is capped
     * by a read that finds nothing, and it goes downstream as it came — the
     * card and history `GET`s are served exactly as they were before the cap
     * covered every method.
     */
    @Test
    fun `a bodyless GET or HEAD still reaches the controller`() {
        for (method in listOf("GET", "HEAD")) {
            val run = filter(request(path = "/api/v1/history", method = method, host = "127.0.0.1:8080", localPort = 8080))
            assertTrue(run.allowed, "$method with no body is served as before")
            assertNotARefusal(run)
            assertEquals(0, checkNotNull(run.downstreamRequest).inputStream.readAllBytes().size, "$method has no body to hand downstream")
        }
    }

    @Test
    fun `a refusal carries the §4 envelope and nothing else`() {
        val run = filter(request(host = "phrasematch.example:8080", localPort = 8080, body = ByteArray(16) { 'a'.code.toByte() }))
        val document = assertEnvelope(run, "forbidden_origin", 403, retryable = false)
        assertTrue(document.get("message").asText().isNotBlank())
        assertTrue(document.get("message").asText().length < 500, "the message stays inside the envelope's own limit")
        assertEquals(
            "application/json",
            run.response.contentType?.substringBefore(';')?.lowercase(),
            "a refusal is a JSON answer, not a stream",
        )
        val declared = run.response.getHeader("Content-Length")?.toLongOrNull()
        assertEquals(run.response.contentAsByteArray.size.toLong(), declared) {
            "the Content-Length the guard states must be the body it wrote"
        }
    }

    // --- helpers ----------------------------------------------------------------

    private class GuardRun(val response: MockHttpServletResponse, val downstreamRequest: HttpServletRequest?, val allowed: Boolean)

    private class RecordingChain : FilterChain {
        var downstreamRequest: HttpServletRequest? = null
        var ran = false

        override fun doFilter(request: ServletRequest, response: ServletResponse) {
            ran = true
            downstreamRequest = request as HttpServletRequest
        }
    }

    private fun filter(request: HttpServletRequest): GuardRun {
        val response = MockHttpServletResponse()
        val chain = RecordingChain()
        guard.doFilter(request, response, chain)
        return GuardRun(response, chain.downstreamRequest, chain.ran)
    }

    private fun request(
        path: String = "/api/v1/lookups",
        method: String = "POST",
        host: String? = null,
        localPort: Int = 8080,
        origin: String? = null,
        body: ByteArray? = null,
    ): MockHttpServletRequest {
        val request = MockHttpServletRequest(method, path)
        request.setLocalPort(localPort)
        if (host != null) request.addHeader("Host", host)
        if (origin != null) request.addHeader("Origin", origin)
        if (body != null) request.setContent(body)
        return request
    }

    /** A request that reports "no length declared", as a chunked request does. */
    private class ChunkedRequest(
        host: String,
        localPort: Int,
        body: ByteArray,
        method: String = "POST",
    ) : MockHttpServletRequest(method, "/api/v1/lookups") {
        init {
            setLocalPort(localPort)
            addHeader("Host", host)
            addHeader("Transfer-Encoding", "chunked")
            setContent(body)
        }

        override fun getContentLengthLong(): Long = -1
        override fun getContentLength(): Int = -1
    }

    private fun chunkedRequest(host: String, localPort: Int, body: ByteArray, method: String = "POST") =
        ChunkedRequest(host, localPort, body, method)

    /** A request whose declared length is fixed regardless of the bytes it carries. */
    private class DeclaredLengthRequest(private val declared: Long, host: String, localPort: Int) : MockHttpServletRequest("POST", "/api/v1/lookups") {
        init {
            setLocalPort(localPort)
            addHeader("Host", host)
        }

        override fun getContentLengthLong(): Long = declared
        override fun getContentLength(): Int = declared.toInt()
    }

    private fun declaredLengthRequest(declared: Long, host: String, localPort: Int) =
        DeclaredLengthRequest(declared, host, localPort)

    /** A request that counts every byte its body stream is asked to read. */
    private open class ReadCountingRequest(
        host: String,
        localPort: Int,
        method: String = "POST",
    ) : MockHttpServletRequest(method, "/api/v1/lookups") {
        var reads = 0
            private set

        init {
            setLocalPort(localPort)
            addHeader("Host", host)
        }

        override fun getInputStream(): ServletInputStream = Counting(super.getInputStream())

        private inner class Counting(private val delegate: ServletInputStream) : ServletInputStream() {
            override fun read(): Int {
                val read = delegate.read()
                if (read >= 0) reads++
                return read
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val read = delegate.read(b, off, len)
                if (read > 0) reads += read
                return read
            }

            override fun available(): Int = delegate.available()
            override fun isFinished(): Boolean = delegate.isFinished()
            override fun isReady(): Boolean = delegate.isReady()
            override fun setReadListener(listener: ReadListener) = delegate.setReadListener(listener)
            override fun close() = delegate.close()
        }
    }

    private fun assertNotARefusal(run: GuardRun) {
        assertEquals(200, run.response.status, "an allowed request is not answered by the guard")
    }

    /** Asserts the §4 envelope on the response the guard wrote, and returns the document. */
    private fun assertEnvelope(run: GuardRun, code: String, status: Int, retryable: Boolean, hint: () -> Any = { "" }): JsonNode {
        val context = hint()
        val body = run.response.contentAsByteArray.toString(Charsets.UTF_8)
        val document = DomainJson.readDocument(body)
        assertEquals(
            setOf("code", "message", "retryable"),
            document.fieldNames().asSequence().toSet(),
            "the envelope is exactly §4's {code,message,retryable}$context",
        )
        assertEquals(code, document.get("code").asText(), "envelope code$context")
        assertEquals(retryable, document.get("retryable").asBoolean(), "retryable for $code$context")
        assertTrue(document.get("message").asText().isNotBlank(), "the message is present$context")
        assertEquals(status, run.response.status, "HTTP status for $code$context")
        assertFalse(run.allowed, "a refused request must not reach the controller$context")
        assertNotNull(run.response.getHeader("Content-Type"), "a refusal states its media type$context")
        return document
    }
}
