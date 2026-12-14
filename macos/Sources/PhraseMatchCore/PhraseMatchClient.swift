import Foundation

/// Typed failures of the PhraseMatch HTTP and SSE contract.
///
/// The contract distinguishes errors that happen before a stream starts
/// (HTTP statuses with the `{code,message,retryable}` envelope), conflicts
/// during a card save, and streams that die before their terminal event.
/// Each is exposed as a distinct case so views can react without inspecting
/// strings.
public enum PhraseMatchClientError: Error, Equatable, Sendable {
    /// The configured base URL is not a loopback http(s) URL, or carries a
    /// query or fragment that endpoint paths would otherwise inherit.
    case invalidBaseURL(String)
    /// A history `limit` outside the contract range 1...100.
    case invalidLimit(Int)
    /// The card PUT body is over the contract's 32 KiB request cap, so the
    /// client refuses it instead of sending a body the backend rejects with
    /// `413 payload_too_large` before decoding (see
    /// `PhraseMatchClient.maxRequestBodyBytes`). `byteCount` is the length of
    /// the exact body the PUT would have sent.
    case requestBodyTooLarge(byteCount: Int, limit: Int)
    /// A non-success HTTP status. `error` is the decoded `{code,message,
    /// retryable}` envelope when the body carried one.
    case http(status: Int, error: ErrorEnvelope?)
    /// A card PUT hit a stale revision (412). `current` is the card
    /// re-read (without reusing a cached response) after the conflict, or
    /// nil when that re-read itself failed. The conflict is typed either
    /// way so the editor can keep the user's draft and reload deliberately
    /// (plan §5.5).
    case conflict(current: CardEnvelope?)
    /// A card response carried no `ETag` header.
    case missingETag
    /// The lookup stream ended (EOF or broken transport) before its
    /// terminal event: an interrupted lookup.
    case interruptedStream
    /// An SSE frame for a known event could not be decoded.
    case malformedEvent(ServerEventError)
    /// A `200` response whose content type is not `text/event-stream`.
    case unexpectedContentType(String)
    /// A success body could not be decoded into the contract type.
    case invalidResponse(String)
    /// A transport-level failure; carries the underlying description.
    case transport(String)
    /// The twelve-second resource deadline elapsed.
    case timeout
}

/// Rejects every HTTP redirect so a request stays on the configured
/// loopback origin (plan §2: no cross-origin access). Used for both the
/// JSON calls and the lookup stream: the task then completes with the 3xx
/// response and the caller surfaces it as a typed HTTP error.
///
/// Tests may construct the delegate with `rejectsRedirects: false` to hand
/// the redirect back and let the session follow it — the control that proves
/// the rejection assertion is not vacuous.
final class RedirectRejectingDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let rejectsRedirects: Bool

    init(rejectsRedirects: Bool) {
        self.rejectsRedirects = rejectsRedirects
        super.init()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(rejectsRedirects ? nil : request)
    }
}

/// The event sequence returned by `lookup(phrase:)`.
///
/// A thin `AsyncSequence` wrapper around the `AsyncThrowingStream` that
/// carries the events. Its iterator checks cancellation at every boundary —
/// before suspending, on the value path, and on the throwing path: the
/// stream's own iterator hands already-buffered elements *and* retained
/// failures to a cancelled consumer without re-checking cancellation (the
/// buffered fast path never suspends), so a superseded lookup could
/// otherwise still deliver a queued `preview` or `complete`, or rethrow a
/// queued `.interruptedStream`, to a caller that has moved on. A cancelled
/// consumer ends the lookup quietly at the next boundary instead.
public struct LookupStream: AsyncSequence, Sendable {
    public typealias Element = ServerEvent

    private let stream: AsyncThrowingStream<ServerEvent, any Error>
    private let continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation

    /// Wrap the stream built by `build`. The build closure runs synchronously
    /// during initialization, so the continuation is captured before the
    /// wrapper escapes.
    init(_ build: (AsyncThrowingStream<ServerEvent, any Error>.Continuation) -> Void) {
        var captured: AsyncThrowingStream<ServerEvent, any Error>.Continuation!
        stream = AsyncThrowingStream { continuation in
            captured = continuation
            build(continuation)
        }
        continuation = captured
    }

    public func makeAsyncIterator() -> Iterator {
        Iterator(stream: stream, continuation: continuation)
    }

    /// The iterator: drops events *and* failures that were queued across a
    /// cancellation and ends the lookup quietly instead of delivering them.
    public struct Iterator: AsyncIteratorProtocol {
        private let continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
        private var base: AsyncThrowingStream<ServerEvent, any Error>.AsyncIterator

        init(stream: AsyncThrowingStream<ServerEvent, any Error>,
             continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation) {
            self.continuation = continuation
            self.base = stream.makeAsyncIterator()
        }

        public mutating func next() async throws -> Element? {
            // Cancellation wins over anything queued — value *or* failure —
            // and the check must run before suspending: a failure buffered
            // while the consumer was paused (a stream that died before its
            // terminal event, say) is retained by the runtime and rethrown
            // by `base.next()` without consulting `Task.isCancelled`.
            guard !Task.isCancelled else {
                continuation.finish()
                return nil
            }
            do {
                guard let event = try await base.next() else { return nil }
                // The consumer moved on while this event sat in the buffer:
                // drop it and finish the stream — which cancels the network
                // task — rather than deliver a stale event.
                guard !Task.isCancelled else {
                    continuation.finish()
                    return nil
                }
                return event
            } catch {
                // The same guard applies to the throwing path: a queued
                // failure must not outrank a cancellation that arrived while
                // the consumer was paused. The failure has already finished
                // the stream (that is the only way `base.next()` throws), so
                // ending the iteration here needs no further teardown.
                guard !Task.isCancelled else { return nil }
                throw error
            }
        }
    }
}

/// The typed client for the PhraseMatch loopback API (plan §4).
///
/// - Base URL defaults to `http://127.0.0.1:8080` and accepts a validated
///   loopback `PHRASEMATCH_BASE_URL` override.
/// - Every request carries the twelve-second resource deadline, whatever
///   session the client was constructed with.
/// - `lookup(phrase:)` streams semantic events as they arrive using
///   `URLSession.bytes(for:delegate:)`; cancelling the stream cancels the
///   network task, and a terminal event ends delivery.
public struct PhraseMatchClient: Sendable {
    /// Default loopback base URL.
    public static let defaultBaseURLString = "http://127.0.0.1:8080"

    /// Per-request deadline for every resource (plan §6: twelve seconds
    /// for the client, against a ten-second server stream budget).
    public static let resourceDeadline: TimeInterval = 12

    /// Environment override for the backend base URL. Must resolve to a
    /// loopback http(s) URL.
    public static let baseURLEnvironmentKey = "PHRASEMATCH_BASE_URL"

    /// The cache policy every *current card* read carries (T-014 review
    /// round 2 MUST_FIX 1): the editor open, the explicit conflict reload,
    /// the history selection, and the automatic post-conflict re-read all
    /// fetch `GET /cards/{id}`, and a locally cached response could serve a
    /// revision that is no longer stored — the editor would edit, and the
    /// conflict review would show, a stale card.
    static let currentCardCachePolicy: URLRequest.CachePolicy =
        .reloadIgnoringLocalCacheData

    /// The contract's request-body cap (plan §4: "cap request bodies at 32
    /// KiB before decoding"), mirrored from the backend's
    /// `CardController.MAX_BODY_BYTES`.
    ///
    /// The unit is *bytes of the body*, which is not the unit of any field
    /// limit: the schema and the backend count Unicode code points, so a
    /// draft whose every field sits at its own cap can still encode to more
    /// than 32 KiB whenever the text is multibyte (Cyrillic is 2 bytes per
    /// code point, emoji 4). `saveCard` therefore measures the exact JSON
    /// body before sending it.
    static let maxRequestBodyBytes = 32 * 1024

    /// The validated backend base URL.
    public let baseURL: URL

    private let session: URLSession
    private let redirectRejector: RedirectRejectingDelegate
    /// The deadline enforced client-side for every request, whatever session
    /// carries it (see `withResourceDeadline`).
    private let resourceDeadline: TimeInterval

    /// Create a client.
    ///
    /// - Parameters:
    ///   - baseURLString: explicit base URL; when nil, the validated
    ///     `PHRASEMATCH_BASE_URL` environment override is used, falling back
    ///     to `http://127.0.0.1:8080`.
    ///   - session: an injected session (tests register mock protocols);
    ///     a fresh session with the resource deadline is built otherwise.
    public init(baseURLString: String? = nil, session: URLSession? = nil) throws {
        try self.init(baseURLString: baseURLString,
                      session: session,
                      resourceDeadline: PhraseMatchClient.resourceDeadline)
    }

    /// Test-facing initializer: the shortened resource deadline and the
    /// redirect policy stay internal to the module,
    /// so the public API cannot be handed values such as `.infinity` that
    /// would trap during conversion to the timer's nanoseconds, nor silently
    /// widen the loopback-only redirect policy.
    ///
    /// - Parameter resourceDeadline: the per-request deadline. It is enforced
    ///   client-side for every session — Foundation's `timeoutInterval`
    ///   measures idle time only, so a stream that keeps trickling data
    ///   would otherwise run past it.
    /// - Parameter rejectsRedirects: when false (tests only), the session
    ///   follows redirects; the control that the rejection is observable.
    init(baseURLString: String? = nil,
         session: URLSession? = nil,
         resourceDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
         rejectsRedirects: Bool = true) throws {
        let raw = baseURLString
            ?? ProcessInfo.processInfo.environment[Self.baseURLEnvironmentKey]
            ?? Self.defaultBaseURLString
        self.baseURL = try Self.validatedBaseURL(raw)
        self.resourceDeadline = resourceDeadline
        self.redirectRejector = RedirectRejectingDelegate(rejectsRedirects: rejectsRedirects)
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.default
            configuration.timeoutIntervalForRequest = resourceDeadline
            configuration.timeoutIntervalForResource = resourceDeadline
            self.session = URLSession(configuration: configuration)
        }
    }

    /// Validate a base URL: absolute, http(s), loopback only, and free of
    /// query or fragment (endpoint paths are built through `URLComponents`
    /// and must not land inside an inherited query or fragment). The
    /// service binds to `127.0.0.1` and there is no cross-origin access
    /// (plan §2), so a non-loopback override is a configuration error.
    public static func validatedBaseURL(_ raw: String) throws -> URL {
        guard let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(),
              ["http", "https"].contains(scheme),
              let host = url.host.map({ $0.lowercased() }),
              ["127.0.0.1", "::1", "[::1]", "localhost"].contains(host),
              url.query == nil,
              url.fragment == nil
        else {
            throw PhraseMatchClientError.invalidBaseURL(raw)
        }
        return url
    }

    // MARK: - Card GET

    /// `GET /cards/{id}`: returns the card with its strong ETag.
    ///
    /// The read bypasses the local HTTP cache
    /// (`currentCardCachePolicy`, T-014 review round 2 MUST_FIX 1): the
    /// editor open, the explicit conflict reload, and the history
    /// selection all go through this fetch, and a cached response could
    /// hand the editor a revision that is no longer stored.
    public func fetchCard(id: UUID) async throws -> FetchedCard {
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.cachePolicy = Self.currentCardCachePolicy
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            throw httpError(status: http.statusCode, body: data)
        }
        return try FetchedCard(
            card: decode(CardEnvelope.self, from: data),
            etag: try requireETag(http)
        )
    }

    // MARK: - History GET

    /// `GET /history?limit=<n>&before=<id>`: one page of lookup history.
    ///
    /// `before` is an exclusive cursor and stays a decimal string (the
    /// contract keeps bigint precision for JavaScript); `limit` defaults to
    /// 20 and must sit in 1...100.
    public func fetchHistory(limit: Int? = nil, before: String? = nil) async throws -> HistoryPage {
        let effectiveLimit = limit ?? 20
        guard (1...100).contains(effectiveLimit) else {
            throw PhraseMatchClientError.invalidLimit(effectiveLimit)
        }
        var query = [URLQueryItem(name: "limit", value: String(effectiveLimit))]
        if let before, !before.isEmpty {
            query.append(URLQueryItem(name: "before", value: before))
        }
        var request = URLRequest(url: historyURL(query: query))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            throw httpError(status: http.statusCode, body: data)
        }
        return try decode(HistoryPage.self, from: data)
    }

    // MARK: - Card PUT

    /// `PUT /cards/{id}` with the complete content and the exact strong
    /// `If-Match: "<revision>"` precondition.
    ///
    /// On a stale revision (412) the current card is re-read — without
    /// reusing a cached response — and the typed `.conflict` is thrown
    /// either way: with the re-read card when it is available, or with
    /// `nil` when the re-read itself fails, so the editor can still surface
    /// the conflict and keep the user's draft (plan §5.5).
    ///
    /// The exact body is measured against the 32 KiB request cap first: the
    /// backend enforces that cap on the raw bytes *before* decoding and
    /// before the `If-Match` precondition, so an oversized body earns a
    /// `413` whatever the revision is and can never be saved as submitted.
    /// Refusing it here issues no request and leaves the draft untouched.
    public func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        let body = try WireCoding.makeEncoder().encode(content)
        guard body.count <= Self.maxRequestBodyBytes else {
            throw PhraseMatchClientError.requestBodyTooLarge(
                byteCount: body.count, limit: Self.maxRequestBodyBytes
            )
        }
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "PUT"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        // Strong ETag: quoted revision, never a weak `W/` validator.
        request.setValue("\"\(revision)\"", forHTTPHeaderField: "If-Match")
        request.httpBody = body
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            if http.statusCode == 412 {
                // Re-read the current card on conflict (plan §4/§5.5); a
                // failed re-read still yields the typed conflict. Cancellation
                // of the re-read is *not* a failed re-read: it propagates so
                // a cancelled save is not masked as `.conflict(current: nil)`.
                let current = try await latestCardAfterConflict(id: id)
                throw PhraseMatchClientError.conflict(current: current)
            }
            throw httpError(status: http.statusCode, body: data)
        }
        return try FetchedCard(
            card: decode(CardEnvelope.self, from: data),
            etag: try requireETag(http)
        )
    }

    /// The card as stored right now, after a 412 conflict. The re-read must
    /// not be served from cache, and any failure (transport, status, or
    /// decoding) yields nil: the caller still throws the typed conflict.
    /// Cancellation is the exception — it propagates instead of masquerading
    /// as a failed re-read.
    private func latestCardAfterConflict(id: UUID) async throws -> CardEnvelope? {
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.cachePolicy = Self.currentCardCachePolicy
        do {
            let (data, http) = try await send(request)
            guard (200..<300).contains(http.statusCode) else { return nil }
            return try decode(CardEnvelope.self, from: data)
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch {
            return nil
        }
    }

    // MARK: - Lookup stream

    /// `POST /lookups`: run a lookup and stream its semantic events as they
    /// arrive, without waiting for the response to finish.
    ///
    /// Delivery rules from the contract (plan §4):
    /// - Events are yielded as frames complete: `accepted`, at most one
    ///   provisional `preview`, then exactly one terminal `complete` or
    ///   `lookup_error`. Unknown event names are ignored for forward
    ///   compatibility.
    /// - A stream that ends before its terminal event — EOF, a broken
    ///   transport, or an unterminated trailing frame — throws
    ///   `.interruptedStream`.
    /// - Deadline expiry throws `.timeout`; consumer cancellation is quiet.
    /// - Cancelling the consumer (or the stream) cancels the network task;
    ///   reaching the terminal event also cancels it, so superseded or
    ///   dismissed lookups stop delivering and stop consuming a slot. Events
    ///   already queued at cancellation time are dropped, not delivered
    ///   (see `LookupStream`).
    public func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            let task = Task {
                do {
                    // The resource deadline holds for the whole stream on
                    // every session: an idle-timeout-only Foundation setup
                    // would never cut off a stream that keeps delivering
                    // data.
                    try await withResourceDeadline {
                        try await self.runLookup(phrase: phrase, continuation: continuation)
                    }
                } catch is CancellationError {
                    // The consumer went away: cancellation is not a failure.
                    continuation.finish()
                } catch let error as URLError where error.code == .cancelled {
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            // Forward cancellation to the network task, whatever ends the
            // stream first.
            continuation.onTermination = { _ in
                task.cancel()
            }
        }
    }

    /// The resource deadline as a client-side race, for every session the
    /// client was constructed with.
    ///
    /// Foundation only enforces `URLRequest.timeoutInterval` (and
    /// `URLSessionConfiguration.timeoutIntervalForRequest`) as *idle*
    /// timeouts — they reset whenever data arrives — and an injected session
    /// may carry no `timeoutIntervalForResource` at all. Racing the work
    /// against a timer enforces the contract deadline regardless: when it
    /// expires, the work task is cancelled — which tears down the underlying
    /// transport — and `.timeout` is thrown.
    private func withResourceDeadline<T: Sendable>(
        _ work: @Sendable @escaping () async throws -> T
    ) async throws -> T {
        // Clamp before converting: a value outside the representable range
        // (negative, NaN, `.infinity`) would otherwise trap the `UInt64`
        // conversion.
        let seconds = min(max(0, resourceDeadline), Double(UInt32.max))
        let nanoseconds = UInt64(seconds * 1_000_000_000)
        return try await withThrowingTaskGroup(of: DeadlineRace<T>.self) { group in
            group.addTask {
                .finished(try await work())
            }
            group.addTask {
                // The sleep's cancellation must propagate, not be swallowed:
                // when the caller cancels an in-flight request, the timer
                // wakes with `CancellationError` and has to lose the race
                // against the cancelled work as *cancellation* — reporting
                // `.deadlineExceeded` here would turn a cancelled request
                // into a spurious `.timeout`. When the work finishes first,
                // `cancelAll()` stops this timer
                // and its (unread) `CancellationError` is discarded with it.
                try await Task.sleep(nanoseconds: nanoseconds)
                return .deadlineExceeded
            }
            // Both child tasks are always pending at this point, so `next()`
            // yields a result rather than nil; a child that throws (only the
            // cancellation path) rethrows here and propagates to the caller.
            let first = try await group.next()!
            // The loser is cancelled: on expiry this tears down the transfer;
            // on completion it stops the timer.
            group.cancelAll()
            switch first {
            case .finished(let value):
                return value
            case .deadlineExceeded:
                throw PhraseMatchClientError.timeout
            }
        }
    }

    private enum DeadlineRace<T: Sendable>: Sendable {
        case finished(T)
        case deadlineExceeded
    }

    private func runLookup(
        phrase: String,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
    ) async throws {
        var request = URLRequest(url: url(path: "/api/v1/lookups"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        request.httpBody = try WireCoding.makeEncoder().encode(LookupRequest(phrase: phrase))
        request.timeoutInterval = resourceDeadline

        let bytes: URLSession.AsyncBytes
        let response: URLResponse
        do {
            (bytes, response) = try await session.bytes(for: request, delegate: redirectRejector)
        } catch {
            // The stream never started: a transport failure is typed as
            // such, deadline expiry as `.timeout`.
            throw mapLookupFailure(error, streamStarted: false)
        }
        // Release the transfer on every exit path — terminal event, typed
        // error, cancellation, deadline, or broken transport — by cancelling
        // the task behind the byte stream directly, even while the response
        // is still open.
        defer { bytes.task.cancel() }

        do {
            try await consumeLookup(bytes: bytes, response: response, continuation: continuation)
        } catch {
            // After the headers arrived, a broken stream before the
            // terminal event is an interrupted lookup.
            throw mapLookupFailure(error, streamStarted: true)
        }
    }

    /// Consume a 200 event-stream response: deliver frames as they complete,
    /// finish on the terminal event, and treat anything else as interrupted.
    private func consumeLookup(
        bytes: URLSession.AsyncBytes,
        response: URLResponse,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
    ) async throws {
        guard let http = response as? HTTPURLResponse else {
            throw PhraseMatchClientError.transport("lookup response has no HTTP header block")
        }

        guard http.statusCode == 200 else {
            // Errors before the stream start carry the JSON envelope (plan
            // §4). Drain the body, capped, and surface it typed.
            var body = Data()
            for try await byte in bytes {
                body.append(byte)
                if body.count > 64 * 1024 { break }
            }
            throw httpError(status: http.statusCode, body: body)
        }
        guard let contentType = http.value(forHTTPHeaderField: "Content-Type"),
              contentType.contains("text/event-stream") else {
            throw PhraseMatchClientError.unexpectedContentType(
                http.value(forHTTPHeaderField: "Content-Type") ?? "none"
            )
        }

        var parser = SSEParser()
        var sawTerminal = false
        frameLoop: for try await byte in bytes {
            for frame in parser.feed([byte]) {
                guard case .decoded(let event) = try decodeFrame(frame) else { continue }
                continuation.yield(event)
                if event.isTerminal {
                    sawTerminal = true
                    continuation.finish()
                    break frameLoop
                }
            }
        }
        // EOF: per the SSE framing algorithm a frame is dispatched only on
        // its terminating blank line, so an unterminated trailing frame is
        // discarded (not flushed). Anything short of a terminal event is an
        // interrupted lookup.
        parser.finish()
        guard sawTerminal else {
            throw PhraseMatchClientError.interruptedStream
        }
    }

    /// Map a lookup failure onto the typed contract errors. Consumer
    /// cancellation stays a `CancellationError` (quiet); deadline expiry
    /// becomes `.timeout`; a broken stream after the response started
    /// becomes `.interruptedStream`; a failure before it stays transport.
    /// Errors that are already part of the typed contract pass through.
    private func mapLookupFailure(_ error: any Error, streamStarted: Bool) -> any Error {
        if let clientError = error as? PhraseMatchClientError {
            return clientError
        }
        if error is CancellationError {
            return error
        }
        if let urlError = error as? URLError {
            switch urlError.code {
            case .cancelled:
                return CancellationError()
            case .timedOut:
                return PhraseMatchClientError.timeout
            default:
                break
            }
        }
        if streamStarted {
            return PhraseMatchClientError.interruptedStream
        }
        if let urlError = error as? URLError {
            return PhraseMatchClientError.transport(urlError.localizedDescription)
        }
        return PhraseMatchClientError.transport(String(describing: error))
    }

    private enum FrameDelivery {
        case decoded(ServerEvent)
        case ignored
    }

    /// Decode one frame. Unknown event names are ignored for forward
    /// compatibility; undecodable data for a known event is a typed error.
    private func decodeFrame(_ frame: SSEFrame) throws -> FrameDelivery {
        do {
            let event = try ServerEvent(frame: frame)
            // Plan §4: unknown event names may be ignored for forward
            // compatibility, so they never reach the view layer.
            if case .unknown = event { return .ignored }
            return .decoded(event)
        } catch let error as ServerEventError {
            // A keep-alive style blank frame ("message" with no data) is
            // ignored rather than fatal.
            if error.eventName == "message" && frame.data.isEmpty { return .ignored }
            throw PhraseMatchClientError.malformedEvent(error)
        }
    }

    // MARK: - Helpers

    /// Build an endpoint URL from the base URL through `URLComponents`, so
    /// the contract path is always a path — never inherited query or
    /// fragment content of an accepted override.
    private func url(path: String, query: [URLQueryItem] = []) -> URL {
        var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
            ?? URLComponents(string: baseURL.absoluteString)
        var basePath = components?.path ?? ""
        while basePath.hasSuffix("/") { basePath.removeLast() }
        components?.path = basePath + path
        if !query.isEmpty {
            components?.queryItems = query
        }
        guard let url = components?.url else {
            // `path` and the base are static contract constants; a failure
            // here is a programming error.
            return URL(fileURLWithPath: baseURL.absoluteString + path)
        }
        return url
    }

    private func cardURL(_ id: UUID) -> URL {
        url(path: "/api/v1/cards/\(id.uuidString.lowercased())")
    }

    private func historyURL(query: [URLQueryItem]) -> URL {
        url(path: "/api/v1/history", query: query)
    }

    private func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        // The resource deadline holds on every construction path, including
        // an injected session whose configuration carries no timeout.
        var prepared = request
        prepared.timeoutInterval = resourceDeadline
        let request = prepared
        return try await withResourceDeadline {
            try await self.performSend(request)
        }
    }

    private func performSend(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do {
            let (data, response) = try await session.data(for: request, delegate: redirectRejector)
            guard let http = response as? HTTPURLResponse else {
                throw PhraseMatchClientError.transport("response has no HTTP header block")
            }
            return (data, http)
        } catch let error as PhraseMatchClientError {
            throw error
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch let error as URLError {
            throw transportError(error)
        } catch {
            throw PhraseMatchClientError.transport(String(describing: error))
        }
    }

    private func transportError(_ error: URLError) -> PhraseMatchClientError {
        if error.code == .timedOut { return .timeout }
        return .transport(error.localizedDescription)
    }

    private func httpError(status: Int, body: Data) -> PhraseMatchClientError {
        let envelope = try? WireCoding.makeDecoder().decode(ErrorEnvelope.self, from: body)
        return .http(status: status, error: envelope)
    }

    private func decode<T: Decodable & Sendable>(_ type: T.Type, from data: Data) throws -> T {
        do {
            return try WireCoding.makeDecoder().decode(type, from: data)
        } catch {
            throw PhraseMatchClientError.invalidResponse("undecodable \(type): \(error)")
        }
    }

    private func requireETag(_ http: HTTPURLResponse) throws -> String {
        guard let etag = http.value(forHTTPHeaderField: "ETag"), !etag.isEmpty else {
            throw PhraseMatchClientError.missingETag
        }
        return etag
    }
}
