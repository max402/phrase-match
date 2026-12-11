import Foundation

/// Typed models for the PhraseMatch HTTP and SSE contract.
///
/// The wire format is defined in `docs/plan/poc-plan.md` §3–§4 and the shared
/// fixtures in `contract/fixtures/wire/`. Field names are camelCase and match
/// the contract exactly, so `Codable` synthesis needs no key mapping.
///
/// Conventions from the contract and the T-003 architect notes:
/// - Card IDs are UUID strings; history IDs and cursors stay decimal strings
///   so bigint precision survives (values above 2^53 must not round-trip
///   through a floating-point type).
/// - UTC timestamps are accepted with whole and fractional seconds.
/// - Provenance is `{origin:"seed"}` or `{origin:"generated", provider,
///   model, promptVersion}`.

/// Lenient RFC 3339 UTC timestamp handling: whole seconds and fractional
/// seconds are both accepted; encoding always emits fractional seconds.
public enum WireDate {
    // ISO8601DateFormatter is not marked Sendable, but once configured at
    // init it is only read afterwards, and Foundation documents formatters
    // as thread-safe when not mutated.
    private nonisolated(unsafe) static let fractionalFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter
    }()

    private nonisolated(unsafe) static let wholeSecondsFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        return formatter
    }()

    /// Parse an RFC 3339 UTC timestamp with or without fractional seconds.
    public static func parse(_ text: String) -> Date? {
        fractionalFormatter.date(from: text) ?? wholeSecondsFormatter.date(from: text)
    }

    /// Format a date as an RFC 3339 UTC timestamp with fractional seconds.
    public static func format(_ date: Date) -> String {
        fractionalFormatter.string(from: date)
    }
}

/// Shared JSON coding configuration for the contract: lenient timestamp
/// decoding (whole and fractional seconds) and fractional-second encoding.
public enum WireCoding {
    public static func makeDecoder() -> JSONDecoder {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            let container = try decoder.singleValueContainer()
            let text = try container.decode(String.self)
            guard let date = WireDate.parse(text) else {
                throw DecodingError.dataCorrupted(
                    DecodingError.Context(
                        codingPath: decoder.codingPath,
                        debugDescription: "Not an RFC 3339 UTC timestamp: \(text)"
                    ))
            }
            return date
        }
        return decoder
    }

    public static func makeEncoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .custom { date, encoder in
            var container = encoder.singleValueContainer()
            try container.encode(WireDate.format(date))
        }
        return encoder
    }
}

/// `{origin:"seed"}` or `{origin:"generated", provider, model, promptVersion}`.
public struct CardProvenance: Codable, Sendable, Equatable {
    public enum Origin: String, Codable, Sendable {
        case seed
        case generated
    }

    public var origin: Origin
    public var provider: String?
    public var model: String?
    public var promptVersion: String?

    public init(origin: Origin, provider: String? = nil, model: String? = nil,
                promptVersion: String? = nil) {
        self.origin = origin
        self.provider = provider
        self.model = model
        self.promptVersion = promptVersion
    }
}

/// The immutable `{phrase, language}` source of a card.
public struct CardSource: Codable, Sendable, Equatable {
    public var phrase: String
    public var language: String

    public init(phrase: String, language: String) {
        self.phrase = phrase
        self.language = language
    }
}

/// One ranked equivalent: position in the list is the rank.
public struct CardVariant: Codable, Sendable, Equatable {
    public var phrase: String
    public var register: String
    public var closenessNote: String
    public var example: String

    public init(phrase: String, register: String, closenessNote: String, example: String) {
        self.phrase = phrase
        self.register = register
        self.closenessNote = closenessNote
        self.example = example
    }
}

/// A phrase to avoid for a target, with the reason.
public struct CardWarning: Codable, Sendable, Equatable {
    public var phrase: String
    public var note: String

    public init(phrase: String, note: String) {
        self.phrase = phrase
        self.note = note
    }
}

/// One target language block (`de` first, then `en`).
public struct CardTarget: Codable, Sendable, Equatable {
    public var language: String
    public var variants: [CardVariant]
    public var warnings: [CardWarning]

    public init(language: String, variants: [CardVariant], warnings: [CardWarning]) {
        self.language = language
        self.variants = variants
        self.warnings = warnings
    }
}

/// Origin treatment: `imagery` versus `unknown`, with an explanatory note.
public struct CardOrigin: Codable, Sendable, Equatable {
    public var status: String
    public var note: String

    public init(status: String, note: String) {
        self.status = status
        self.note = note
    }
}

/// `CardContent` per `contract/card-content.schema.json`: the shape used for
/// provider final output, persisted content, and PUT bodies.
public struct CardContent: Codable, Sendable, Equatable {
    public var source: CardSource
    public var meaning: String
    public var targets: [CardTarget]
    public var usageNotes: [String]
    public var origin: CardOrigin

    public init(source: CardSource, meaning: String, targets: [CardTarget],
                usageNotes: [String], origin: CardOrigin) {
        self.source = source
        self.meaning = meaning
        self.targets = targets
        self.usageNotes = usageNotes
        self.origin = origin
    }
}

/// The `Card` envelope on the wire: `{id, revision, updatedAt, provenance,
/// content}`. `id` is a UUID string; `updatedAt` is RFC 3339 UTC with whole
/// or fractional seconds.
public struct CardEnvelope: Codable, Sendable, Equatable {
    public var id: UUID
    public var revision: Int
    public var updatedAt: Date
    public var provenance: CardProvenance
    public var content: CardContent

    public init(id: UUID, revision: Int, updatedAt: Date,
                provenance: CardProvenance, content: CardContent) {
        self.id = id
        self.revision = revision
        self.updatedAt = updatedAt
        self.provenance = provenance
        self.content = content
    }
}

/// A card together with the strong ETag (`"<revision>"`) from `GET /cards/{id}`.
public struct FetchedCard: Sendable, Equatable {
    public var card: CardEnvelope
    /// The strong ETag header value, quotes included (for example `"3"`).
    public var etag: String

    public init(card: CardEnvelope, etag: String) {
        self.card = card
        self.etag = etag
    }
}

/// Whether a completed lookup was served from storage or generated.
public enum ServedFrom: String, Codable, Sendable {
    case stored
    case generated
}

/// The JSON error envelope `{code, message, retryable}` used before a stream
/// starts and for `lookup_error` stream events.
public struct ErrorEnvelope: Codable, Sendable, Equatable {
    public var code: String
    public var message: String
    public var retryable: Bool

    public init(code: String, message: String, retryable: Bool) {
        self.code = code
        self.message = message
        self.retryable = retryable
    }
}

/// `POST /lookups` body: `{phrase, sourceLanguage:"ru", targetLanguages:["de","en"]}`.
/// Target order is fixed by the contract.
public struct LookupRequest: Encodable, Sendable, Equatable {
    public var phrase: String
    public var sourceLanguage: String
    public var targetLanguages: [String]

    public init(phrase: String) {
        self.phrase = phrase
        self.sourceLanguage = "ru"
        self.targetLanguages = ["de", "en"]
    }
}

/// `preview` event payload: one interpreted meaning and one ranked target
/// variant, with the same field types as `CardContent`.
public struct PreviewEvent: Codable, Sendable, Equatable {
    public var meaning: String
    public var language: String
    public var variant: CardVariant

    public init(meaning: String, language: String, variant: CardVariant) {
        self.meaning = meaning
        self.language = language
        self.variant = variant
    }
}

/// `accepted` event payload.
public struct AcceptedEvent: Codable, Sendable, Equatable {
    public var requestId: UUID

    public init(requestId: UUID) {
        self.requestId = requestId
    }
}

/// `complete` event payload: the persisted card and where it came from.
public struct CompleteEvent: Codable, Sendable, Equatable {
    public var card: CardEnvelope
    public var servedFrom: ServedFrom

    public init(card: CardEnvelope, servedFrom: ServedFrom) {
        self.card = card
        self.servedFrom = servedFrom
    }
}

/// One `GET /history` item. `id` and the page cursor are decimal strings so
/// bigint precision is preserved; `cardId` is the card UUID string.
public struct HistoryItem: Codable, Sendable, Equatable {
    public var id: String
    public var cardId: UUID
    public var phrase: String
    public var sourceLanguage: String
    public var lookedUpAt: Date

    public init(id: String, cardId: UUID, phrase: String, sourceLanguage: String,
                lookedUpAt: Date) {
        self.id = id
        self.cardId = cardId
        self.phrase = phrase
        self.sourceLanguage = sourceLanguage
        self.lookedUpAt = lookedUpAt
    }
}

/// `GET /history` response: `{items, nextBefore}`. `nextBefore` is null at
/// the end of history; IDs sort descending and `before` is exclusive.
public struct HistoryPage: Codable, Sendable, Equatable {
    public var items: [HistoryItem]
    public var nextBefore: String?

    public init(items: [HistoryItem], nextBefore: String?) {
        self.items = items
        self.nextBefore = nextBefore
    }
}

/// A decoded semantic event from a lookup stream. Unknown event names map to
/// `.unknown` so forward-compatible servers do not break the client.
public enum ServerEvent: Sendable, Equatable {
    case accepted(AcceptedEvent)
    case preview(PreviewEvent)
    case complete(CompleteEvent)
    case lookupError(ErrorEnvelope)
    case unknown(name: String)

    /// Terminal events end the stream: exactly one per open stream.
    public var isTerminal: Bool {
        switch self {
        case .complete, .lookupError:
            return true
        case .accepted, .preview, .unknown:
            return false
        }
    }
}

/// Failure to map an SSE frame onto a typed event.
public struct ServerEventError: Error, Equatable, Sendable {
    /// The frame's event name.
    public var eventName: String
    /// The raw frame data that could not be decoded.
    public var data: String
    /// Why decoding failed.
    public var reason: String

    public init(eventName: String, data: String, reason: String) {
        self.eventName = eventName
        self.data = data
        self.reason = reason
    }
}

extension ServerEvent {
    /// Decode one SSE frame. Unknown event names are preserved as `.unknown`
    /// for forward compatibility; a known name with undecodable data throws
    /// `ServerEventError`.
    public init(frame: SSEFrame) throws {
        let decoder = WireCoding.makeDecoder()
        func decode<T: Decodable>(_ type: T.Type, as name: String) throws -> T {
            guard let body = frame.data.data(using: .utf8) else {
                throw ServerEventError(eventName: name, data: frame.data,
                                       reason: "frame data is not valid UTF-8")
            }
            do {
                return try decoder.decode(type, from: body)
            } catch {
                throw ServerEventError(eventName: name, data: frame.data,
                                       reason: String(describing: error))
            }
        }
        switch frame.event {
        case "accepted":
            self = .accepted(try decode(AcceptedEvent.self, as: frame.event))
        case "preview":
            self = .preview(try decode(PreviewEvent.self, as: frame.event))
        case "complete":
            self = .complete(try decode(CompleteEvent.self, as: frame.event))
        case "lookup_error":
            self = .lookupError(try decode(ErrorEnvelope.self, as: frame.event))
        default:
            self = .unknown(name: frame.event)
        }
    }
}