import AppKit
import PhraseMatchCore

/// The panel's result surface: a visibly provisional preview, the
/// completed card with independently visible German and English sections,
/// and failures.
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). Every
/// render rebuilds the content stack from the current state; the two
/// target sections are filled independently from the card's `de` and `en`
/// blocks, so a section appears exactly when its target does and never
/// borrows the other's content.
///
/// The view is laid out entirely by constraints (`RootView` embeds it as
/// the document view of a scrollable viewport), so autoresizing-mask
/// translation is disabled: with the mask on, the zero-height start frame
/// fights the content constraints and the surface never grows.
@MainActor
final class ResultCardView: NSView {
    /// The preview must read as unfinished, never as the final card
    /// (plan §4: "Label as provisional").
    static let provisionalColor = NSColor.systemOrange

    /// When true, a completed card carries an **Edit…** control that opens
    /// the card-correction editor (T-014). Set by `RootView`; the history
    /// card page leaves it false. Previews never show the control, so no
    /// editor can open for a provisional result (T-014 acceptance).
    var editEnabled: Bool = false

    /// Called with the completed card when **Edit…** is tapped. Assigned
    /// by `RootView`.
    var onEditTapped: ((CardEnvelope) -> Void)?

    /// The completed card currently rendered, or nil for a preview, a
    /// failure, or an empty surface: the Edit control resolves its target
    /// from here, which is what keeps the editor off previews.
    private var renderedCard: CardEnvelope?

    private let contentStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.edgeInsets = NSEdgeInsets(top: 4, left: 0, bottom: 4, right: 0)
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    init() {
        super.init(frame: NSRect(x: 0, y: 0, width: 328, height: 0))
        translatesAutoresizingMaskIntoConstraints = false
        addSubview(contentStack)
        NSLayoutConstraint.activate([
            contentStack.leadingAnchor.constraint(equalTo: leadingAnchor),
            contentStack.trailingAnchor.constraint(equalTo: trailingAnchor),
            contentStack.topAnchor.constraint(equalTo: topAnchor),
            contentStack.bottomAnchor.constraint(equalTo: bottomAnchor),
        ])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    /// Flipped so the content stack starts at the document view's origin:
    /// as the scroll view's document, an unflipped view opens at its
    /// *bottom*, which showed a long completed card below its meaning and
    /// top-ranked variant (review round 2). With the flip, the viewport
    /// origin `(0, 0)` is the top of the card.
    override var isFlipped: Bool { true }

    // MARK: - Render entry points

    /// Empty the surface (a new submit, a dismissal reset, or a failure).
    func clear() {
        renderedCard = nil
        for subview in contentStack.arrangedSubviews {
            contentStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
    }

    /// Render a `preview` event: the interpreted meaning plus one ranked
    /// target variant with its example, labelled provisional.
    func renderPreview(_ preview: PreviewEvent) {
        clear()
        attach(label("Provisional — still being refined",
                     font: NSFont.systemFont(ofSize: 11, weight: .semibold),
                     color: Self.provisionalColor))

        attach(sectionLabel("Meaning"))
        attach(bodyLabel(preview.meaning))

        let heading = preview.language == "de" ? "German" : "English"
        attach(sectionLabel("\(heading) — top variant"))
        attach(variantRow(preview.variant, provisional: true))
    }

    /// Render a completed card: meaning, the independently visible German
    /// and English sections with ranked variants, register, closeness
    /// notes and examples, per-target warnings, usage notes, and origin.
    func renderCard(_ card: CardEnvelope) {
        clear()
        let content = card.content

        attach(sectionLabel("Meaning"))
        attach(bodyLabel(content.meaning))

        // The German and English sections are built independently from
        // their own target block (plan §3: targets always arrive `de`
        // first, then `en`); a section is visible exactly when its target
        // is.
        for target in content.targets {
            let heading = target.language == "de" ? "German" : "English"
            attach(sectionLabel(heading))
            for (rank, variant) in target.variants.enumerated() {
                attach(variantRow(variant, rank: rank + 1))
            }
            for warning in target.warnings {
                attach(warningRow(warning))
            }
        }

        if !content.usageNotes.isEmpty {
            attach(sectionLabel("Usage notes"))
            for note in content.usageNotes {
                attach(bodyLabel("• \(note)"))
            }
        }

        attach(sectionLabel(
            content.origin.status == "imagery" ? "Origin (imagery)" : "Origin"
        ))
        attach(bodyLabel(content.origin.note))

        // Provenance: stored reference versus generated card (plan §3).
        let provenance = card.provenance
        let provenanceText: String
        switch provenance.origin {
        case .seed:
            provenanceText = "Stored reference card."
        case .generated:
            provenanceText = "Generated by \(provenance.provider ?? "the provider")"
                + (provenance.model.map { " (\($0))" } ?? "")
        }
        attach(label(provenanceText,
                     font: NSFont.systemFont(ofSize: 10),
                     color: .secondaryLabelColor))

        renderedCard = card

        // The correction entry (T-014): completed cards only — a preview,
        // a failure, or an empty surface carries no Edit control, so no
        // editor can open for a provisional result.
        if editEnabled {
            let button = NSButton(title: "Edit…", target: self,
                                  action: #selector(editTapped))
            button.bezelStyle = .rounded
            button.translatesAutoresizingMaskIntoConstraints = false
            attach(button)
        }
    }

    /// Open the card-correction editor for the rendered completed card.
    @objc private func editTapped() {
        guard let renderedCard, let onEditTapped else { return }
        onEditTapped(renderedCard)
    }

    /// Render a failed lookup: the understandable message and whether an
    /// explicit retry makes sense (plan §4: failures are understandable
    /// and retryable when appropriate). A failed lookup replaces whatever
    /// provisional display was showing.
    func renderFailure(_ failure: LookupFailure) {
        clear()
        attach(label(failure.message,
                     font: NSFont.systemFont(ofSize: NSFont.systemFontSize),
                     color: .systemRed))
        if failure.retryable {
            attach(label("You can try again.",
                         font: NSFont.systemFont(ofSize: 11),
                         color: .secondaryLabelColor))
        }
    }

    // MARK: - Row builders

    /// One ranked variant: phrase, register, closeness note, and example.
    private func variantRow(_ variant: CardVariant,
                            rank: Int? = nil,
                            provisional: Bool = false) -> NSView {
        let stack = makeRowStack()
        let rankPrefix = rank.map { "\($0). " } ?? ""
        attachTo(label(
            rankPrefix + variant.phrase,
            font: NSFont.systemFont(ofSize: NSFont.systemFontSize,
                                    weight: provisional ? .medium : .semibold),
            color: provisional ? Self.provisionalColor : .labelColor
        ), to: stack)
        attachTo(label("Register: \(variant.register)",
                       font: NSFont.systemFont(ofSize: 10),
                       color: .secondaryLabelColor), to: stack)
        attachTo(label(variant.closenessNote,
                       font: NSFont.systemFont(ofSize: 11),
                       color: .labelColor), to: stack)
        attachTo(label("Example: \(variant.example)",
                       font: NSFont.systemFont(ofSize: 11, weight: .light),
                       color: .secondaryLabelColor), to: stack)
        return stack
    }

    private func warningRow(_ warning: CardWarning) -> NSView {
        return label("⚠︎ \(warning.phrase): \(warning.note)",
                     font: NSFont.systemFont(ofSize: 11),
                     color: NSColor.systemYellow)
    }

    private func sectionLabel(_ text: String) -> NSTextField {
        return label(text,
                     font: NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold),
                     color: .labelColor)
    }

    private func bodyLabel(_ text: String) -> NSTextField {
        return label(text,
                     font: NSFont.systemFont(ofSize: NSFont.systemFontSize),
                     color: .labelColor)
    }

    private func label(_ text: String, font: NSFont, color: NSColor) -> NSTextField {
        let field = NSTextField(wrappingLabelWithString: text)
        field.font = font
        field.textColor = color
        field.isSelectable = false
        field.translatesAutoresizingMaskIntoConstraints = false
        field.maximumNumberOfLines = 0
        field.lineBreakMode = .byWordWrapping
        // Let the row shrink to the panel width and wrap instead of
        // pushing the panel wider than its fixed 360 points.
        field.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return field
    }

    // MARK: - Layout plumbing

    private func makeRowStack() -> NSStackView {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 2
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }

    /// Add a row to the content stack, bounded by the stack's width so
    /// long text wraps inside the fixed panel width.
    private func attach(_ view: NSView) {
        attachTo(view, to: contentStack)
    }

    private func attachTo(_ view: NSView, to stack: NSStackView) {
        stack.addArrangedSubview(view)
        view.widthAnchor.constraint(lessThanOrEqualTo: stack.widthAnchor).isActive = true
    }
}