import Foundation
import SwiftUI
import Testing

@testable import PhraseMatch
@testable import PhraseMatchCore

/// GH-313: the iOS account session over the shared Swift identity client —
/// AC1 the fake exchange completes and the account session is stored, the
/// Settings pattern the section follows (a stored anonymous credential never
/// shows signed in; the not-configured and signed-in states), the failure
/// rule (the stored session survives every failure except the nonce route's
/// 401, which clears it), the Keychain store's one-session-per-backend rule,
/// the client-id seams, and the production provider's callback parsing.
///
/// The exchange runs over a real `URLSession` whose far end is a local stub
/// (the `ContractFixtureTests` pattern): `IdentityClient` builds every
/// request, the stub records it and answers the staged bytes, and the strict
/// decoding runs for real. The ID-token provider is the injected fake — CI
/// has no Google account — and the calls of both collaborators are recorded
/// in one trace per test, so the full sequence is asserted, not a single hop.
@MainActor
@Suite("IOSAccountSessionTests", .serialized)
struct IOSAccountSessionTests {

    // MARK: - Fixtures and helpers

    /// The backend every flow here runs against: the loopback default, which
    /// the stub answers whatever its path.
    private static let backendKey = "http://127.0.0.1:8080"

    /// A canonical-UTC instant well after any test's "now".
    private static let futureExpiry = "2027-06-01T00:00:00Z"

    /// One session answer in the wire shape the identity routes use.
    private static func sessionJSON(principalId: String,
                                    credential: String,
                                    expiresAt: String = futureExpiry) -> Data {
        json([
            "principalId": principalId,
            "credential": credential,
            "expiresAt": expiresAt,
        ])
    }

    private static func json(_ object: [String: Any]) -> Data {
        (try? JSONSerialization.data(withJSONObject: object)) ?? Data()
    }

    /// The account session owner under test, over the stub transport and the
    /// given store.
    private func makeAccountSession(store: any IOSAccountSessionStore) throws -> IOSAccountSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [IdentityStubProtocol.self]
        let transport = URLSession(configuration: configuration)
        return IOSAccountSession(
            backendKey: Self.backendKey,
            identityClient: try IdentityClient(baseURLString: Self.backendKey,
                                               session: transport),
            store: store)
    }

    /// A live anonymous session stored for the test's backend, the state a
    /// device that has only ever looked up is in.
    private func seededAnonymousSession() -> IOSStoredSession {
        IOSStoredSession(principalId: "principal-device",
                         credential: "stored-anonymous-credential",
                         expiresAt: WireDate.parse(Self.futureExpiry)!,
                         isAccount: false)
    }

    // MARK: - AC1: the fake exchange stores the account session

    /// AC1: `signIn` walks the backend's own route order — the anonymous
    /// session, the nonce for its credential, the exchange of that credential
    /// and the fake ID token — and stores the account session the exchange
    /// answers with. The provider is handed the server's nonce, every request
    /// rides the session's credential, and the stored session is the signed-in
    /// state.
    @Test("AC1 the fake exchange completes and stores the account session")
    func signInStoresTheAccountCredential() async throws {
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/anonymous": (201, Self.sessionJSON(
                principalId: "principal-anon", credential: "anon-credential")),
            "/api/v1/sessions/google/nonce": (201, Self.json([
                "nonce": "nonce-1", "expiresAt": Self.futureExpiry])),
            "/api/v1/sessions/google": (201, Self.sessionJSON(
                principalId: "principal-account",
                credential: "account-credential",
                expiresAt: "2028-01-01T00:00:00Z")),
        ])
        let store = InMemoryAccountSessionStore()
        let account = try makeAccountSession(store: store)
        let provider = FakeIdTokenProvider()

        await account.signIn(idTokenProvider: provider)

        // The full sequence, from all collaborators in one trace: the
        // anonymous creation, the nonce for its credential, the exchange.
        let trace = IdentityStubProtocol.requests.map {
            "\($0.httpMethod ?? "?") \($0.url?.path ?? "?")"
        }
        #expect(trace == [
            "POST /api/v1/sessions/anonymous",
            "POST /api/v1/sessions/google/nonce",
            "POST /api/v1/sessions/google",
        ])
        // The nonce and the exchange both ride the anonymous session's
        // credential, the way the backend's route order requires.
        #expect(IdentityStubProtocol.requests[1]
            .value(forHTTPHeaderField: "Authorization") == "Bearer anon-credential")
        #expect(IdentityStubProtocol.requests[2]
            .value(forHTTPHeaderField: "Authorization") == "Bearer anon-credential")
        // The exchange body is exactly the fake ID token the provider answered.
        let exchangeBody = try #require(
            JSONSerialization.jsonObject(with: IdentityStubProtocol.bodies[2])
                as? [String: String])
        #expect(exchangeBody == ["idToken": "fake-id-token"])
        // The injected provider is the one that produced it, and the nonce it
        // was handed is the server's.
        #expect(provider.receivedNonces == ["nonce-1"])
        // The account session is stored — the exchange's own values, marked
        // as an account — and it is the signed-in state.
        let stored = try #require(try store.read(backendKey: Self.backendKey))
        #expect(stored == IOSStoredSession(
            principalId: "principal-account",
            credential: "account-credential",
            expiresAt: WireDate.parse("2028-01-01T00:00:00Z")!,
            isAccount: true))
        #expect(account.storedSession == stored)
        #expect(account.isSignedIn, "the ticket's example: a fake successful sign-in shows signed in")
        #expect(!account.hasFailed)
        #expect(!account.isSigningIn)
    }

    // MARK: - The signed-in state names an account session only

    /// A stored anonymous credential is not signed in: the signed-in text the
    /// Settings section shows belongs to an account session alone.
    @Test("A stored anonymous credential does not show signed in")
    func storedAnonymousCredentialIsNotSignedIn() throws {
        let store = InMemoryAccountSessionStore()
        try store.write(backendKey: Self.backendKey, session: seededAnonymousSession())
        let account = try makeAccountSession(store: store)
        #expect(!account.isSignedIn)
        #expect(account.storedSession?.isAccount == false)
    }

    /// An expired account session is not signed in either: the backend's
    /// sessions are valid *until* their `expiresAt`, and the next sign-in
    /// replaces it.
    @Test("An expired account session does not show signed in")
    func expiredAccountSessionIsNotSignedIn() throws {
        let store = InMemoryAccountSessionStore()
        try store.write(backendKey: Self.backendKey, session: IOSStoredSession(
            principalId: "principal-account",
            credential: "account-credential",
            expiresAt: Date(timeIntervalSinceNow: -60),
            isAccount: true))
        let account = try makeAccountSession(store: store)
        #expect(!account.isSignedIn)
    }

    // MARK: - The stored session is reused

    /// A live stored session is reused with no request of its own: the sign-in
    /// goes straight to the nonce route on the stored credential.
    @Test("A live stored session is reused without a new anonymous session")
    func liveStoredSessionIsReusedWithoutANewAnonymousSession() async throws {
        let store = InMemoryAccountSessionStore()
        let seeded = seededAnonymousSession()
        try store.write(backendKey: Self.backendKey, session: seeded)
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/google/nonce": (201, Self.json([
                "nonce": "nonce-2", "expiresAt": Self.futureExpiry])),
            "/api/v1/sessions/google": (201, Self.sessionJSON(
                principalId: "principal-account", credential: "account-credential")),
        ])
        let account = try makeAccountSession(store: store)

        await account.signIn(idTokenProvider: FakeIdTokenProvider())

        let trace = IdentityStubProtocol.requests.map {
            "\($0.httpMethod ?? "?") \($0.url?.path ?? "?")"
        }
        #expect(trace == [
            "POST /api/v1/sessions/google/nonce",
            "POST /api/v1/sessions/google",
        ], "a live stored session must not cost an anonymous creation")
        #expect(IdentityStubProtocol.requests[0]
            .value(forHTTPHeaderField: "Authorization") == "Bearer stored-anonymous-credential")
        #expect(account.isSignedIn)
    }

    // MARK: - The failure rule: keep the stored session, except the nonce 401

    /// A nonce `401` means the backend no longer knows the credential this
    /// device holds: it is the one failure that clears the stored session, and
    /// the next sign-in starts a fresh anonymous one.
    @Test("A nonce 401 clears the stored session")
    func nonceUnauthorizedClearsTheStoredSession() async throws {
        let store = InMemoryAccountSessionStore()
        let seeded = seededAnonymousSession()
        try store.write(backendKey: Self.backendKey, session: seeded)
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/google/nonce": (401, Self.json([
                "code": "unauthorized", "message": "gone", "retryable": false])),
        ])
        let account = try makeAccountSession(store: store)

        await account.signIn(idTokenProvider: FakeIdTokenProvider())

        #expect(try store.read(backendKey: Self.backendKey) == nil,
                "the nonce route's 401 must clear the credential the backend no longer knows")
        #expect(account.storedSession == nil)
        #expect(account.hasFailed)
        #expect(!account.isSignedIn)
    }

    /// Any other failure — an exchange refusal, a 401 included — keeps the
    /// stored session exactly as it was and only raises the failure.
    @Test("A failed exchange keeps the stored session")
    func failedExchangeKeepsTheStoredSession() async throws {
        let store = InMemoryAccountSessionStore()
        let seeded = seededAnonymousSession()
        try store.write(backendKey: Self.backendKey, session: seeded)
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/google/nonce": (201, Self.json([
                "nonce": "nonce-3", "expiresAt": Self.futureExpiry])),
            // The exchange's own 401 — a refused Google token — must not clear
            // anything: only the nonce route's 401 does.
            "/api/v1/sessions/google": (401, Self.json([
                "code": "unauthorized", "message": "refused", "retryable": false])),
        ])
        let account = try makeAccountSession(store: store)

        await account.signIn(idTokenProvider: FakeIdTokenProvider())

        #expect(try store.read(backendKey: Self.backendKey) == seeded,
                "a failure other than the nonce 401 must keep the stored session")
        #expect(account.storedSession == seeded)
        #expect(account.hasFailed)
        #expect(!account.isSignedIn, "the stored session here is anonymous")
    }

    /// The writer closes the Google sheet without choosing an account: the
    /// provider answers `.cancelled`, which is a cancellation and not a
    /// failure — the stored session survives and Settings shows no error, the
    /// way Android shows nothing for `GoogleSignInCancelled`.
    @Test("A closed Google sheet is a cancellation, not a failure")
    func closedGoogleSheetIsNotAFailure() async throws {
        let store = InMemoryAccountSessionStore()
        let seeded = seededAnonymousSession()
        try store.write(backendKey: Self.backendKey, session: seeded)
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/google/nonce": (201, Self.json([
                "nonce": "nonce-5", "expiresAt": Self.futureExpiry])),
        ])
        let account = try makeAccountSession(store: store)

        await account.signIn(idTokenProvider: CancellingIdTokenProvider())

        #expect(try store.read(backendKey: Self.backendKey) == seeded)
        #expect(account.storedSession == seeded)
        #expect(!account.hasFailed,
                "a closed sheet shows nothing: no account.error after the writer dismisses Google")
        #expect(!account.isSigningIn)
    }

    // MARK: - The production construction and the Keychain store

    /// The production construction opens the owner over the backend's own
    /// validated endpoint and reads the (empty) store: signed out, not failed.
    @Test("The production construction opens the Keychain-backed owner")
    func productionConstructionOpensTheKeychainOwner() throws {
        let store = KeychainAccountSessionStore(
            service: "IOSAccountSessionTests.production.\(UUID().uuidString)")
        let account = try IOSAccountSession.make(backendKey: Self.backendKey, store: store)
        #expect(account.backendKey == Self.backendKey)
        #expect(!account.isSignedIn)
        #expect(!account.hasFailed)
    }

    /// The Keychain store keeps one session per backend key, replaces what it
    /// holds on a rewrite, and clears one key without touching another — the
    /// storage rule the ticket pins ("Keychain storage keyed by backend").
    @Test("The Keychain store keeps one session per backend")
    func keychainStoreKeepsOneSessionPerBackend() throws {
        let store = KeychainAccountSessionStore(
            service: "IOSAccountSessionTests.keychain.\(UUID().uuidString)")
        let keyA = "http://127.0.0.1:8080"
        let keyB = "https://pilot.example.org"
        let sessionA = seededAnonymousSession()
        let sessionB = IOSStoredSession(principalId: "principal-b",
                                        credential: "credential-b",
                                        expiresAt: WireDate.parse(Self.futureExpiry)!,
                                        isAccount: true)
        #expect(try store.read(backendKey: keyA) == nil)
        try store.write(backendKey: keyA, session: sessionA)
        try store.write(backendKey: keyB, session: sessionB)
        #expect(try store.read(backendKey: keyA) == sessionA)
        #expect(try store.read(backendKey: keyB) == sessionB,
                "sessions are never mixed across backends")
        // A rewrite replaces what the key holds.
        let replaced = IOSStoredSession(principalId: "principal-a2",
                                        credential: "credential-a2",
                                        expiresAt: WireDate.parse(Self.futureExpiry)!,
                                        isAccount: false)
        try store.write(backendKey: keyA, session: replaced)
        #expect(try store.read(backendKey: keyA) == replaced)
        // Clearing one key leaves the other's session alone.
        try store.clear(backendKey: keyA)
        #expect(try store.read(backendKey: keyA) == nil)
        #expect(try store.read(backendKey: keyB) == sessionB)
        try store.clear(backendKey: keyB)
    }

    // MARK: - The client-id seams

    /// The client id comes from the `PMGoogleClientID` Info.plist key, empty
    /// by default; a Debug launch-argument pair overrides it, and an empty
    /// override is how a test states an unconfigured build.
    @Test("The client id seam reads the launch override and the build default")
    func clientIdComesFromTheLaunchOverrideOrTheBuild() {
        #expect(GoogleClientId.launchArgumentOverride(in: []) == nil)
        #expect(GoogleClientId.launchArgumentOverride(in: ["-PMGoogleClientID"]) == nil,
                "a flag with no value names nothing")
        #expect(GoogleClientId.launchArgumentOverride(in: ["-PMGoogleClientID", ""]) == "",
                "an empty override states the empty client id")
        #expect(GoogleClientId.launchArgumentOverride(
            in: ["-PMGoogleClientID", "first", "-PMGoogleClientID", "last"]) == "last",
            "a repeated flag resolves to its last occurrence")
        #expect(GoogleClientId.current(arguments: ["-PMGoogleClientID", "cid.apps.googleusercontent.com"])
                == "cid.apps.googleusercontent.com")
        #expect(GoogleClientId.current(arguments: []) == "",
                "the committed build carries no client id: the key is empty by default")
    }

    // MARK: - The production provider's request and callback

    /// The authorization request carries the server's nonce as its `nonce`
    /// parameter — the claim the backend's verifier reads — with the implicit
    /// `id_token` flow and the build's client id as the audience.
    @Test("The production provider carries the server nonce")
    func productionProviderCarriesTheServerNonce() throws {
        let url = GoogleIdTokenProvider.authorizationURL(clientId: "cid.apps.googleusercontent.com",
                                                         nonce: "nonce-9",
                                                         state: "state-9")
        let components = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false))
        let items = Dictionary(uniqueKeysWithValues: (components.queryItems ?? []).map {
            ($0.name, $0.value ?? "")
        })
        #expect(items["client_id"] == "cid.apps.googleusercontent.com",
                "the OAuth client_id stays the full client id")
        #expect(items["redirect_uri"] == "com.googleusercontent.apps.cid:/oauth2redirect",
                "the redirect_uri listens on the reversed client-id scheme")
        #expect(items["nonce"] == "nonce-9")
        #expect(items["response_type"] == "id_token")
        #expect(items["state"] == "state-9")
        #expect(url.host == "accounts.google.com")
    }

    /// Google iOS OAuth redirects to the *reversed* client id: for
    /// `123-abc.apps.googleusercontent.com` the callback scheme is
    /// `com.googleusercontent.apps.123-abc`, and that is the scheme the
    /// authentication session waits on and the redirect_uri registers. A
    /// client id carrying no Google suffix is used verbatim.
    @Test("The callback scheme uses the reversed client id")
    func callbackSchemeUsesTheReversedClientId() {
        #expect(GoogleIdTokenProvider.callbackScheme(
            clientId: "123-abc.apps.googleusercontent.com")
            == "com.googleusercontent.apps.123-abc")
        #expect(GoogleIdTokenProvider.callbackScheme(clientId: "123-abc")
            == "com.googleusercontent.apps.123-abc",
            "a client id with no Google suffix is used verbatim")

        let url = GoogleIdTokenProvider.authorizationURL(clientId: "123-abc.apps.googleusercontent.com",
                                                         nonce: "nonce-10",
                                                         state: "state-10")
        let components = try? URLComponents(url: url, resolvingAgainstBaseURL: false)
        let items = Dictionary(uniqueKeysWithValues: (components?.queryItems ?? []).map {
            ($0.name, $0.value ?? "")
        })
        #expect(items["client_id"] == "123-abc.apps.googleusercontent.com")
        #expect(items["redirect_uri"] == "com.googleusercontent.apps.123-abc:/oauth2redirect")
    }

    /// The callback parsing: the ID token out of the fragment, the state must
    /// be the one the request sent, and Google's own `error` is that error.
    @Test("The callback parsing reads the token and refuses a foreign state")
    func callbackParsingReadsTheTokenAndRefusesAForeignState() throws {
        let callback = URL(
            string: "com.googleusercontent.apps.cid:/oauth2redirect"
                + "#id_token=abc.def.ghi&state=xyz")!
        #expect(try GoogleIdTokenProvider.idToken(fromCallback: callback,
                                                  expectedState: "xyz") == "abc.def.ghi")
        #expect(throws: GoogleIdTokenProvider.ProviderError.stateMismatch) {
            _ = try GoogleIdTokenProvider.idToken(fromCallback: callback,
                                                  expectedState: "other")
        }
        let missingToken = URL(
            string: "com.googleusercontent.apps.cid:/oauth2redirect#state=xyz")!
        #expect(throws: GoogleIdTokenProvider.ProviderError.missingIdToken) {
            _ = try GoogleIdTokenProvider.idToken(fromCallback: missingToken,
                                                  expectedState: "xyz")
        }
        let denied = URL(
            string: "com.googleusercontent.apps.cid:/oauth2redirect"
                + "#error=access_denied&state=xyz")!
        #expect(throws: GoogleIdTokenProvider.ProviderError.googleError("access_denied")) {
            _ = try GoogleIdTokenProvider.idToken(fromCallback: denied,
                                                  expectedState: "xyz")
        }
    }

    // MARK: - The Settings section's states (GH-313's Examples)

    /// The ticket's examples at the screen level: a build with an empty client
    /// id shows the not-configured text beside the sign-in button, and a fake
    /// successful sign-in leaves the signed-in text where the button was. The
    /// screens are read through their built bodies, the reflection the view
    /// tests use.
    @Test("The settings section shows not-configured for an empty client id and signed-in after a sign-in")
    func settingsSectionShowsTheTicketExamples() async throws {
        // The unconfigured build: the sign-in button is there, disabled by the
        // empty client id, with the not-configured text beside it. The owner
        // is injected over an empty in-memory store, so the section's state
        // comes from this test and nothing a previous run left in the
        // Keychain.
        let emptyBuild = SettingsView(model: AppModel(storage: makeStorageLocations()),
                                      googleClientId: "",
                                      injectedAccountSession:
                                          try makeAccountSession(store: InMemoryAccountSessionStore()))
        let emptyBuildStrings = collectedStrings(in: emptyBuild)
        #expect(emptyBuildStrings.contains("account.signIn"))
        #expect(emptyBuildStrings.contains("account.notConfigured"))

        // The configured build that has not signed in: the button without the
        // not-configured text.
        let configured = SettingsView(
            model: AppModel(storage: makeStorageLocations()),
            googleClientId: "cid.apps.googleusercontent.com",
            injectedAccountSession:
                try makeAccountSession(store: InMemoryAccountSessionStore()))
        let configuredStrings = collectedStrings(in: configured)
        #expect(configuredStrings.contains("account.signIn"))
        #expect(!configuredStrings.contains("account.notConfigured"))

        // A fake successful sign-in — the session owner over the stub transport
        // and an in-memory store — leaves the signed-in text where the button
        // was, and the button is gone.
        IdentityStubProtocol.reset(answers: [
            "/api/v1/sessions/anonymous": (201, Self.sessionJSON(
                principalId: "principal-anon", credential: "anon-credential")),
            "/api/v1/sessions/google/nonce": (201, Self.json([
                "nonce": "nonce-4", "expiresAt": Self.futureExpiry])),
            "/api/v1/sessions/google": (201, Self.sessionJSON(
                principalId: "principal-account", credential: "account-credential")),
        ])
        let store = InMemoryAccountSessionStore()
        let account = try makeAccountSession(store: store)
        await account.signIn(idTokenProvider: FakeIdTokenProvider())
        #expect(account.isSignedIn)

        let signedIn = SettingsView(model: AppModel(storage: makeStorageLocations()),
                                    googleClientId: "cid.apps.googleusercontent.com",
                                    injectedAccountSession: account)
        let signedInStrings = collectedStrings(in: signedIn)
        #expect(signedInStrings.contains("account.signedIn"))
        #expect(!signedInStrings.contains("account.signIn"),
                "the signed-in text replaces the button; it is not disabled beside it")
    }

    // MARK: - Reflection and storage helpers

    /// Every `String` reachable at any depth through the view's reflected
    /// body — the same walk the other view tests use.
    private func collectedStrings(in view: some View) -> Set<String> {
        var result = Set<String>()
        var budget = 500_000
        func walk(_ value: Any, depth: Int) {
            guard budget > 0, depth < 200 else { return }
            budget -= 1
            if let string = value as? String {
                result.insert(string)
                return
            }
            for child in Mirror(reflecting: value).children {
                walk(child.value, depth: depth + 1)
            }
        }
        walk(view.body, depth: 0)
        return result
    }

    /// A unique, empty defaults suite and container for one `AppModel`.
    private func makeStorageLocations(tag: String = UUID().uuidString) -> StorageLocations {
        let name = "IOSAccountSessionTests.\(tag)"
        let defaults = UserDefaults(suiteName: name)!
        defaults.removePersistentDomain(forName: name)
        let container = FileManager.default.temporaryDirectory
            .appending(path: "IOSAccountSessionTests-\(tag)", directoryHint: .isDirectory)
        return StorageLocations(defaults: defaults, containerURL: container,
                                isSharedAcrossProcesses: false)
    }
}

// MARK: - The stub transport

/// The local far end of the identity routes: it records every request and its
/// body and answers the staged bytes for the request's path. A path with no
/// staged answer is a route the scenario did not model, and it answers 500 so
/// the test fails loudly instead of silently.
private final class IdentityStubProtocol: URLProtocol {
    nonisolated(unsafe) static var answers: [String: (status: Int, body: Data)] = [:]
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var bodies: [Data] = []

    static func reset(answers newAnswers: [String: (status: Int, body: Data)]) {
        answers = newAnswers
        requests = []
        bodies = []
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.requests.append(request)
        Self.bodies.append(Self.bodyData(of: request))
        let path = request.url?.path ?? ""
        guard let answer = Self.answers[path] else {
            respond(status: 500,
                    body: Data("""
                        {"code":"unmodelled","message":"\(path)","retryable":false}
                        """.utf8))
            return
        }
        respond(status: answer.status, body: answer.body)
    }

    override func stopLoading() {}

    private func respond(status: Int, body: Data) {
        guard let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badURL))
            return
        }
        let response = HTTPURLResponse(url: url, statusCode: status,
                                       httpVersion: "HTTP/1.1",
                                       headerFields: ["Content-Type": "application/json"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    /// The request body, whether the transport handed it over whole or as a
    /// stream — the same reading the other scripted stubs use.
    private static func bodyData(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 8192)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { break }
            data.append(contentsOf: buffer[0..<count])
        }
        return data
    }
}

// MARK: - The fakes

/// The injected ID-token provider: it records every nonce it is handed and
/// answers the fake ID token, the way CI's Google-free sign-in needs.
private final class FakeIdTokenProvider: IOSIdTokenProviding, @unchecked Sendable {
    private let lock = NSLock()
    private var recordedNonces: [String] = []

    var receivedNonces: [String] {
        lock.lock()
        defer { lock.unlock() }
        return recordedNonces
    }

    func idToken(nonce: String) async throws -> String {
        // The lock lives in a synchronous helper: `NSLock` is unavailable
        // directly from an async context.
        record(nonce)
        return "fake-id-token"
    }

    private func record(_ nonce: String) {
        lock.lock()
        recordedNonces.append(nonce)
        lock.unlock()
    }
}

/// The injected provider whose sheet the user closed: it throws the same
/// `.cancelled` the production provider throws when the sign-in sheet is
/// dismissed without an account.
private final class CancellingIdTokenProvider: IOSIdTokenProviding, @unchecked Sendable {
    func idToken(nonce: String) async throws -> String {
        throw GoogleIdTokenProvider.ProviderError.cancelled
    }
}

/// The in-memory credential store: one session per backend key, the same rule
/// the Keychain store follows, without touching the Keychain.
private final class InMemoryAccountSessionStore: IOSAccountSessionStore, @unchecked Sendable {
    private let lock = NSLock()
    private var sessions: [String: IOSStoredSession] = [:]

    func read(backendKey: String) throws -> IOSStoredSession? {
        lock.lock()
        defer { lock.unlock() }
        return sessions[backendKey]
    }

    func write(backendKey: String, session: IOSStoredSession) throws {
        lock.lock()
        defer { lock.unlock() }
        sessions[backendKey] = session
    }

    func clear(backendKey: String) throws {
        lock.lock()
        defer { lock.unlock() }
        sessions[backendKey] = nil
    }
}