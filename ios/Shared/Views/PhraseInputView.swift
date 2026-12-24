import SwiftUI

/// The editable phrase field and its explicit submit control.
///
/// Two controls, one door: the keyboard's search key (`.submitLabel(.search)`,
/// routed through `onSubmit`) and the visible "Look up" button call the *same*
/// `onSubmit` closure, so a submission is always an explicit act the user asked
/// for — never typing, never the paste menu, and never the clipboard, which this
/// view never reads programmatically (AC1, AC2, AC3).
///
/// The phrase is a binding the owning screen keeps, so the text survives a
/// submission, a failure and a cancellation untouched (AC9): nothing here clears
/// it, and nothing here decides when a lookup starts.
///
/// Extension-safe: no `UIApplication`, no window or scene state — the Share
/// extension can compose the same field.
struct PhraseInputView: View {
    @Binding var phrase: String

    /// The one submission path: both the keyboard's search key and the Look up
    /// button call this.
    private let onSubmit: () -> Void

    /// The field's focus, so a tap anywhere in its 44-point-tall hit area —
    /// not only on the text itself — brings the keyboard up (GH-72, AC4).
    @FocusState private var isFocused: Bool

    init(phrase: Binding<String>, onSubmit: @escaping () -> Void) {
        self._phrase = phrase
        self.onSubmit = onSubmit
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            // The placeholder and the submit label are catalog-backed (GH-71);
            // the identifiers stay literal, independent of any language. The
            // field also carries the placeholder as its explicit accessible
            // name (GH-72), so a screen reader names the field the same way
            // in every state, placeholder included or not. Its hit area is a
            // real 44 points tall (GH-72, AC4): the frame grows the field's
            // tappable region and a tap anywhere in it focuses the field.
            let placeholder = LocalizedStringResource("lookup.input.placeholder").resolved
            TextField(placeholder, text: $phrase)
                .textFieldStyle(.roundedBorder)
                .submitLabel(.search)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .accessibilityLabel(placeholder)
                .accessibilityIdentifier("lookup.input")
                .onSubmit(onSubmit)
                .focused($isFocused)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
                .onTapGesture { isFocused = true }

            // The submit button's hit area is the frame *inside* its label
            // (GH-72, AC4): SwiftUI hit-tests the button's label, so a frame
            // applied outside the Button would leave the extra space untappable.
            // Its visible label is its accessible name.
            Button(action: onSubmit) {
                Text(LocalizedStringResource("lookup.submit").resolved)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("lookup.submit")
        }
        // The input and its action keep their natural height and sit at the top
        // of the column, so both stay reachable with the software keyboard open
        // (AC12) on any iPhone size without a hard-coded screen dimension.
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
