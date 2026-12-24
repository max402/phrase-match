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
            // in every state, placeholder included or not.
            let placeholder = LocalizedStringResource("lookup.input.placeholder").resolved
            TextField(placeholder, text: $phrase)
                .textFieldStyle(.roundedBorder)
                .submitLabel(.search)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .accessibilityLabel(placeholder)
                .accessibilityIdentifier("lookup.input")
                .onSubmit(onSubmit)

            // The submit button keeps a minimum 44 × 44 point hit area (GH-72,
            // AC4); its visible label is its accessible name.
            Button(LocalizedStringResource("lookup.submit").resolved, action: onSubmit)
                .buttonStyle(.borderedProminent)
                .frame(minWidth: 44, minHeight: 44)
                .accessibilityIdentifier("lookup.submit")
        }
        // The input and its action keep their natural height and sit at the top
        // of the column, so both stay reachable with the software keyboard open
        // (AC12) on any iPhone size without a hard-coded screen dimension.
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
