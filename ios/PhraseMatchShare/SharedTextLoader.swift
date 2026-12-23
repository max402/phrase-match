import Foundation
import UniformTypeIdentifiers

/// Why a share request handed the extension nothing it can look up.
///
/// Four answers because the writer gets it wrong in four different ways, and the fix differs for
/// each: nothing was selected, too much was selected, the thing selected is not text, or the text
/// arrived in bytes this process cannot read. The screen says which one it is, because "could not
/// load" would send a writer who shared three phrases hunting for a settings screen.
enum SharedTextError: Error, Equatable, Sendable {
    /// The request carried no text: no items, or an item with no attachment and no text of its
    /// own, or text that is only whitespace. Nothing was selected.
    case missingText

    /// The request carried more than one independent piece of text — a second attachment on one
    /// item, or text on more than one item — and the extension looks up one phrase at a time.
    /// Alternate representations of a single item are not this: they are the same text twice.
    case multipleItems

    /// An attachment is not plain text, so there is nothing here to put in the phrase field. An
    /// RTF or an HTML attachment is text to a reader and is still refused here: the type the
    /// extension accepts is `UTType.plainText` and its conformers.
    case unsupportedAttachment

    /// An attachment that says it is plain text could not be read as any: the load was refused,
    /// or the bytes are not UTF-8. The text was selected and would not come through.
    case unreadableText
}

/// Reads the one piece of text a host app handed the Share extension.
///
/// The rule is one logical text item, taken from whichever representation carries it. A shared
/// item may hold its text as an attachment *and* as the item's own attributed content text — a
/// host that attaches the selection also states it in the item, and Notes' share of a selection
/// commonly arrives as the attributed text alone — and those two are the same text, so counting
/// them as two items would refuse the ordinary share. An item's `attachments` array is the other
/// case: the header documents it as a collection of separate things rather than a list of formats
/// of one thing, so a second attachment really is a second item, and the extension refuses it.
///
/// The text comes back **as it was shared**, trailing newline and all: the writer's selection is
/// what the phrase field should show, and `PhraseKey.isValid` is the rule that decides whether it
/// may be submitted — a share longer than the 160-code-point admission limit prefills the field and
/// is refused when the writer presses Look up, exactly as the same text typed into the app is.
enum SharedTextLoader {
    /// The text a share request carried, or the typed reason it carried none.
    ///
    /// Reading performs no request of its own: an attachment's bytes come out of the host's own
    /// process, through the item provider, and nothing here opens a connection.
    ///
    /// On the main actor because `NSExtensionItem` and `NSItemProvider` are plain ObjC classes with
    /// no `Sendable` conformance: the array the host handed over belongs to the process that received
    /// it, and reading it here never moves it to another executor. The waiting is done by the item
    /// provider, whose completion resumes this actor.
    @MainActor
    static func load(from items: [NSExtensionItem]) async throws -> String {
        var carriers: [TextCarrier] = []
        for item in items {
            let attachments = item.attachments ?? []
            guard attachments.count <= 1 else { throw SharedTextError.multipleItems }
            if let attachment = attachments.first,
               !attachment.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
                throw SharedTextError.unsupportedAttachment
            }
            // The item's own attributed text, which is the only representation a plain Notes
            // selection carries. Content text first: it is the body, and a title is a label on it.
            // Kept exactly as shared, like the attachment's bytes — whitespace decides only whether
            // this item carries anything at all, and the writer's selection reaches the field as it was.
            let attributed = item.attributedContentText?.string ?? item.attributedTitle?.string
            let isBlank = attributed.map {
                $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            } ?? true

            guard attachments.first != nil || !isBlank else { continue }
            carriers.append(TextCarrier(attachment: attachments.first, attributedText: attributed))
        }

        switch carriers.count {
        case 0: throw SharedTextError.missingText
        case 1: break
        default: throw SharedTextError.multipleItems
        }

        let carrier = carriers[0]
        let text: String
        if let attachment = carrier.attachment {
            text = try await Self.plainText(from: attachment)
        } else if let attributed = carrier.attributedText {
            text = attributed
        } else {
            throw SharedTextError.missingText
        }

        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw SharedTextError.missingText
        }
        return text
    }

    /// Where one shared item's text lives: the attachment, and the item's own attributed text as
    /// its alternate. Never two carriers of one item — that is the point of the type.
    private struct TextCarrier {
        let attachment: NSItemProvider?
        let attributedText: String?
    }

    /// The attachment's plain-text bytes, decoded as UTF-8.
    ///
    /// `loadDataRepresentation(for:completionHandler:)` has no async import because it returns the
    /// `NSProgress` it started, so the hop is written here: the provider calls its handler exactly
    /// once, and the continuation is resumed in that one call with either the bytes or the error
    /// the provider reported. A refused load and bytes that are not UTF-8 are the same answer to
    /// the writer — the selection did not come through — so both are `unreadableText`.
    ///
    /// Main actor for the same reason as `load`: the provider stays where the host left it, and only
    /// the waiting moves.
    @MainActor
    private static func plainText(from provider: NSItemProvider) async throws -> String {
        let data: Data
        do {
            data = try await withCheckedThrowingContinuation {
                (continuation: CheckedContinuation<Data, any Error>) in
                _ = provider.loadDataRepresentation(for: UTType.plainText) { data, error in
                    if let error {
                        continuation.resume(throwing: error)
                        return
                    }
                    continuation.resume(returning: data ?? Data())
                }
            }
        } catch {
            throw SharedTextError.unreadableText
        }

        guard let text = String(bytes: data, encoding: .utf8) else {
            throw SharedTextError.unreadableText
        }
        return text
    }
}
