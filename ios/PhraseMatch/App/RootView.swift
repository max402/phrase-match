import SwiftUI

/// Root of the iOS scene: the only place that owns navigation.
///
/// The screen follows `model.session`. With no backend there is nothing to look up, so the
/// scene says so and offers the one action that changes that — Settings, which is what a
/// physical device that has never been configured shows (AC2). With a backend the lookup
/// placeholder stays until the lookup ticket replaces it (GH-57.6); building lookup and
/// history screens is their own ticket's work.
///
/// Navigation is keyed to the session's identity, so changing backend discards this stack —
/// and with it the results, history selection and path the retired backend's features hold —
/// while a visibility-only change, which keeps the session, leaves the screen exactly where
/// the user left it (AC7, AC8, AC9).
struct RootView: View {
    let model: AppModel

    @State private var phrase: String = ""

    var body: some View {
        NavigationStack {
            Group {
                if model.session == nil {
                    unconfiguredBackend
                } else {
                    lookupPlaceholder
                }
            }
            .navigationTitle("Phrase Match")
        }
        .id(model.session?.id)
    }

    /// The state a device with no configured backend starts in: no card list, no lookup, and
    /// one action that leads to the screen where the backend is chosen.
    private var unconfiguredBackend: some View {
        VStack(alignment: .leading, spacing: 12) {
            // Identified so a UI test can name the screen it is on rather than infer it from
            // which actions happen to be visible: the Settings action exists in both states.
            Text("No backend configured")
                .accessibilityIdentifier("unconfigured.message")
            Text("Choose the address Phrase Match looks up against. Nothing leaves this device until you submit a phrase.")
            NavigationLink {
                SettingsView(model: model)
            } label: {
                Text("Settings")
            }
            .accessibilityIdentifier("settings.action")
        }
        .padding()
    }

    /// The placeholder the lookup ticket replaces. It keeps the `lookup.input` identifier so
    /// the launch smoke test keeps proving the installed app draws the screen it is meant to
    /// draw.
    private var lookupPlaceholder: some View {
        VStack(alignment: .leading) {
            TextField("Russian phrase", text: $phrase)
                .accessibilityIdentifier("lookup.input")
        }
        .padding()
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                NavigationLink {
                    SettingsView(model: model)
                } label: {
                    Text("Settings")
                }
                .accessibilityIdentifier("settings.action")
            }
        }
    }
}
