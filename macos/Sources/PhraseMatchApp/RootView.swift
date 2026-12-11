import AppKit
import PhraseMatchCore

/// The lookup panel's content: a focused phrase field with an explicit
/// submit (Return or the "Look up" button), a Cancel control while a
/// lookup is in flight, and the result surface below.
///
/// Submission is explicit only — the app never submits while typing (plan
/// §2). The result surface is driven by `LookupViewModel` state changes;
/// dismissal (Escape, the close button) and cancellation are routed by
/// `PanelController`.
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The field
/// is kept for the controller to focus on every show; its text survives
/// repeat invocations because the view is created once per panel.
@MainActor
final class RootView: NSView {
    /// The panel's fixed content width in points. The panel is created at
    /// this width and `PanelController` keeps it (bounded by the screen's
    /// visible frame) so the result surface wraps at a known width.
    static let panelContentWidth: CGFloat = 360

    /// The width available between the panel's 16-point leading and
    /// trailing margins: 360 − 2 × 16. The phrase field is pinned to both
    /// margins; the same width floors the field so `fittingSize` cannot
    /// shrink the panel below its intended width, and the result surface
    /// is measured at it so the wrapped labels have a deterministic layout
    /// source instead of inflating to their single-line intrinsic widths
    /// (review round 2: a long meaning pushed the panel past 2,100 points).
    static let contentWidth: CGFloat = panelContentWidth - 32

    /// The phrase input. Focused by `PanelController` on each show.
    let phraseField: NSTextField = {
        let field = NSTextField(string: "")
        field.placeholderString = "Phrase"
        field.bezelStyle = .roundedBezel
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }()

    /// The explicit submit control. Its Return key equivalent makes
    /// pressing Return in the focused field submit as well.
    private let submitButton: NSButton = {
        let button = NSButton(title: "Look up", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.keyEquivalent = "\r"
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// Visible only while a lookup is in flight; cancels it without
    /// dismissing the panel.
    private let cancelButton: NSButton = {
        let button = NSButton(title: "Cancel", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// "Looking up…" progress affordance for the submitting state.
    private let progressIndicator: NSProgressIndicator = {
        let indicator = NSProgressIndicator()
        indicator.style = .spinning
        indicator.isIndeterminate = true
        indicator.controlSize = .small
        indicator.translatesAutoresizingMaskIntoConstraints = false
        return indicator
    }()

    private let progressLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Looking up…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The result surface: provisional preview, completed card, failures.
    /// Embedded as the document view of `resultScrollView`; laid out by
    /// constraints only.
    let resultCardView = ResultCardView()

    /// The result surface's scrollable viewport: a long card scrolls inside
    /// it instead of pushing the panel past the screen (the controller caps
    /// the panel at the visible frame on top of this).
    private let resultScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    /// Caps the result viewport height. `render(with:)` keeps the viewport
    /// content-sized up to this cap; beyond it, the content scrolls.
    static let maximumResultViewportHeight: CGFloat = 480

    private var resultViewportHeight: NSLayoutConstraint!

    private let viewModel: LookupViewModel

    /// Called after every render so the controller can re-fit the panel.
    /// Invoked on the main actor from `render(with:)`.
    var onResize: (@MainActor () -> Void)?

    init(viewModel: LookupViewModel) {
        self.viewModel = viewModel
        super.init(frame: NSRect(x: 0, y: 0, width: 360, height: 120))

        let titleLabel = NSTextField(labelWithString: AppDefaults.displayName)
        titleLabel.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        addSubview(titleLabel)
        addSubview(phraseField)
        addSubview(submitButton)
        addSubview(cancelButton)
        addSubview(progressIndicator)
        addSubview(progressLabel)
        addSubview(resultScrollView)

        // The result surface is the scroll view's document view: pinned to
        // the content area's top and sides so its height stays content-
        // driven, with vertical overflow scrolling instead of growing.
        resultScrollView.documentView = resultCardView
        resultViewportHeight = resultScrollView.heightAnchor.constraint(equalToConstant: 0)
        resultViewportHeight.priority = .defaultHigh

        // The field no longer shrinks the panel below its intended width
        // through `fittingSize`, but the floor must yield on a panel that
        // is genuinely narrower than 360 points (a small screen), so it
        // is not a hard constraint.
        let phraseWidthFloor = phraseField.widthAnchor.constraint(
            greaterThanOrEqualToConstant: Self.contentWidth
        )
        phraseWidthFloor.priority = .defaultHigh

        // Measure the wrapped result content at the panel's content width:
        // without an explicit width source, the labels' single-line
        // intrinsic widths inflate both the measured height and the
        // panel's fitting width. Pinned below the viewport's own required
        // edge pins so a narrower panel still shrinks the surface.
        //
        // An *upper bound*, not an equality (T-011b review round 1): a
        // legacy 17-point scroller makes the clip view 17 points narrower
        // than `contentWidth` while a long card scrolls, and the equality
        // let the constraint engine widen the whole window to satisfy it
        // (360 → 377) on the next display cycle. Bounded, the surface
        // simply wraps at whatever width the clip view offers and the
        // window stays at the width the controller set.
        let resultWidth = resultCardView.widthAnchor.constraint(
            lessThanOrEqualToConstant: Self.contentWidth
        )
        resultWidth.priority = .defaultHigh

        submitButton.target = self
        submitButton.action = #selector(submitTapped)
        cancelButton.target = self
        cancelButton.action = #selector(cancelTapped)
        // Return in the focused field submits explicitly, like the button.
        phraseField.target = self
        phraseField.action = #selector(submitTapped)

        NSLayoutConstraint.activate([
            titleLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            titleLabel.topAnchor.constraint(equalTo: topAnchor, constant: 16),
            // Pin the phrase field to *both* panel margins: with only a
            // leading pin and a minimum width, a panel narrower than the
            // field's floor clipped the field at the trailing edge (review
            // round 2, offscreen layout check).
            phraseField.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            phraseField.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            phraseField.topAnchor.constraint(equalTo: titleLabel.bottomAnchor, constant: 8),
            phraseWidthFloor,
            resultWidth,

            submitButton.leadingAnchor.constraint(equalTo: phraseField.leadingAnchor),
            submitButton.topAnchor.constraint(equalTo: phraseField.bottomAnchor, constant: 8),
            submitButton.widthAnchor.constraint(lessThanOrEqualToConstant: 120),

            cancelButton.leadingAnchor.constraint(
                equalTo: submitButton.trailingAnchor, constant: 8
            ),
            cancelButton.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            cancelButton.widthAnchor.constraint(lessThanOrEqualToConstant: 100),

            progressIndicator.leadingAnchor.constraint(
                equalTo: cancelButton.trailingAnchor, constant: 12
            ),
            progressIndicator.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            progressIndicator.widthAnchor.constraint(equalToConstant: 16),
            progressIndicator.heightAnchor.constraint(equalToConstant: 16),

            progressLabel.leadingAnchor.constraint(
                equalTo: progressIndicator.trailingAnchor, constant: 6
            ),
            progressLabel.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            progressLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: trailingAnchor, constant: -16
            ),

            resultCardView.topAnchor.constraint(equalTo: resultScrollView.contentView.topAnchor),
            resultCardView.leadingAnchor.constraint(equalTo: resultScrollView.contentView.leadingAnchor),
            resultCardView.trailingAnchor.constraint(equalTo: resultScrollView.contentView.trailingAnchor),

            resultScrollView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            resultScrollView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            resultScrollView.topAnchor.constraint(
                equalTo: submitButton.bottomAnchor, constant: 10
            ),
            resultScrollView.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -16),
            resultViewportHeight,
        ])

        viewModel.onStateChange = { [weak self] state in
            // The view model calls this synchronously on the main actor.
            MainActor.assumeIsolated {
                self?.render(with: state)
            }
        }
        render(with: viewModel.state)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Actions

    @objc private func submitTapped() {
        viewModel.submit(phrase: phraseField.stringValue)
    }

    @objc private func cancelTapped() {
        viewModel.cancel()
    }

    // MARK: - Rendering

    /// Mirror the current lookup state onto the panel: the submitting
    /// state shows progress and disables editing; a provisional preview
    /// keeps Cancel available while the stream is still open; the useful
    /// states render into the result surface; failure replaces any
    /// provisional display.
    private func render(with state: LookupState) {
        resultCardView.clear()
        let isSubmitting: Bool
        switch state {
        case .idle:
            isSubmitting = false
        case .submitting:
            isSubmitting = true
        case .provisional(let preview):
            resultCardView.renderPreview(preview)
            isSubmitting = false
        case .complete(let complete):
            resultCardView.renderCard(complete.card)
            isSubmitting = false
        case .failed(let failure):
            resultCardView.renderFailure(failure)
            isSubmitting = false
        }

        // Size the result viewport to the rendered content: content-driven
        // up to the cap, beyond which the content scrolls. Done before the
        // resize callback so the controller re-fits once, to the final
        // geometry.
        resultCardView.layoutSubtreeIfNeeded()
        let contentHeight = resultCardView.fittingSize.height
        resultViewportHeight.constant = min(max(contentHeight, 0),
                                           Self.maximumResultViewportHeight)

        // Reset the viewport to the top for the new content: the scroll
        // view keeps its offset across renders, so a new preview or
        // completed card would otherwise open below its meaning and
        // top-ranked variant (review round 2). The card view is flipped,
        // so the top of the content is the document origin.
        resultScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))

        // Cancel stays available while the lookup can still be in flight:
        // during `submitting` and while a provisional preview is showing
        // (its stream may still deliver `complete` or `lookup_error`).
        let showCancel: Bool
        switch state {
        case .submitting, .provisional:
            showCancel = true
        case .idle, .complete, .failed:
            showCancel = false
        }

        cancelButton.isHidden = !showCancel
        progressIndicator.isHidden = !isSubmitting
        progressLabel.isHidden = !isSubmitting
        if isSubmitting {
            progressIndicator.startAnimation(nil)
        } else {
            progressIndicator.stopAnimation(nil)
        }
        phraseField.isEnabled = !isSubmitting
        submitButton.isEnabled = !isSubmitting

        onResize?()
    }
}