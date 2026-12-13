import SwiftUI

/// Root of the iOS scene: the only place that owns navigation.
///
/// Placeholder scope on purpose (`ios/scripts/README` note in `ios/README.md`):
/// the field exists so the UI smoke test can drive an element identified by
/// `lookup.input`, and nothing submits yet. Lookup is later ticket work.
struct RootView: View {
    @State private var phrase: String = ""

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading) {
                TextField("Russian phrase", text: $phrase)
                    .accessibilityIdentifier("lookup.input")
            }
            .padding()
            .navigationTitle("Phrase Match")
        }
    }
}
