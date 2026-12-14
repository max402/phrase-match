import Foundation
// `@testable` for the internal simulator-flag initialiser: the device and
// simulator halves of the `.mobile` policy must both be exercised on the
// macOS test host, which is never a simulator itself.
@testable import PhraseMatchCore
import Testing

// Every test in this suite is pure parsing: no URLSession is created and
// no DNS lookup runs (ticket #120, AC4), so the policy behaviour is
// identical with the network unplugged. The host classifier uses only
// `inet_pton` (numeric syntax) and label rules.

/// What one table-driven case expects from `ClientConfiguration`.
private enum Expectation {
    /// The configuration is accepted; the string is the expected
    /// `baseURL.absoluteString` after normalisation.
    case accepts(String)
    /// The configuration is refused with exactly this typed error.
    case rejects(ClientConfigurationError)
}

/// One table-driven case: an input, the policy and simulator flag it is
/// evaluated under, and the expectation.
private struct Case {
    var input: String
    var policy: EndpointPolicy
    var simulator: Bool
    var expectation: Expectation
}

/// NaN-aware equality for the deadline errors: `Double.nan != Double.nan`
/// under IEEE, so the NaN cases compare the field and `isNaN` instead.
private func deadlinesEqual(_ a: TimeInterval, _ b: TimeInterval) -> Bool {
    a.isNaN && b.isNaN ? true : a == b
}

/// Run one case through the internal (simulator-flag) initialiser.
private func run(_ caseItem: Case) {
    do {
        let config = try ClientConfiguration(baseURLString: caseItem.input,
                                             policy: caseItem.policy,
                                             isSimulator: caseItem.simulator,
                                             lookupDeadline: 5,
                                             requestDeadline: 12)
        guard case .accepts(let expectedURL) = caseItem.expectation else {
            Issue.record("expected \(caseItem.input) to be rejected, got \(config.baseURL.absoluteString)")
            return
        }
        #expect(config.baseURL.absoluteString == expectedURL,
                "normalisation of \(caseItem.input) differs")
        // The deadlines survive verbatim.
        #expect(config.lookupDeadline == 5)
        #expect(config.requestDeadline == 12)
    } catch {
        guard case .rejects(let expectedError) = caseItem.expectation else {
            Issue.record("expected \(caseItem.input) to be accepted, got error \(error)")
            return
        }
        guard let configurationError = error as? ClientConfigurationError else {
            Issue.record("\(caseItem.input) threw a non-configuration error \(error)")
            return
        }
        #expect(configurationError == expectedError,
                "rejection reason for \(caseItem.input) differs")
    }
}

// MARK: - Tests

@Suite struct ClientConfigurationTests {

    // MARK: Normalisation

    /// The ticket's example and the full normalisation rule set: scheme and
    /// host case fold to lower case, the scheme's default port is dropped,
    /// trailing path slashes are removed, and a non-root path keeps its
    /// case and percent-escaping verbatim (AC1).
    @Test func normalisationCanonicalizesSchemeHostPortAndPath() {
        let label63 = String(repeating: "a", count: 63)
        let cases: [Case] = [
            // The ticket's example, verbatim.
            Case(input: "https://PILOT.example.org:443/Test/",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org/Test")),
            // Scheme and host case fold; https with no path.
            Case(input: "HTTPS://Pilot.Example.ORG",
                 policy: .mobile, simulator: true,
                 expectation: .accepts("https://pilot.example.org")),
            // http default port dropped alongside case folding.
            Case(input: "http://LOCALHOST:80",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://localhost")),
            // Every trailing slash goes.
            Case(input: "http://127.0.0.1:8080/base///",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://127.0.0.1:8080/base")),
            // A non-root path keeps its case and escaping (AC1): a
            // non-default port stays.
            Case(input: "https://pilot.example.org:8443/My%20Path/Deep%2FValue/",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org:8443/My%20Path/Deep%2FValue")),
            // A root path reduces to nothing.
            Case(input: "https://pilot.example.org/",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org")),
            Case(input: "https://pilot.example.org//",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org")),
            // Escaped "?"/"#"-looking sequences are path content, not
            // delimiters, and survive verbatim.
            Case(input: "https://pilot.example.org/%3Fq=1/%23frag",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org/%3Fq=1/%23frag")),
            // The 63-character label boundary.
            Case(input: "https://\(label63).example.org",
                 policy: .mobile, simulator: false,
                 expectation: .accepts("https://\(label63).example.org")),
            // IPv6 loopback in its expanded spelling keeps its brackets.
            Case(input: "http://[0:0:0:0:0:0:0:1]:8443/x",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://[0:0:0:0:0:0:0:1]:8443/x")),
            // https on IPv6 loopback drops the default port.
            Case(input: "https://[::1]",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("https://[::1]")),
            // A .local hostname folds case and keeps a non-default port.
            Case(input: "http://MacStudio.local:8080",
                 policy: .mobile, simulator: true,
                 expectation: .accepts("http://macstudio.local:8080")),
            // RFC 1918 on the simulator with the http default port dropped.
            Case(input: "http://10.1.2.3",
                 policy: .mobile, simulator: true,
                 expectation: .accepts("http://10.1.2.3")),
        ]
        for caseItem in cases { run(caseItem) }
    }

    // MARK: loopbackOnly policy

    /// `.loopbackOnly` accepts exactly `localhost`, `127.0.0.1`, and `::1`
    /// over http or https.
    @Test func loopbackOnlyAcceptsTheLoopbackHosts() {
        let cases: [Case] = [
            Case(input: "http://localhost:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://localhost:8080")),
            Case(input: "https://localhost", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("https://localhost")),
            Case(input: "http://127.0.0.1:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://127.0.0.1:8080")),
            Case(input: "http://127.0.0.1.:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.invalidHost("127.0.0.1.:8080"))),
            Case(input: "https://127.0.0.1:8443/base", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("https://127.0.0.1:8443/base")),
            Case(input: "http://[::1]:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://[::1]:8080")),
            // Alternate spellings of ::1 parse to the same 16 bytes and
            // are loopback like the canonical one.
            Case(input: "http://[0:0:0:0:0:0::1]:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://[0:0:0:0:0:0::1]:8080")),
            Case(input: "https://[0000:0:0:0:0:0:0:0001]", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("https://[0000:0:0:0:0:0:0:0001]")),
            // A non-loopback IPv6 literal is refused, whatever its spelling.
            Case(input: "http://[2001:db8::1]:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.hostNotAllowedByPolicy("2001:db8::1"))),
            // Case-insensitive.
            Case(input: "http://LocalHost:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://localhost:8080")),
            // The DNS root dot spelling is the same loopback host.
            Case(input: "http://localhost.:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .accepts("http://localhost.:8080")),
            // Near-miss hosts are refused: another 127/8 address, a
            // subdomain of localhost, the LAN, and a public name.
            Case(input: "http://127.0.0.2:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.hostNotAllowedByPolicy("127.0.0.2"))),
            Case(input: "https://localhost.localdomain", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.hostNotAllowedByPolicy("localhost.localdomain"))),
            Case(input: "http://192.168.1.10:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.hostNotAllowedByPolicy("192.168.1.10"))),
            Case(input: "http://example.com", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.hostNotAllowedByPolicy("example.com"))),
        ]
        for caseItem in cases { run(caseItem) }
    }

    // MARK: mobile policy

    /// AC2: on a device the mobile policy rejects *every* HTTP endpoint —
    /// whatever the host — and accepts HTTPS on any valid host. The ticket
    /// example is the first row.
    @Test func mobileDeviceRejectsAllHTTP() {
        let cases: [Case] = [
            // The ticket's example: mobile *device* rejects plain HTTP on
            // loopback.
            Case(input: "http://127.0.0.1:8080", policy: .mobile, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("http"))),
            Case(input: "http://localhost:8080", policy: .mobile, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("http"))),
            Case(input: "http://[::1]:8080", policy: .mobile, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("http"))),
            Case(input: "http://192.168.1.10:8080", policy: .mobile, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("http"))),
            Case(input: "http://pilot.example.org/api", policy: .mobile, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("http"))),
            // HTTPS is accepted on the device, on any valid host.
            Case(input: "https://pilot.example.org", policy: .mobile, simulator: false,
                 expectation: .accepts("https://pilot.example.org")),
            Case(input: "https://127.0.0.1:8443", policy: .mobile, simulator: false,
                 expectation: .accepts("https://127.0.0.1:8443")),
            Case(input: "https://192.168.1.10:8443", policy: .mobile, simulator: false,
                 expectation: .accepts("https://192.168.1.10:8443")),
            Case(input: "https://macstudio.local", policy: .mobile, simulator: false,
                 expectation: .accepts("https://macstudio.local")),
            // A fully qualified HTTPS name (one DNS root dot) is valid on
            // the device too; the dot survives in the normalised URL.
            Case(input: "https://MacStudio.local.", policy: .mobile, simulator: false,
                 expectation: .accepts("https://macstudio.local.")),
            Case(input: "https://macstudio.local..", policy: .mobile, simulator: false,
                 expectation: .rejects(.invalidHost("macstudio.local.."))),
        ]
        for caseItem in cases { run(caseItem) }
    }

    /// On the simulator the mobile policy keeps HTTPS everywhere and adds
    /// the local-only HTTP development exception: loopback, RFC 1918
    /// literals (boundaries included), and valid `.local` names. The
    /// ticket's example — the very input the device rejects — is accepted.
    /// Classification is purely syntactic: no DNS lookup runs (AC4).
    @Test func mobileSimulatorAllowsOnlyLocalHTTP() {
        let cases: [Case] = [
            // The ticket's example: the mobile *simulator* accepts the
            // very input the device rejects.
            Case(input: "http://127.0.0.1:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://127.0.0.1:8080")),
            // Loopback.
            Case(input: "http://localhost:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://localhost:8080")),
            Case(input: "http://[::1]:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://[::1]:8080")),
            // Alternate ::1 spellings are loopback on the simulator too.
            Case(input: "http://[0:0:0:0:0:0::1]:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://[0:0:0:0:0:0::1]:8080")),
            Case(input: "http://[0000:0:0:0:0:0:0:0001]", policy: .mobile, simulator: true,
                 expectation: .accepts("http://[0000:0:0:0:0:0:0:0001]")),
            // A non-loopback IPv6 literal is not local-only, however spelled.
            Case(input: "http://[2001:db8::1]:8080", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("2001:db8::1"))),
            // RFC 1918, inside the boundaries.
            Case(input: "http://10.0.0.5:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://10.0.0.5:8080")),
            Case(input: "http://10.255.255.255", policy: .mobile, simulator: true,
                 expectation: .accepts("http://10.255.255.255")),
            Case(input: "http://172.16.0.1", policy: .mobile, simulator: true,
                 expectation: .accepts("http://172.16.0.1")),
            Case(input: "http://172.31.255.1", policy: .mobile, simulator: true,
                 expectation: .accepts("http://172.31.255.1")),
            Case(input: "http://192.168.1.10:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://192.168.1.10:8080")),
            Case(input: "http://10.1.2.3.:8080", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("10.1.2.3.:8080"))),
            // RFC 1918, one off each boundary.
            Case(input: "http://11.0.0.1", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("11.0.0.1"))),
            Case(input: "http://172.15.0.1", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("172.15.0.1"))),
            Case(input: "http://172.32.0.1", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("172.32.0.1"))),
            Case(input: "http://192.169.1.1", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("192.169.1.1"))),
            // Valid .local hostnames.
            Case(input: "http://macstudio.local:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://macstudio.local:8080")),
            Case(input: "http://a.b-c.local", policy: .mobile, simulator: true,
                 expectation: .accepts("http://a.b-c.local")),
            // A fully qualified mDNS name — one DNS root dot — is the same
            // local-only name; the dot survives in the normalised URL.
            Case(input: "http://MacStudio.local.:8080", policy: .mobile, simulator: true,
                 expectation: .accepts("http://macstudio.local.:8080")),
            // A repeated final dot leaves an empty label and stays refused.
            Case(input: "http://macstudio.local..", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("macstudio.local.."))),
            // Public http hosts stay refused on the simulator.
            Case(input: "http://pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("pilot.example.org"))),
            Case(input: "http://8.8.8.8", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("8.8.8.8"))),
            // The bare ".local" is not a hostname with a label before it.
            Case(input: "http://.local", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost(".local"))),
            // An IPv6 unique-local address is not in the local-only set
            // (the ticket lists loopback, RFC 1918 IPv4, and .local).
            Case(input: "http://[fc00::1]", policy: .mobile, simulator: true,
                 expectation: .rejects(.hostNotAllowedByPolicy("fc00::1"))),
            // HTTPS keeps working on the simulator, everywhere.
            Case(input: "https://pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .accepts("https://pilot.example.org")),
        ]
        for caseItem in cases { run(caseItem) }
    }

    // MARK: Syntax boundaries (AC3)

    /// URI prefixes, credentials, query, fragment, and port fractions or
    /// overflow are refused before any networking, with the typed reason.
    @Test func invalidSyntaxIsRefusedTyped() {
        let label64 = String(repeating: "a", count: 64)
        let cases: [Case] = [
            // Missing or malformed scheme:// prefix.
            Case(input: "", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidBaseURL(""))),
            Case(input: "example.com/path", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidBaseURL("example.com/path"))),
            Case(input: "//pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidBaseURL("//pilot.example.org"))),
            Case(input: "http:/pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidBaseURL("http:/pilot.example.org"))),
            Case(input: "1http://x", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidBaseURL("1http://x"))),
            // Non-HTTP(S) schemes.
            Case(input: "ftp://127.0.0.1:21", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("ftp"))),
            Case(input: "ws://localhost:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.schemeNotAllowed("ws"))),
            // Empty or malformed hosts.
            Case(input: "http://", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost(""))),
            Case(input: "http://:8080", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost(":8080"))),
            Case(input: "https://999.1.1.1", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("999.1.1.1"))),
            Case(input: "https://1.2.3", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("1.2.3"))),
            // Leading-zero labels are accepted by this platform's
            // `inet_pton`, so the literal survives verbatim (the ticket
            // does not address leading zeros; accepting the platform's
            // numeric syntax is the simplest reading).
            Case(input: "https://01.2.3.4", policy: .mobile, simulator: true,
                 expectation: .accepts("https://01.2.3.4")),
            Case(input: "https://-bad.local", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("-bad.local"))),
            Case(input: "https://bad-.local", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("bad-.local"))),
            Case(input: "https://a..local", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("a..local"))),
            // Only one root dot is stripped: a repeated final dot leaves an
            // empty label and stays refused.
            Case(input: "https://pilot.example.org..", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("pilot.example.org.."))),
            // The 64-character label boundary.
            Case(input: "https://\(label64).example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidHost("\(label64).example.org"))),
            // Malformed brackets and un-bracketed IPv6.
            Case(input: "https://[::1", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.invalidHost("[::1"))),
            Case(input: "https://[::1]x:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.invalidHost("[::1]x:8080"))),
            Case(input: "http://::1:8080", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.invalidHost("::1:8080"))),
            // Credentials.
            Case(input: "https://user:pass@pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.credentialsNotAllowed)),
            Case(input: "https://user@pilot.example.org", policy: .mobile, simulator: true,
                 expectation: .rejects(.credentialsNotAllowed)),
            Case(input: "http://user:pass@127.0.0.1:8080", policy: .mobile, simulator: true,
                 expectation: .rejects(.credentialsNotAllowed)),
            // Query and fragment, including the empty forms.
            Case(input: "https://pilot.example.org/?debug=1", policy: .mobile, simulator: true,
                 expectation: .rejects(.queryNotAllowed)),
            Case(input: "https://pilot.example.org/?", policy: .mobile, simulator: true,
                 expectation: .rejects(.queryNotAllowed)),
            Case(input: "http://127.0.0.1:8080/base?q=1", policy: .mobile, simulator: true,
                 expectation: .rejects(.queryNotAllowed)),
            Case(input: "https://pilot.example.org/base#frag", policy: .mobile, simulator: true,
                 expectation: .rejects(.fragmentNotAllowed)),
            Case(input: "https://pilot.example.org/base#", policy: .mobile, simulator: true,
                 expectation: .rejects(.fragmentNotAllowed)),
            // A query/fragment delimiter immediately followed by U+0301
            // fuses with the mark into one Swift grapheme cluster, yet
            // Foundation still reads the ASCII byte as a delimiter. The
            // byte-level scan must catch these (and the escaped-delimiter
            // cases above must keep passing).
            Case(input: "https://pilot.example.org/?\u{0301}q=1",
                 policy: .mobile, simulator: true,
                 expectation: .rejects(.queryNotAllowed)),
            Case(input: "https://pilot.example.org/#\u{0301}frag",
                 policy: .mobile, simulator: true,
                 expectation: .rejects(.fragmentNotAllowed)),
            // The same fusion directly after the authority, before any path.
            Case(input: "http://127.0.0.1:8080?\u{0301}q=1",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.queryNotAllowed)),
            Case(input: "http://127.0.0.1:8080/base#\u{0301}frag",
                 policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.fragmentNotAllowed)),
            // A fused "@" credentials delimiter is a credentials rejection
            // too, not an invalid host.
            Case(input: "https://user@\u{0301}pilot.example.org",
                 policy: .mobile, simulator: true,
                 expectation: .rejects(.credentialsNotAllowed)),
            // Port fractions, overflow, zero, negatives, empty slots.
            Case(input: "https://pilot.example.org:443.5", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("443.5"))),
            Case(input: "https://pilot.example.org:0", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("0"))),
            Case(input: "https://pilot.example.org:65536", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("65536"))),
            Case(input: "https://pilot.example.org:99999999999999999999",
                 policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("99999999999999999999"))),
            Case(input: "https://pilot.example.org:-1", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("-1"))),
            Case(input: "https://pilot.example.org:abc", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort("abc"))),
            Case(input: "https://pilot.example.org:", policy: .mobile, simulator: true,
                 expectation: .rejects(.invalidPort(""))),
            Case(input: "https://[::1]:70000", policy: .loopbackOnly, simulator: false,
                 expectation: .rejects(.invalidPort("70000"))),
        ]
        for caseItem in cases { run(caseItem) }
    }

    // MARK: Deadlines (AC3)

    /// NaN, both infinities, zero, and negative deadlines fail
    /// initialisation — per field — before any networking; small positive
    /// and even maximal finite deadlines pass.
    @Test func deadlinesMustBeFiniteAndPositive() throws {
        let validURL = "https://pilot.example.org"
        let badValues: [TimeInterval] = [.nan, .infinity, -.infinity, 0, -1, -0.5]
        for bad in badValues {
            for field in ["lookupDeadline", "requestDeadline"] {
                do {
                    _ = try ClientConfiguration(
                        baseURLString: validURL,
                        policy: .mobile,
                        isSimulator: true,
                        lookupDeadline: field == "lookupDeadline" ? bad : 5,
                        requestDeadline: field == "requestDeadline" ? bad : 12)
                    Issue.record("expected the \(field) \(bad) to be rejected")
                } catch let error as ClientConfigurationError {
                    guard case .invalidDeadline(let reportedField, let value) = error else {
                        Issue.record("expected .invalidDeadline for the \(field), got \(error)")
                        continue
                    }
                    #expect(reportedField == field)
                    #expect(deadlinesEqual(value, bad),
                            "the reported deadline value differs")
                } catch {
                    Issue.record("a non-configuration error escaped: \(error)")
                }
            }
        }
        // Positive finite deadlines are kept verbatim, down to a small
        // positive value and up to the maximal finite one.
        for (lookup, request) in [(TimeInterval(0.001), TimeInterval(12)),
                                  (.greatestFiniteMagnitude, .greatestFiniteMagnitude),
                                  (5, 12)] {
            let config = try ClientConfiguration(baseURLString: validURL,
                                                 policy: .mobile,
                                                 isSimulator: true,
                                                 lookupDeadline: lookup,
                                                 requestDeadline: request)
            #expect(config.lookupDeadline == lookup)
            #expect(config.requestDeadline == request)
            #expect(config.baseURL.absoluteString == validURL)
        }
    }

    // MARK: Public initialiser

    /// The public initialiser validates and normalises exactly like the
    /// internal one, and reads the *runtime* simulator flag: the macOS test
    /// host is not a simulator, so it applies the device half of the mobile
    /// policy — the ticket's example through the public API.
    @Test func publicInitializerUsesTheRuntimeSimulatorFlag() throws {
        // The macOS test host is not an iOS-simulator build.
        #expect(ClientConfiguration.isRunningOnSimulator == false)

        // The ticket's device example, through the public initialiser.
        do {
            _ = try ClientConfiguration(baseURLString: "http://127.0.0.1:8080",
                                        policy: .mobile,
                                        lookupDeadline: 5,
                                        requestDeadline: 12)
            Issue.record("expected the device policy to reject plain HTTP")
        } catch let error as ClientConfigurationError {
            #expect(error == .schemeNotAllowed("http"))
        }

        // The ticket's normalisation example, through the public
        // initialiser, with the deadlines stored verbatim.
        let normalized = try ClientConfiguration(
            baseURLString: "https://PILOT.example.org:443/Test/",
            policy: .mobile,
            lookupDeadline: 5,
            requestDeadline: 12)
        #expect(normalized.baseURL.absoluteString == "https://pilot.example.org/Test")
        #expect(normalized.lookupDeadline == 5)
        #expect(normalized.requestDeadline == 12)

        // The loopback policy accepts the PoC default.
        let loopback = try ClientConfiguration(
            baseURLString: "http://LOCALHOST:8080/base/",
            policy: .loopbackOnly,
            lookupDeadline: 5,
            requestDeadline: 12)
        #expect(loopback.baseURL.absoluteString == "http://localhost:8080/base")

        // Bad deadlines fail through the public initialiser too.
        do {
            _ = try ClientConfiguration(baseURLString: "https://pilot.example.org",
                                        policy: .mobile,
                                        lookupDeadline: .infinity,
                                        requestDeadline: 12)
            Issue.record("expected the infinite deadline to be rejected")
        } catch let error as ClientConfigurationError {
            #expect(error == .invalidDeadline(field: "lookupDeadline", value: .infinity))
        }
    }
}