import PhraseMatchCore
import SwiftUI

/// Placeholder content of the lookup panel: a phrase field that takes focus
/// as soon as the panel appears, so a Cyrillic phrase can be typed
/// immediately after the hotkey. Keystroke monitoring, results, and the
/// backend arrive in later tasks.
struct RootView: View {
    @State private var phrase = ""
    @FocusState private var isPhraseFieldFocused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(AppDefaults.displayName)
                .font(.headline)
            TextField("Phrase", text: $phrase)
                .textFieldStyle(.roundedBorder)
                .focused($isPhraseFieldFocused)
                .frame(width: 320)
        }
        .padding(16)
        .onAppear {
            isPhraseFieldFocused = true
        }
    }
}