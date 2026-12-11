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
///   decoded as UTF-8. Each fed byte is scanned for a line terminator at
///   most once, so a long frame stays linear to parse.
/// - LF and CRLF line endings, including a CRLF delimiter split across two
///   feeds (a trailing CR with no LF stays pending until the next byte).
/// - `:` comment lines are ignored anywhere.
/// - A frame is dispatched only on the blank line that terminates it. Per
///   the SSE framing algorithm, `finish()` (EOF) discards a pending frame
///   whose blank line never arrived; it does not flush one.
public struct SSEParser: Sendable {
    private static let lineFeed: UInt8 = 0x0A
    private static let carriageReturn: UInt8 = 0x0D

    private var buffer: [UInt8] = []
    /// Start of the current (possibly partial) line within `buffer`.
    private var lineStart: Int = 0
    /// Index into `buffer` where the next line-terminator scan resumes.
    /// Bytes before it were already scanned, so every fed byte is examined
    /// at most once, whatever the chunking.
    private var scanFrom: Int = 0
    private var eventName: String?
    private var dataLines: [String] = []
    private var frameOpen = false

    /// Consumed-prefix length that triggers compaction of `buffer`.
    private static let compactThreshold = 8192

    public init() {}

    /// True when no unprocessed bytes and no partial frame are buffered:
    /// the parser has seen neither an unterminated line nor a frame awaiting
    /// its blank line. Consumed bytes still parked in front of `lineStart`
    /// (until compaction) do not make the parser busy.
    public var isIdle: Bool {
        lineStart == buffer.count && !frameOpen
    }

    /// True when a partial frame (fields seen, blank line not yet) is
    /// buffered. After `finish()` such a frame is discarded, not delivered.
    public var hasPendingFrame: Bool {
        frameOpen
    }

    /// Feed raw bytes from the response body. Returns every frame completed
    /// by a blank line during this feed. Safe to call with any chunking.
    public mutating func feed(_ bytes: [UInt8]) -> [SSEFrame] {
        buffer.append(contentsOf: bytes)
        var frames: [SSEFrame] = []
        while scanFrom < buffer.count {
            guard let lineEnd = buffer[scanFrom...].firstIndex(of: Self.lineFeed) else {
                // No terminator yet. Remember how far the scan reached so
                // the next feed examines only the newly appended bytes.
                scanFrom = buffer.count
                break
            }
            var lineBytes = Array(buffer[lineStart..<lineEnd])
            lineStart = lineEnd + 1
            scanFrom = lineEnd + 1
            // Strip the CR of a CRLF terminator. A lone CR at the end of the
            // buffer (CRLF split across feeds) stays buffered: it is only
            // ever stripped once its LF has arrived.
            if lineBytes.last == Self.carriageReturn {
                lineBytes.removeLast()
            }
            if let frame = consumeLine(String(decoding: lineBytes, as: UTF8.self)) {
                frames.append(frame)
            }
            // Drop the consumed prefix so a long stream does not grow the
            // buffer without bound.
            if lineStart >= Self.compactThreshold {
                buffer.removeFirst(lineStart)
                scanFrom -= lineStart
                lineStart = 0
            }
        }
        return frames
    }

    /// Signal EOF. Per the SSE framing algorithm a frame is dispatched only
    /// on the blank line that terminates it, so a trailing frame missing
    /// that blank line is discarded, not flushed. Callers treat a stream
    /// that ends before its terminal event as interrupted.
    public mutating func finish() {
        buffer = []
        lineStart = 0
        scanFrom = 0
        eventName = nil
        dataLines = []
        frameOpen = false
    }

    // MARK: - Private

    private mutating func consumeLine(_ line: String) -> SSEFrame? {
        if line.isEmpty {
            guard frameOpen else { return nil }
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

        frameOpen = true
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
        frameOpen = false
        return frame
    }
}
