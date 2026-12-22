package dev.phrasematch.android.configuration

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Strict endpoint parsing for the Android client (GH-58/2, GH-126).
//
// The policy mirrors the Apple clients' `.mobile` endpoint policy, minus the
// device/simulator split that the Android settings work owns: https is
// accepted for any syntactically valid host, and plain http only against
// local-only hosts — the loopback hosts, RFC 1918 IPv4 literals, and
// syntactically valid `.local` (mDNS) names. Everything here is pure syntax:
// no DNS lookup ever runs, so validation behaves identically on a device, an
// emulator, and in JVM unit tests with no network at all.

/** Why [BackendEndpoint.parse] refused an endpoint. Every reason fires during
 *  parsing — before any networking happens. */
enum class EndpointRejection {
    /** The string is not an absolute `scheme://host…` URL, or its scheme
     *  token is not syntactically a scheme. */
    NOT_ABSOLUTE_URL,

    /** The scheme is not `http` or `https`. */
    SCHEME_NOT_ALLOWED,

    /** The authority carried `user[:password]@` credentials. */
    CREDENTIALS_NOT_ALLOWED,

    /** The URL carried a `?query` — endpoint paths must not land inside an
     *  inherited query. */
    QUERY_NOT_ALLOWED,

    /** The URL carried a `#fragment`. */
    FRAGMENT_NOT_ALLOWED,

    /** The host is not a syntactically valid IPv4 literal, bracketed IPv6
     *  literal, or registered DNS name. */
    INVALID_HOST,

    /** The port token is empty, non-numeric, fractional, or outside
     *  1…65535. */
    INVALID_PORT,

    /** Plain http against a host that is not loopback, RFC 1918, or
     *  `.local`. */
    HOST_NOT_LOCAL_FOR_HTTP,

    /** The path carries a control character, or anything else OkHttp would
     *  rewrite (a dot segment, an unescaped space). */
    INVALID_PATH,
}

/** The typed rejection of [BackendEndpoint.parse]: the reason plus the raw
 *  string that was refused. */
class InvalidEndpointException(
    val rejection: EndpointRejection,
    val raw: String,
) : IllegalArgumentException(
    "endpoint ${if (raw.length <= 60) "\"$raw\"" else "\"${raw.take(60)}…\""} was rejected: $rejection"
)

/** A validated, normalized backend endpoint: the base URL requests are built
 *  from, and the canonical key that identifies this backend.
 *
 *  [backendKey] is the normalized endpoint's canonical string — lower-cased
 *  scheme and host, the scheme's default port dropped, trailing path slashes
 *  removed — so that `https://PILOT.example.org:443/pm/`,
 *  `https://pilot.example.org:443/pm`, and `https://pilot.example.org/pm`
 *  are one backend with one key, while `…/pilot-a` and `…/pilot-b` are two.
 *  A non-root path prefix keeps its case and percent-escapes verbatim, and
 *  every request path is appended to it: for
 *  `https://pilot.example.org/pm` the history route is
 *  `https://pilot.example.org/pm/api/v1/history`.
 *
 *  Parse, validate, and normalize in one pass with [parse]; the checks run in
 *  the order of [EndpointRejection]: syntax first, then the http locality
 *  policy, then normalization. */
data class BackendEndpoint(val baseUrl: HttpUrl, val backendKey: String) {

    companion object {

        /** Parses, validates, and normalizes a raw endpoint string. Throws
         *  [InvalidEndpointException] for every refusal; never touches the
         *  network. */
        fun parse(raw: String): BackendEndpoint {
            // --- scheme ---------------------------------------------------
            val separator = raw.indexOf("://")
            if (separator < 0) throw InvalidEndpointException(EndpointRejection.NOT_ABSOLUTE_URL, raw)
            val schemeText = raw.substring(0, separator)
            if (!isSchemeSyntax(schemeText)) {
                throw InvalidEndpointException(EndpointRejection.NOT_ABSOLUTE_URL, raw)
            }
            val scheme = schemeText.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw InvalidEndpointException(EndpointRejection.SCHEME_NOT_ALLOWED, raw)
            }
            val rest = raw.substring(separator + "://".length)

            // --- query / fragment / credentials ----------------------------
            // The authority ends at the first "/", "?", or "#". A literal "?"
            // or "#" anywhere after it is a query or fragment — an escaped
            // %3F/%23 in the path does not contain the literal character, so
            // escaping is preserved rather than confused for a delimiter. The
            // scan runs over UTF-8 bytes: the delimiters are ASCII and UTF-8
            // continuation bytes are all >= 0x80, so a byte scan is exact
            // even for a delimiter immediately followed by a combining mark.
            val bytes = rest.toByteArray(Charsets.UTF_8)
            var authorityEnd = bytes.size
            for (index in bytes.indices) {
                val byte = bytes[index]
                if (byte == 0x2F.toByte() || byte == 0x3F.toByte() || byte == 0x23.toByte()) {
                    authorityEnd = index
                    break
                }
            }
            val authorityBytes = bytes.copyOfRange(0, authorityEnd)
            val pathBytes = bytes.copyOfRange(authorityEnd, bytes.size)
            val authority = authorityBytes.toString(Charsets.UTF_8)
            val path = pathBytes.toString(Charsets.UTF_8)

            if (pathBytes.any { it == 0x3F.toByte() }) {
                throw InvalidEndpointException(EndpointRejection.QUERY_NOT_ALLOWED, raw)
            }
            if (pathBytes.any { it == 0x23.toByte() }) {
                throw InvalidEndpointException(EndpointRejection.FRAGMENT_NOT_ALLOWED, raw)
            }
            if (authorityBytes.any { it == 0x40.toByte() }) {
                throw InvalidEndpointException(EndpointRejection.CREDENTIALS_NOT_ALLOWED, raw)
            }
            // OkHttp silently drops or re-encodes control characters in a
            // path; refuse them here so the key and the URL cannot drift.
            if (pathBytes.any { it < 0x20 || it == 0x7F.toByte() }) {
                throw InvalidEndpointException(EndpointRejection.INVALID_PATH, raw)
            }

            // --- host and port ---------------------------------------------
            var host: String // lower-cased; IPv6 without its brackets
            var portText: String?
            var ipv6: InetAddress?
            if (authority.startsWith("[")) {
                // Bracketed IPv6: "[interior]" optionally followed by ":port".
                val close = authority.indexOf(']')
                if (close < 0) throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                val interior = authority.substring(1, close)
                val tail = authority.substring(close + 1)
                if (tail.isNotEmpty() && tail[0] != ':') {
                    throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                }
                ipv6 = parseIpv6Literal(interior)
                    ?: throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                host = interior.lowercase()
                portText = if (tail.startsWith(":")) tail.substring(1) else null
            } else {
                val lastColon = authority.lastIndexOf(':')
                host = if (lastColon >= 0) {
                    authority.substring(0, lastColon).lowercase()
                } else {
                    authority.lowercase()
                }
                portText = if (lastColon >= 0) authority.substring(lastColon + 1) else null
                if (host.isEmpty()) {
                    throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                }
                // An un-bracketed host may not carry further colons: IPv6 is
                // only expressible in bracket form in a URL authority, so a
                // second colon means the port token is malformed (`::1:8080`).
                if (host.contains(':')) {
                    throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                }
                ipv6 = null
            }

            if (ipv6 == null) classifyHost(host, raw)

            // A present port token must be valid; an absent one (no colon at
            // all) stays null. A colon with nothing after it — "http://host:"
            // — is an empty token and fails validation.
            val port = portText?.let { validatedPort(it, raw) }

            // --- policy -------------------------------------------------------
            // Ignore a validated DNS root dot for policy comparisons and
            // retain it in the normalized key.
            val policyHost = if (host.endsWith(".")) host.dropLast(1) else host
            if (scheme == "http" && !isLocalOnly(policyHost, ipv6)) {
                throw InvalidEndpointException(EndpointRejection.HOST_NOT_LOCAL_FOR_HTTP, raw)
            }

            // --- normalization ------------------------------------------------
            // The scheme and host are lower-cased, the scheme's default port
            // is dropped, a single trailing DNS root dot on the host is
            // preserved verbatim, and trailing path slashes are removed. A
            // non-root path keeps its case and percent-escaping verbatim.
            val defaultPort = if (scheme == "https") 443 else 80
            val portSuffix = if (port != null && port != defaultPort) ":$port" else ""
            val normalizedPath = path.trimEnd('/')
            val normalized = "$scheme://${bracketed(host)}$portSuffix$normalizedPath"
            val baseUrl = normalized.toHttpUrlOrNull()
                // Every component was validated above; only a path character
                // OkHttp still dislikes could land here.
                ?: throw InvalidEndpointException(EndpointRejection.INVALID_PATH, raw)
            // The key must name the URL that is actually requested.
            if (baseUrl.encodedPath != normalizedPath.ifEmpty { "/" }) {
                throw InvalidEndpointException(EndpointRejection.INVALID_PATH, raw)
            }
            // One IPv6 address has many spellings; OkHttp's is the canonical one.
            val keyHost = if (ipv6 != null) baseUrl.host else host
            val backendKey = "$scheme://${bracketed(keyHost)}$portSuffix$normalizedPath"
            return BackendEndpoint(baseUrl, backendKey)
        }

        /** An IPv6 host in its URL authority form; any other host unchanged. */
        private fun bracketed(host: String): String =
            if (':' in host) "[$host]" else host

        /** A scheme token: an ASCII letter, then letters, digits, `+`, or
         *  `-` (RFC 3986 `scheme`, without the case rule). */
        private fun isSchemeSyntax(text: String): Boolean {
            if (text.isEmpty()) return false
            if (!text[0].isAsciiLetter()) return false
            return text.all {
                it.isAsciiLetter() || it.isAsciiDigit() || it == '+' || it == '-'
            }
        }

        /** A port token must be pure ASCII digits in 1…65535: a fraction
         *  (`:443.5`), an overflow past `Int` (`:99999999999999999999`), a
         *  negative, or an empty slot is refused before any conversion. */
        private fun validatedPort(text: String, raw: String): Int {
            val value = text.toIntOrNull()
            val valid = text.isNotEmpty() &&
                text.all { it.isAsciiDigit() } &&
                value != null &&
                value in 1..65535
            if (!valid) throw InvalidEndpointException(EndpointRejection.INVALID_PORT, raw)
            return value
        }

        /** Classify a host purely syntactically: an IPv4 literal (strict
         *  dotted-quad) or a registered DNS name (1–63 characters of ASCII
         *  letters, digits, and interior hyphens per label; total ≤ 253; at
         *  most one trailing root dot). An all-numeric dotted form that is
         *  *not* a valid IPv4 literal (`999.1.1.1`, `1.2.3`) is refused
         *  rather than reinterpreted as a name: dotted numbers read as
         *  addresses. */
        private fun classifyHost(host: String, raw: String) {
            if (host.all { it.isAsciiDigit() || it == '.' }) {
                if (ipv4Octets(host) == null) {
                    throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                }
                return
            }
            val dnsHost = if (host.endsWith(".")) host.dropLast(1) else host
            if (dnsHost.isEmpty() || dnsHost.length > 253) {
                throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
            }
            for (label in dnsHost.split('.')) {
                val labelValid = label.length in 1..63 &&
                    !label.startsWith("-") &&
                    !label.endsWith("-") &&
                    label.all {
                        it.isAsciiLetter() || it.isAsciiDigit() || it == '-'
                    }
                if (!labelValid) {
                    throw InvalidEndpointException(EndpointRejection.INVALID_HOST, raw)
                }
            }
        }

        /** The four octets of a strict dotted-quad IPv4 literal, or null for
         *  anything else: exactly four 1–3 digit ASCII octets in 0…255. */
        private fun ipv4Octets(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for ((index, part) in parts.withIndex()) {
                if (part.isEmpty() || part.length > 3 || !part.all { it.isAsciiDigit() }) {
                    return null
                }
                val value = part.toInt()
                if (value > 255) return null
                octets[index] = value
            }
            return octets
        }

        /** The address of a bracketed IPv6 literal, or null when the interior
         *  is not one. The character-set guard (hex digits, `:`, `.`, `%`,
         *  and at least one colon) keeps [InetAddress.getByName] on its
         *  literal-parsing path, so no DNS lookup can run for any input —
         *  `[::1]`, `[0:0:0:0:0:0::1]`, and `[0000:0:0:0:0:0:0:0001]` all
         *  parse to the same address. */
        private fun parseIpv6Literal(interior: String): InetAddress? {
            if (interior.isEmpty() || interior.indexOf(':') < 0) return null
            if (!interior.all {
                    it.isAsciiDigit() ||
                        it.lowercaseChar() in 'a'..'f' ||
                        it == ':' || it == '.' || it == '%'
                }
            ) {
                return null
            }
            return try {
                InetAddress.getByName(interior)
            } catch (failure: UnknownHostException) {
                null
            } catch (failure: IllegalArgumentException) {
                null
            }
        }

        private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

        private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

        /** The hosts plain http may target: the loopback set (`localhost`,
         *  `127.0.0.1`, `::1` in any textual spelling — compared on parsed
         *  values), RFC 1918 IPv4 literals (`10/8`, `172.16/12`,
         *  `192.168/16`), and `.local` names. The bare `.local` and `a..local`
         *  already fail the hostname label rules, so the suffix check alone
         *  is enough. */
        private fun isLocalOnly(policyHost: String, ipv6: InetAddress?): Boolean {
            if (ipv6 != null) return isIpv6Loopback(ipv6)
            if (policyHost == "localhost") return true
            val octets = ipv4Octets(policyHost)
            if (octets != null) {
                return (octets[0] == 127 && octets[1] == 0 && octets[2] == 0 && octets[3] == 1) ||
                    isRfc1918(octets)
            }
            return policyHost.endsWith(".local")
        }

        /** RFC 1918 private IPv4 space: `10/8`, `172.16/12`, `192.168/16`. */
        private fun isRfc1918(octets: IntArray): Boolean {
            if (octets[0] == 10) return true
            if (octets[0] == 172 && octets[1] in 16..31) return true
            if (octets[0] == 192 && octets[1] == 168) return true
            return false
        }

        /** True when the parsed address is the `::1` loopback: the first
         *  fifteen bytes zero, the last one. */
        private fun isIpv6Loopback(address: InetAddress): Boolean {
            val bytes = address.address
            if (bytes.size != 16 || bytes[15] != 1.toByte()) return false
            return bytes.sliceArray(0 until 15).all { it == 0.toByte() }
        }
    }
}