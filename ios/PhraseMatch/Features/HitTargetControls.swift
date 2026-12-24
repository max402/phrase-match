import SwiftUI
import UIKit

/// The 44 × 44 point hit floor (GH-72, AC4) for the controls a SwiftUI frame
/// cannot grow. A frame around a segmented `Picker` or a `TextField` adds empty
/// space around the control, and how tall the control itself is depends on the
/// iOS version. These are the same system controls, sized here by this app, so
/// their real bounds — what is tapped and what a UI test measures — meet the
/// floor on every version.
enum HitTarget {
    static let minimum: CGFloat = 44

    /// The proposed width, and the control's own height raised to the floor.
    static func size(_ proposal: ProposedViewSize, intrinsic: CGSize) -> CGSize {
        let width = proposal.width.flatMap { $0.isFinite ? $0 : nil } ?? intrinsic.width
        return CGSize(width: max(minimum, width), height: max(minimum, intrinsic.height))
    }
}

/// The system segmented control at no less than the hit floor's height.
struct TallSegmentedControl<Value: Hashable>: UIViewRepresentable {
    struct Segment {
        let value: Value
        let title: String
    }

    let label: String
    let identifier: String
    let segments: [Segment]
    @Binding var selection: Value

    func makeCoordinator() -> SegmentedControlCoordinator {
        SegmentedControlCoordinator()
    }

    func makeUIView(context: Context) -> UISegmentedControl {
        let control = UISegmentedControl()
        for (index, segment) in segments.enumerated() {
            control.insertSegment(withTitle: segment.title, at: index, animated: false)
        }
        control.accessibilityLabel = label
        control.accessibilityIdentifier = identifier
        control.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        control.addAction(UIAction { [coordinator = context.coordinator] action in
            guard let control = action.sender as? UISegmentedControl else { return }
            coordinator.select(control.selectedSegmentIndex)
        }, for: .valueChanged)
        return control
    }

    func updateUIView(_ control: UISegmentedControl, context: Context) {
        let segments = segments
        let selection = $selection
        context.coordinator.select = { index in
            guard segments.indices.contains(index) else { return }
            selection.wrappedValue = segments[index].value
        }
        for (index, segment) in segments.enumerated() {
            control.setTitle(segment.title, forSegmentAt: index)
        }
        control.selectedSegmentIndex =
            segments.firstIndex { $0.value == self.selection }
            ?? UISegmentedControl.noSegment
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UISegmentedControl,
                      context: Context) -> CGSize? {
        HitTarget.size(proposal, intrinsic: uiView.intrinsicContentSize)
    }
}

/// Carries the latest selection handler to the control's action. Outside the
/// generic control so it is one type for every value.
@MainActor
final class SegmentedControlCoordinator {
    var select: (Int) -> Void = { _ in }
}

/// The system text field for the backend address, at no less than the hit
/// floor's height: the whole of it focuses on tap.
struct AddressTextField: UIViewRepresentable {
    let placeholder: String
    let identifier: String
    @Binding var text: String

    func makeCoordinator() -> Coordinator {
        Coordinator(text: $text)
    }

    func makeUIView(context: Context) -> UITextField {
        let field = UITextField()
        field.delegate = context.coordinator
        field.addTarget(context.coordinator, action: #selector(Coordinator.editingChanged(_:)),
                        for: .editingChanged)
        field.font = .preferredFont(forTextStyle: .body)
        field.adjustsFontForContentSizeCategory = true
        field.keyboardType = .URL
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.accessibilityIdentifier = identifier
        field.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return field
    }

    func updateUIView(_ field: UITextField, context: Context) {
        context.coordinator.text = $text
        field.placeholder = placeholder
        if field.text != text {
            field.text = text
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UITextField,
                      context: Context) -> CGSize? {
        HitTarget.size(proposal, intrinsic: uiView.intrinsicContentSize)
    }

    @MainActor
    final class Coordinator: NSObject, UITextFieldDelegate {
        var text: Binding<String>

        init(text: Binding<String>) {
            self.text = text
        }

        @objc func editingChanged(_ field: UITextField) {
            text.wrappedValue = field.text ?? ""
        }

        func textFieldShouldReturn(_ textField: UITextField) -> Bool {
            textField.resignFirstResponder()
            return true
        }
    }
}

/// Gives a SwiftUI text field a tappable area of at least the hit floor: a tap
/// anywhere in it, not only on the line of text, focuses the field.
struct TapToFocus: ViewModifier {
    @FocusState private var isFocused: Bool

    func body(content: Content) -> some View {
        content
            .focused($isFocused)
            .frame(minHeight: HitTarget.minimum)
            .contentShape(Rectangle())
            .onTapGesture { isFocused = true }
    }
}
