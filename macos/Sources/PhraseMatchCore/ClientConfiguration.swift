import Foundation
#if canImport(Darwin)
import Darwin
#endif

/// Where a PhraseMatch client is allowed to point (ticket #120 / GH-57).
///
/// The policy is applied to the *parsed* endpoint: the scheme is normalised
/// to lower case and the host classified syntactically — no DNS lookup ever
/// runs here, so validation behaves identically on a device, the simulator,
/// and in unit tests with no network at all.
public enum EndpointPolicy: Sendable {
    /// Only the loopback backend the macOS PoC talks to: the host must be
    /// `localhost`, `127.0.0.1`, or `::1`. Both `http` and `https` are
    /// accepted (the PoC serves plain HTTP on loopback).
    case loopbackOnly

    /// An Apple client talking to a deployed backend.
    ///
    /// - On a **device**, the endpoint must be `https` (App Transport
    ///   Security); any valid host is allowed.
    /// - On the **simulator**, `https` works as on the device, and plain
    ///   `http` is accepted only against local-only hosts: the loopback
    ///   hosts above, RFC 1918 IPv4 literals (`10/8`, `172.16/12`,
    ///   `192.168/16` — the Mac's LAN address a development build reaches
    ///   over the network), and syntactically valid `.local` hostnames
    ///   (mDNS). Public `http` hosts are refused.
    case mobile
}

/// Typed rejection reasons of `ClientConfiguration`. Every case fires
/// during initialisation — before any networking happens — so a caller can
/// surface the exact reason a base URL was refused.
public enum ClientConfigurationError: Error, Equatable, Sendable {
    /// The string is not an absolute `scheme://host…` URL.
    case invalidBaseURL(String)
    /// The scheme is not `http`/`https`, or `http` is refused by the
    /// policy (plain HTTP on a mobile *device*).
    case schemeNotAllowed(String)
    /// The host is not a syntactically valid IPv4 literal, IPv6 literal,
    /// or registered name.
    case invalidHost(String)
    /// The port is coloned-but-empty, non-numeric, fractional, or outside
    /// 1...65535 (a fractional or overflowing port never reaches `Int`).
    case invalidPort(String)
    /// The authority carried `user[:password]@` credentials.
    case credentialsNotAllowed
    /// The URL carried a `?query` (endpoint paths must not land inside an
    /// inherited query).
    case queryNotAllowed
    /// The URL carried a `#fragment`.
    case fragmentNotAllowed
    /// The host is syntactically valid but not allowed by the policy
    /// (a non-loopback host under `.loopbackOnly`, or an `http` host that
    /// is neither loopback, RFC 1918, nor `.local` on the simulator).
    case hostNotAllowedByPolicy(String)
    /// A deadline is NaN, infinite, zero, or negative.
    case invalidDeadline(field: String, value: TimeInterval)
}

/// A validated, normalised endpoint plus the client's two deadlines.
///
/// Construction is pure parsing: no session is created and no DNS lookup
/// runs, so validation behaves identically on device, simulator, and in
/// tests (ticket #120, AC4). The normalisation rules:
///
/// - the scheme and host are lower-cased;
/// - the default port of the scheme (443 for `https`, 80 for `http`) is
///   dropped;
/// - a single trailing DNS root dot on the host is preserved verbatim —
///   it is ignored by validation and the policy checks, so a fully
///   qualified `MacStudio.local.` validates as `macstudio.local`;
/// - trailing path slashes are removed (the client appends contract paths
///   through `URLComponents`);
/// - a non-root path keeps its case and percent-escaping verbatim — it is
///   carried as the raw substring, never re-encoded.
public struct ClientConfiguration: Sendable {
    /// The normalised backend base URL.
    public let baseURL: URL

    /// Deadline for the lookup stream, seconds. Finite and positive.
    public let lookupDeadline: TimeInterval

    /// Deadline for a single JSON request, seconds. Finite and positive.
    public let requestDeadline: TimeInterval

    /// Whether this process is an iOS-simulator build. The public
    /// initialiser reads it; tests inject the flag through the internal
    /// initialiser so both halves of the `.mobile` policy are exercised on
    /// any host.
    static var isRunningOnSimulator: Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    /// Validate and normalise an endpoint (ticket #120).
    ///
    /// - Parameters:
    ///   - baseURLString: the raw base URL. Must be absolute
    ///     `http(s)://…`, free of credentials, query and fragment.
    ///   - policy: which hosts and schemes the endpoint may use.
    ///   - lookupDeadline: the lookup stream deadline; finite and > 0.
    ///   - requestDeadline: the per-request deadline; finite and > 0.
    /// - Throws: `ClientConfigurationError` — every rejection happens here,
    ///   before any networking.
    public init(baseURLString: String,
                policy: EndpointPolicy,
                lookupDeadline: TimeInterval,
                requestDeadline: TimeInterval) throws {
        try self.init(baseURLString: baseURLString,
                      policy: policy,
                      isSimulator: ClientConfiguration.isRunningOnSimulator,
                      lookupDeadline: lookupDeadline,
                      requestDeadline: requestDeadline)
    }

    /// Test-facing initialiser: the simulator flag is injected so the
    /// `.mobile` device/simulator split is testable on any host.
    init(baseURLString: String,
         policy: EndpointPolicy,
         isSimulator: Bool,
         lookupDeadline: TimeInterval,
         requestDeadline: TimeInterval) throws {
        let endpoint = try ClientConfiguration.parse(baseURLString,
                                                     policy: policy,
                                                     isSimulator: isSimulator)
        // The deadlines fail before networking too (AC3).
        try ClientConfiguration.validatedDeadline("lookupDeadline", lookupDeadline)
        try ClientConfiguration.validatedDeadline("requestDeadline", requestDeadline)
        self.baseURL = endpoint
        self.lookupDeadline = lookupDeadline
        self.requestDeadline = requestDeadline
    }

    // MARK: - Parsing

    /// Parse, validate, and normalise in one pass. The order of checks is
    /// the order of the typed errors below: syntax first (invalidBaseURL /
    /// schemeNotAllowed / invalidHost / invalidPort / credentials / query /
    /// fragment), then the policy (hostNotAllowedByPolicy / scheme
    /// rejection), then normalisation.
    private static func parse(_ raw: String,
                              policy: EndpointPolicy,
                              isSimulator: Bool) throws -> URL {
        // --- scheme -----------------------------------------------------
        guard let separator = raw.range(of: "://") else {
            throw ClientConfigurationError.invalidBaseURL(raw)
        }
        let schemeText = String(raw[..<separator.lowerBound])
        let rest = String(raw[separator.upperBound...])
        guard let first = schemeText.first, first.isASCII, first.isLetter,
              schemeText.allSatisfy({ $0.isASCII
                    && ($0.isLetter || $0.isNumber || $0 == "+" || $0 == "-") })
        else {
            throw ClientConfigurationError.invalidBaseURL(raw)
        }
        let scheme = schemeText.lowercased()
        guard scheme == "http" || scheme == "https" else {
            throw ClientConfigurationError.schemeNotAllowed(scheme)
        }

        // --- query / fragment / credentials -----------------------------
        // The authority ends at the first "/", "?", or "#". A literal "?"
        // or "#" anywhere after it is a query or fragment — an escaped
        // `%3F`/`%23` in the path does not contain the literal character,
        // so escaping is preserved rather than confused for a delimiter.
        //
        // The scan runs over UTF-8 bytes, not `Character`s: a literal "?"
        // immediately followed by a combining mark (U+0301) is *one*
        // Swift grapheme cluster, so a Character scan can miss it — yet
        // Foundation still treats the ASCII byte as a delimiter and
        // builds a URL with a query/fragment. The delimiters are ASCII,
        // so byte scanning is exact (UTF-8 continuation bytes are all
        // >= 0x80 and never equal 0x2F/0x23/0x3F/0x40).
        let restBytes = Array(rest.utf8)
        let authorityEnd = restBytes.firstIndex(where: {
            $0 == 0x2F /* / */ || $0 == 0x3F /* ? */ || $0 == 0x23 /* # */
        }) ?? restBytes.endIndex
        let authority = String(decoding: restBytes[..<authorityEnd], as: UTF8.self)
        let remainder = String(decoding: restBytes[authorityEnd...], as: UTF8.self)
        if remainder.utf8.contains(0x3F) { throw ClientConfigurationError.queryNotAllowed }
        if remainder.utf8.contains(0x23) { throw ClientConfigurationError.fragmentNotAllowed }
        if authority.utf8.contains(0x40) { throw ClientConfigurationError.credentialsNotAllowed }

        // --- host and port ------------------------------------------------
        var host: String        // lower-cased; IPv6 without its brackets
        var ipv6Bytes: [UInt8]? // parsed 16-byte IPv6 literal, if bracketed
        var portText: String?
        if authority.hasPrefix("[") {
            // Bracketed IPv6: "[interior]" optionally followed by ":port".
            guard let close = authority.firstIndex(of: "]") else {
                throw ClientConfigurationError.invalidHost(authority)
            }
            let interior = String(authority[authority.index(after: authority.startIndex)..<close])
            let tail = String(authority[authority.index(after: close)...])
            guard tail.isEmpty || tail.hasPrefix(":") else {
                throw ClientConfigurationError.invalidHost(authority)
            }
            guard let bytes = ClientConfiguration.classifyIPv6(interior) else {
                throw ClientConfigurationError.invalidHost(authority)
            }
            host = interior.lowercased()
            ipv6Bytes = bytes
            if tail.hasPrefix(":") {
                portText = String(tail.dropFirst())
            }
        } else {
            if let lastColon = authority.lastIndex(of: ":") {
                portText = String(authority[authority.index(after: lastColon)...])
                host = String(authority[..<lastColon]).lowercased()
            } else {
                host = authority.lowercased()
            }
            if host.isEmpty {
                throw ClientConfigurationError.invalidHost(authority)
            }
            // An un-bracketed host may not carry further colons: IPv6 is
            // only expressible in bracket form in a URL authority, so a
            // second colon means the port token is malformed (`::1:8080`).
            guard !host.contains(":") else {
                throw ClientConfigurationError.invalidHost(authority)
            }
        }
        // A single optional DNS root dot is stripped before classification
        // and the policy checks: "MacStudio.local." is the same name as
        // "macstudio.local", and Foundation accepts the absolute URL. The
        // normalised URL keeps the caller's spelling, dot included. Only
        // one dot is stripped, so a repeated final dot
        // ("macstudio.local..") still leaves an empty trailing label — as
        // do empty interior labels — and stays refused.
        let policyHost = host.hasSuffix(".") ? String(host.dropLast()) : host
        if ipv6Bytes == nil {
            guard !policyHost.isEmpty,
                  ClientConfiguration.classifyHost(policyHost) else {
                throw ClientConfigurationError.invalidHost(authority)
            }
        }
        // A present port token must be valid; an absent one (no colon at
        // all) stays nil. A colon with nothing after it — "http://host:"
        // — is an empty token and fails validation.
        let port: Int?
        if let portText {
            port = try ClientConfiguration.validatedPort(portText)
        } else {
            port = nil
        }

        // --- policy -------------------------------------------------------
        switch policy {
        case .loopbackOnly:
            guard ClientConfiguration.isLoopback(host: policyHost, ipv6: ipv6Bytes) else {
                throw ClientConfigurationError.hostNotAllowedByPolicy(host)
            }
        case .mobile:
            if scheme == "http" {
                // Plain HTTP on a device violates ATS outright, whatever
                // the host is (AC2: every HTTP endpoint is rejected).
                guard isSimulator else {
                    throw ClientConfigurationError.schemeNotAllowed(scheme)
                }
                // On the simulator, HTTP is a development-only exception
                // scoped to local-only hosts (loopback, RFC 1918, .local).
                guard ClientConfiguration.isLocalOnly(host: policyHost, ipv6: ipv6Bytes) else {
                    throw ClientConfigurationError.hostNotAllowedByPolicy(host)
                }
            }
        }

        // --- normalisation ------------------------------------------------
        var normalized = scheme + "://"
        normalized += ipv6Bytes != nil ? "[\(host)]" : host
        if let port, port != (scheme == "https" ? 443 : 80) {
            normalized += ":\(port)"
        }
        var path = remainder
        while path.hasSuffix("/") {
            path.removeLast()
        }
        normalized += path
        guard let url = URL(string: normalized) else {
            // Every component was validated above; this is defensive.
            throw ClientConfigurationError.invalidBaseURL(raw)
        }
        return url
    }

    /// A port token must be pure ASCII digits in 1...65535: a fraction
    /// (`:443.5`), an overflow past `Int` (`:99999999999999999999`), a
    /// negative, or an empty slot is refused before any conversion.
    private static func validatedPort(_ text: String) throws -> Int {
        guard !text.isEmpty,
              text.allSatisfy({ $0.isASCII && $0.isNumber }),
              let port = Int(text),
              (1...65535).contains(port)
        else {
            throw ClientConfigurationError.invalidPort(text)
        }
        return port
    }

    /// A deadline must be finite (NaN and both infinities fail `isFinite`)
    /// and positive.
    private static func validatedDeadline(_ field: String,
                                          _ value: TimeInterval) throws {
        guard value.isFinite, value > 0 else {
            throw ClientConfigurationError.invalidDeadline(field: field,
                                                           value: value)
        }
    }

    // MARK: - Host classification (pure syntax — no DNS)

    /// Classify a host purely syntactically:
    ///
    /// - an IPv4 literal (`inet_pton` accepts exactly dotted-quad form);
    /// - a registered name per the DNS label rules (1–63 characters of
    ///   letters, digits, and interior hyphens; total ≤ 253).
    ///
    /// An all-numeric dotted form that is *not* a valid IPv4 literal
    /// (`999.1.1.1`, `1.2.3`) is refused rather than reinterpreted as a
    /// name: dotted numbers read as addresses.
    ///
    /// The caller has already stripped one optional DNS root dot, so a
    /// trailing empty label here always means a genuinely empty label.
    private static func classifyHost(_ host: String) -> Bool {
        if ipv4Octets(of: host) != nil {
            return true
        }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        let allNumericLabels = labels.allSatisfy { label in
            !label.isEmpty && label.allSatisfy({ $0.isASCII && $0.isNumber })
        }
        if allNumericLabels {
            return false // looks like an IPv4 literal that isn't one
        }
        return isValidHostname(host)
    }

    private static func isValidHostname(_ host: String) -> Bool {
        guard !host.isEmpty, host.utf8.count <= 253 else { return false }
        for label in host.split(separator: ".", omittingEmptySubsequences: false) {
            guard (1...63).contains(label.count),
                  !label.hasPrefix("-"),
                  !label.hasSuffix("-"),
                  label.allSatisfy({ $0.isASCII
                        && ($0.isLetter || $0.isNumber || $0 == "-") })
            else { return false }
        }
        return true
    }

    /// The 16 bytes of a bracketed IPv6 literal, or nil when
    /// `inet_pton` refuses the interior. Callers classify the *bytes*,
    /// never the source spelling: `[::1]`, `[0:0:0:0:0:0::1]`, and
    /// `[0000:0:0:0:0:0:0:0001]` all parse to the same address.
    private static func classifyIPv6(_ interior: String) -> [UInt8]? {
        guard !interior.isEmpty else { return nil }
        var buffer = [UInt8](repeating: 0, count: 16)
        return interior.withCString({ inet_pton(AF_INET6, $0, &buffer) }) == 1
            ? buffer
            : nil
    }

    /// The four octets of an IPv4 literal, or nil for anything else
    /// (including hostnames): the octets exactly when `inet_pton`
    /// accepts the input. That includes leading-zero forms such as
    /// `01.2.3.4` on Darwin; out-of-range octets (`999.1.1.1`) are
    /// refused by `inet_pton` and never reach a host as a literal.
    private static func ipv4Octets(of host: String) -> [UInt8]? {
        var octets = [UInt8](repeating: 0, count: 4)
        let ok = host.withCString { inet_pton(AF_INET, $0, &octets) }
        return ok == 1 ? octets : nil
    }

    // MARK: - Policy predicates

    /// The loopback hosts the `.loopbackOnly` policy (and the simulator's
    /// HTTP exception) accept: `localhost`, `127.0.0.1`, `::1` — the last
    /// in *any* valid textual spelling, compared on its parsed bytes.
    private static func isLoopback(host: String, ipv6: [UInt8]?) -> Bool {
        if let bytes = ipv6 {
            return isIPv6Loopback(bytes)
        }
        if host == "localhost" {
            return true
        }
        return ipv4Octets(of: host) == [127, 0, 0, 1]
    }

    /// True when the parsed 16 bytes are the `::1` loopback address:
    /// the first fifteen bytes zero, the last one.
    private static func isIPv6Loopback(_ bytes: [UInt8]) -> Bool {
        guard bytes.count == 16, bytes[15] == 1 else { return false }
        return bytes[0..<15].allSatisfy { $0 == 0 }
    }

    /// Simulator HTTP hosts: the loopback set, RFC 1918 IPv4 literals, and
    /// syntactically valid `.local` (mDNS) names.
    private static func isLocalOnly(host: String, ipv6: [UInt8]?) -> Bool {
        if isLoopback(host: host, ipv6: ipv6) {
            return true
        }
        if ipv6 == nil {
            if let octets = ipv4Octets(of: host), isRFC1918(octets) {
                return true
            }
            // ".local" with at least one label before it: the bare
            // ".local" (and "a..local") already fails the hostname label
            // rules, so the suffix check alone is enough.
            if host.hasSuffix(".local") {
                return true
            }
        }
        return false
    }

    /// RFC 1918 private IPv4 space: `10/8`, `172.16/12`, `192.168/16`.
    private static func isRFC1918(_ octets: [UInt8]) -> Bool {
        guard octets.count == 4 else { return false }
        if octets[0] == 10 { return true }
        if octets[0] == 172, (16...31).contains(Int(octets[1])) { return true }
        if octets[0] == 192, octets[1] == 168 { return true }
        return false
    }
}