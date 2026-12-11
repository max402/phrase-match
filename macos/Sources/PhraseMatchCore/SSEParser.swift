import Foundation

/// One completed SSE frame: an event name and its (joined) data lines.
///
/// The contract frames every event as `event: <name>` plus one `data: <JSON>`
/// line followed by a blank line; the parser also tolerates the general SSE
/// rule of multiple `data:` lines per frame (joined with newlines).
public struct SSEFrame: Sendable, Equatable {
    public var event: String
    public var data: String

    public init(event: String, data: String) {
        self.event = event
        self.data = data
    }
}

/// Incremental server-sent-events parser over raw response bytes.
///
/// Properties required by the contract (plan §4) and exercised by
/// `SSEParserTests`:
/// - Arbitrary byte chunking, including multibyte UTF-8 characters split
///   across feeds: bytes are buffered until a complete line arrives, then
///   decoded as UTF-8.
/// - LF and CRLF line endings, including a CRLF delimiter split across two
///   feeds (a trailing CR with no LF stays pending until the next byte).
/// - `:` comment lines are ignored anywhere.
/// - A frame is dispatched on the blank line that terminates it; `finish()`
///   flushes a pending frame at EOF so a caller can distinguish "frame
///   completed" from "stream ended mid-frame" (an interrupted lookup).
public struct SSEParser: Sendable {
    private static let lineFeed: UInt8 = 0x0A
    private static let carriageReturn: UInt8 = 0x0D

    private var pendingBytes: [UInt8] = []
    private var eventName: String?
    private var dataLines: [String] = []
    private var hasPendingFrame = false

    public init() {}

    /// True when no bytes and no partial frame are buffered: the parser has
    /// seen neither an unterminated line nor a frame awaiting its blank line.
    public var isIdle: Bool {
        pendingBytes.isEmpty && !hasPendingFrame
    }

    /// Feed raw bytes from the response body. Returns every frame completed
    /// by a blank line during this feed. Safe to call with any chunking.
    public mutating func feed(_ bytes: [UInt8]) -> [SSEFrame] {
        pendingBytes.append(contentsOf: bytes)
        var frames: [SSEFrame] = []
        while let lineEnd = pendingBytes.firstIndex(of: Self.lineFeed) {
            var lineBytes = Array(pendingBytes[..<lineEnd])
            pendingBytes.removeFirst(lineEnd + 1)
            // Strip the CR of a CRLF terminator. A lone CR at the end of the
            // buffer (CRLF split across feeds) stays pending: it is only ever
            // stripped once its LF has arrived.
            if lineBytes.last == Self.carriageReturn {
                lineBytes.removeLast()
            }
            if let frame = consumeLine(String(decoding: lineBytes, as: UTF8.self)) {
                frames.append(frame)
            }
        }
        return frames
    }

    /// Signal EOF. Flushes a pending frame if the stream ended without the
    /// closing blank line; otherwise returns no frames. Callers treat a
    /// stream that ends before its terminal event as interrupted.
    public mutating func finish() -> [SSEFrame] {
        guard hasPendingFrame else { return [] }
        let frame = takePendingFrame()
        return [frame]
    }

    // MARK: - Private

    private mutating func consumeLine(_ line: String) -> SSEFrame? {
        if line.isEmpty {
            guard hasPendingFrame else { return nil }
            return takePendingFrame()
        }
        // SSE comment: a line starting with a colon. Ignored anywhere.
        guard !line.hasPrefix(":") else { return nil }

        let name: String
        var value: String
        if let colon = line.firstIndex(of: ":") {
            name = String(line[..<colon])
            value = String(line[line.index(after: colon)...])
            // Per the SSE specification, strip exactly one leading space
            // from the field value ("event: accepted" -> "accepted").
            if value.hasPrefix(" ") {
                value.removeFirst()
            }
        } else {
            // A field with no colon has an empty value.
            name = line
            value = ""
        }

        hasPendingFrame = true
        switch name {
        case "event":
            eventName = value
        case "data":
            dataLines.append(value)
        default:
            // `id`, `retry`, and unknown fields are not part of the contract;
            // ignoring them keeps the parser forward compatible.
            break
        }
        return nil
    }

    private mutating func takePendingFrame() -> SSEFrame {
        let frame = SSEFrame(
            event: eventName ?? "message",
            data: dataLines.joined(separator: "\n")
        )
        eventName = nil
        dataLines = []
        hasPendingFrame = false
        return frame
    }
}