package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import org.springframework.http.ResponseEntity
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The loopback access rule of poc-plan §2 and the pre-decode body cap of §4 for
 * every API route. [StreamingHttpConfiguration] registers it as a servlet filter
 * mapped to the `/api/v1` and `/api/v2` route trees, and this class adds no path
 * check of its own: the filter mapping is defined on the container's decoded, normalized
 * request path, so the guard runs for every spelling of an API route the
 * container and
 * MVC recognize — including spellings like `/api/%76%31/lookups` whose raw
 * request URI a raw-string prefix test would have skipped, leaving Host,
 * Origin, and the body cap unapplied. A second path test here could only ever
 * disagree with the mapping; it did so, and the disagreement was the bug.
 *
 * Three decisions, all before anything decodes:
 *
 * - Authority (§2: "Require the service's own loopback Host and port"): the
 *   request must name a loopback *literal* — an address in `127.0.0.0/8`,
 *   `::1`, or `localhost` — and the port must be the one the request arrived
 *   on (`HttpServletRequest.localPort`), not a configured base URL. A host
 *   *name* is never resolved: a name that happens to point at loopback today
 *   is the DNS-rebinding shape this check exists to refuse. The authority is
 *   read from `Host` when present — a second `Host` header is refused,
 *   identical included, because a request that states its authority twice
 *   does not say which service it meant — and otherwise from the container's
 *   own `serverName`/`serverPort`, held to the same rules.
 * - Origin (§2: "Accept requests without an Origin from native clients and the
 *   proxy. Otherwise require the service's own origin"): absent is allowed —
 *   that is the macOS app and the browser proxy, which forwards the lookup
 *   route with the browser's Origin left off. Present must name this service's
 *   own origin (scheme, host, port, compared as origins are compared, default
 *   ports folded out). `Origin: null`, any other origin, and two different
 *   values are refused; one value sent twice is one claim the comparison can
 *   answer, so it is allowed.
 * - Body cap (§4: "cap request bodies at 32 KiB before decoding"): every request
 *   this guard sees is capped, whatever its method, because a method is not a
 *   promise about the bytes a client sends — a `GET` that declares 4 MiB costs
 *   this service the same 4 MiB of attention as a `POST` that does. At most
 *   [API_MAX_BODY_BYTES] `+ 1` bytes are read and a longer body is refused. The
 *   read — not the `Content-Length` header, which is the client's claim — is the
 *   verdict for a chunked request (no length declared) and for a lie about the
 *   length; a declared length above the cap short-circuits without reading, and
 *   at most one byte past the cap is ever buffered. A request that turns out to
 *   carry no body goes downstream as it came: there is nothing buffered to hand
 *   it back, and no reason for a wrapper to disagree with the container about a
 *   body that is not there.
 *
 * The authority and origin refusals answer §4's `forbidden_origin` envelope:
 * §4 gives exactly one access code, and a Host that is not this service's own
 * loopback address says the same thing about the same permission as an Origin
 * that is not its own origin. The cap answers `payload_too_large`. A refused
 * request stops here: nothing is decoded, no controller runs, and no lookup
 * or stream starts.
 */
class ApiRequestGuard : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val authority = authorityOf(request)
        if (authority == null || !isLoopbackLiteral(authority.host) || authority.port != servedPort(request)) {
            writeEnvelope(response, apiErrorEnvelope(ApiErrorCode.FORBIDDEN_ORIGIN, AUTHORITY_MESSAGE))
            return
        }

        if (!originAllowed(request, authority)) {
            writeEnvelope(response, apiErrorEnvelope(ApiErrorCode.FORBIDDEN_ORIGIN, ORIGIN_MESSAGE))
            return
        }

        // A declared length above the cap is decisive without reading; the read
        // is the verdict whenever the header is absent, unknown, or smaller
        // than what the request actually carries.
        if (request.contentLengthLong > API_MAX_BODY_BYTES) {
            writeEnvelope(response, apiErrorEnvelope(ApiErrorCode.PAYLOAD_TOO_LARGE, BODY_MESSAGE))
            return
        }

        val body = readCapped(request)
        if (body == null) {
            writeEnvelope(response, apiErrorEnvelope(ApiErrorCode.PAYLOAD_TOO_LARGE, BODY_MESSAGE))
            return
        }
        // A request that carried no body needs no replacement: what it has to
        // hand downstream is its own empty stream, and a wrapper over it could
        // only disagree with the container about a body that is not there.
        if (body.isEmpty()) {
            chain.doFilter(request, response)
            return
        }
        chain.doFilter(BufferedBodyRequest(request, body), response)
    }

    /**
     * §4's cap applied to the bytes the request actually carries: read at most
     * [API_MAX_BODY_BYTES] `+ 1` bytes and report `null` when the body is
     * longer. The extra byte is what tells "exactly at the cap", which §4
     * allows, apart from "above it", without reading an oversized body to its
     * end.
     */
    private fun readCapped(request: HttpServletRequest): ByteArray? {
        val buffer = ByteArray(API_MAX_BODY_BYTES + 1)
        val stream = request.inputStream
        var total = 0
        while (total < buffer.size) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        if (total > API_MAX_BODY_BYTES) return null
        return if (total == buffer.size) buffer else buffer.copyOf(total)
    }

    private companion object {
        const val AUTHORITY_MESSAGE =
            "this service accepts only requests to its own loopback address and port"
        const val ORIGIN_MESSAGE =
            "this service accepts requests with no Origin header, or with its own origin"
        const val BODY_MESSAGE = "a request body is limited to $API_MAX_BODY_BYTES bytes before decoding"
    }
}

/**
 * §4's cap on request bodies, in bytes: [ApiRequestGuard] applies it to every
 * route under `/api/v1` and `/api/v2` before anything decodes it.
 */
internal const val API_MAX_BODY_BYTES: Int = 32 * 1024

/** The port a request to this service must name: the port it arrived on. */
private fun servedPort(request: HttpServletRequest): Int = request.localPort

/** Every value of one request header, in the order the client sent them. */
private fun headerValues(request: HttpServletRequest, name: String): List<String> {
    val values = ArrayList<String>(1)
    val enumerated = request.getHeaders(name)
    while (enumerated.hasMoreElements()) {
        values += enumerated.nextElement()
    }
    return values
}

// --- authority and origin -----------------------------------------------------

/**
 * The authority a request claims: its host, lowercased with any IPv6 brackets
 * removed, and its port with the scheme's default port already resolved.
 */
private class Authority(val host: String, val port: Int)

/** An origin reduced to the three parts an origin is compared on. */
private class Origin(val scheme: String, val host: String, val port: Int)

/**
 * The authority of a request: the `Host` header when present, and otherwise
 * the container's own view of it. A request that claims the authority twice is
 * unreadable, and so is one whose port is not a port or whose address is not
 * an address — each is refused rather than guessed at.
 */
private fun authorityOf(request: HttpServletRequest): Authority? {
    val headers = headerValues(request, "Host")
    if (headers.size > 1) return null
    val defaultPort = defaultPort(request.isSecure)
    if (headers.isEmpty()) {
        val name = request.serverName ?: return null
        val port = if (request.serverPort > 0) request.serverPort else defaultPort
        return parseAuthority(name, port)
    }
    return parseAuthority(headers.single(), defaultPort)
}

/**
 * §2's origin rule for one request, given an authority already accepted as
 * this service's own: no `Origin` is the native client or the local proxy, and
 * a present one must name this service's own origin — built from the authority
 * just validated plus the transport the request arrived over, so a browser on
 * another port or scheme is refused by the same comparison that accepts the
 * same-origin page. The service's scheme is the transport the request arrived
 * over.
 */
private fun originAllowed(request: HttpServletRequest, authority: Authority): Boolean {
    val values = headerValues(request, "Origin")
    if (values.isEmpty()) return true
    // The same value written twice is one claim a proxy may have duplicated,
    // which the comparison below can answer; two different values are two
    // claims no comparison can honor, so the ambiguous request is refused.
    if (values.distinct().size > 1) return false
    val origin = parseOrigin(values.first()) ?: return false
    val serviceScheme = if (request.isSecure) "https" else "http"
    return origin.scheme == serviceScheme && origin.host == authority.host && origin.port == authority.port
}

/**
 * Parses one origin — `scheme://host`, `scheme://host:port`, or
 * `scheme://[v6]:port` — into the parts a comparison uses, resolving the
 * scheme's default port so `http://127.0.0.1` and `http://127.0.0.1:80` are
 * one origin. Anything else, `null` included, a path riding along, or a
 * non-HTTP scheme, is not an origin this service accepts.
 */
private fun parseOrigin(value: String): Origin? {
    val separator = value.indexOf("://")
    if (separator <= 0) return null
    val scheme = value.substring(0, separator).lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = value.substring(separator + 3)
    // An origin is a scheme and an authority and nothing else.
    if (authority.any { it == '/' || it == '?' || it == '#' }) return null
    return parseAuthority(authority, defaultPort(scheme))?.let { Origin(scheme, it.host, it.port) }
}

/**
 * Splits an authority into host and port: a bracketed IPv6 literal, an optional
 * port after the last colon outside those brackets, and [defaultPort] when no
 * port is written (`host:` with an empty port is the bare host).
 */
private fun parseAuthority(value: String, defaultPort: Int): Authority? {
    val trimmed = value.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null

    val hostPart: String
    val portPart: String?
    if (trimmed.startsWith("[")) {
        val close = trimmed.indexOf(']')
        if (close < 0) return null
        hostPart = trimmed.substring(0, close + 1)
        val tail = trimmed.substring(close + 1)
        portPart = when {
            tail.isEmpty() -> null
            tail.startsWith(":") -> tail.substring(1)
            else -> return null
        }
    } else {
        val colon = trimmed.lastIndexOf(':')
        if (colon < 0) {
            hostPart = trimmed
            portPart = null
        } else {
            hostPart = trimmed.substring(0, colon)
            portPart = trimmed.substring(colon + 1)
        }
    }

    val host = hostPart.lowercase().removePrefix("[").removeSuffix("]")
    if (host.isEmpty()) return null
    if (portPart == null || portPart.isEmpty()) return Authority(host, defaultPort)
    if (!portPart.all { it.isDigit() }) return null
    val port = portPart.toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    return Authority(host, port)
}

private fun defaultPort(secure: Boolean): Int = if (secure) HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT

private fun defaultPort(scheme: String): Int = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT

private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443

/**
 * True only for a *literal* loopback address or the name `localhost`. A host
 * name is never resolved: resolving one would let a domain that currently
 * points at 127.0.0.1 claim the loopback, which is the shape this check exists
 * to refuse. The IPv4-mapped IPv6 form is not loopback here: this service binds
 * the IPv4 loopback, so that form is not a route to it.
 */
private fun isLoopbackLiteral(host: String): Boolean =
    host == "localhost" || isLoopbackIpv4(host) || isLoopbackIpv6(host)

private fun isLoopbackIpv4(host: String): Boolean {
    val groups = host.split('.')
    if (groups.size != 4) return false
    val first = ipv4Group(groups[0]) ?: return false
    for (group in groups.drop(1)) {
        if (ipv4Group(group) == null) return false
    }
    return first == 127
}

/** One IPv4 octet: digits only, no leading zeros (their radix is ambiguous), 0–255. */
private fun ipv4Group(group: String): Int? {
    if (group.isEmpty() || !group.all { it.isDigit() }) return null
    if (group.length > 1 && group[0] == '0') return null
    val value = group.toIntOrNull() ?: return null
    return value.takeIf { it in 0..255 }
}

/** `::1` in any spelling: seven zero groups and a final group of 1. */
private fun isLoopbackIpv6(host: String): Boolean {
    val groups = ipv6Groups(host) ?: return false
    return groups.size == 8 && groups[7] == 1 && groups.take(7).all { it == 0 }
}

/** Expands an IPv6 literal to its eight 16-bit groups, or `null` when it is not one. */
private fun ipv6Groups(literal: String): IntArray? {
    if (literal.isEmpty() || literal.contains('%')) return null
    if (!literal.all { it == ':' || it == '.' || it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
    val sections = literal.split("::")
    // More than one `::` is more than one elision, and there is no way to tell
    // how many groups each stood for.
    if (sections.size > 2) return null
    val head = sections[0].splitIpv6Groups() ?: return null
    if (sections.size == 1) {
        return if (head.size == 8) head else null
    }
    val tail = sections[1].splitIpv6Groups() ?: return null
    val written = head.size + tail.size
    if (written > 8) return null
    return head + IntArray(8 - written) + tail
}

/** The groups on one side of an optional `::`, or `null` if any group is not one. */
private fun String.splitIpv6Groups(): IntArray? {
    if (isEmpty()) return IntArray(0)
    val groups = split(":")
    val values = IntArray(groups.size)
    for ((index, group) in groups.withIndex()) {
        // An empty group here is a stray colon: `::` was already split out.
        if (group.isEmpty() || group.length > 4) return null
        if (!group.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
        val value = group.toIntOrNull(16) ?: return null
        if (value !in 0..0xffff) return null
        values[index] = value
    }
    return values
}

// --- the capped body and the envelope ----------------------------------------

/**
 * The request handed downstream with its capped body buffered. Only the members
 * that describe the body are replaced: the bytes are already in memory, so the
 * stream is a reader over them, and `Content-Length` reports the length the
 * server measured. Everything else delegates to the request underneath, whose
 * input stream this guard already drained — which is what keeps the container
 * from trying to read the body a second time.
 */
private class BufferedBodyRequest(request: HttpServletRequest, private val body: ByteArray) : HttpServletRequestWrapper(request) {

    override fun getInputStream(): ServletInputStream = ByteArrayInputStream(body).asServletInputStream()

    override fun getReader(): BufferedReader = BufferedReader(InputStreamReader(getInputStream(), Charsets.UTF_8))

    override fun getContentLength(): Int = body.size

    override fun getContentLengthLong(): Long = body.size.toLong()
}

/**
 * A byte source presented as the servlet's request body stream. The bytes are
 * already in memory, so the async-read contract is trivially satisfied: the
 * stream is ready exactly while it has bytes, and a listener is told at once
 * that data is available because there never is a later arrival to wait for.
 */
private fun ByteArrayInputStream.asServletInputStream(): ServletInputStream =
    object : ServletInputStream() {
        private val source = this@asServletInputStream

        override fun read(): Int = source.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len)

        override fun available(): Int = source.available()

        override fun skip(n: Long): Long = source.skip(n)

        override fun close(): Unit = source.close()

        override fun isFinished(): Boolean = source.available() == 0

        override fun isReady(): Boolean = source.available() > 0

        override fun setReadListener(listener: ReadListener) {
            listener.onDataAvailable()
        }
    }

/**
 * Answers the request with a §4 envelope built by [apiErrorEnvelope] — the same
 * builder the controllers' advice uses, so a guard refusal and a controller
 * refusal carry the same shape, the code's own status, and the same fixed,
 * user-safe message. The body is written as UTF-8 bytes with its length stated
 * rather than through the response writer, whose charset the container picks.
 */
internal fun writeEnvelope(response: HttpServletResponse, envelope: ResponseEntity<String>) {
    response.status = envelope.statusCode.value()
    envelope.headers.forEach { name, values ->
        values.forEach { value -> response.setHeader(name, value) }
    }
    val body = envelope.body ?: return
    val bytes = body.toByteArray(Charsets.UTF_8)
    response.setContentLength(bytes.size)
    response.outputStream.write(bytes)
    response.outputStream.flush()
}
