import AppKit
import PhraseMatchCore

/// Placeholder content of the lookup panel: a phrase field that takes focus
/// as soon as the panel appears, so a Cyrillic phrase can be typed
/// immediately after the hotkey. Keystroke monitoring, results, and the
/// backend arrive in later tasks.
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The field
/// is kept for the controller to focus on every show; its text survives
/// repeat invocations because the view is created once per panel.
final class RootView: NSView {
    /// Minimum width of the phrase field. The panel is created at 360 points
    /// wide and sized from `fittingSize`; without a floor, the empty field's
    /// own minimum can shrink the panel below its intended width. 328 = 360
    /// minus the 16-point leading and trailing margins.
    static let minimumPhraseFieldWidth: CGFloat = 328

    /// The phrase input. Focused by `PanelController` on each show.
    let phraseField: NSTextField = {
        let field = NSTextField(string: "")
        field.placeholderString = "Phrase"
        field.bezelStyle = .roundedBezel
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }()

    init() {
        super.init(frame: NSRect(x: 0, y: 0, width: 360, height: 120))

        let titleLabel = NSTextField(labelWithString: AppDefaults.displayName)
        titleLabel.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        addSubview(titleLabel)
        addSubview(phraseField)

        NSLayoutConstraint.activate([
            titleLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            titleLabel.topAnchor.constraint(equalTo: topAnchor, constant: 16),
            phraseField.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            phraseField.topAnchor.constraint(equalTo: titleLabel.bottomAnchor, constant: 8),
            phraseField.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            phraseField.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -16),
            phraseField.widthAnchor.constraint(
                greaterThanOrEqualToConstant: Self.minimumPhraseFieldWidth
            ),
        ])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }
}