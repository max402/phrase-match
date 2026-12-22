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
///
/// The scene also carries the fixture stage controls a Debug UI-test launch needs, overlaid on
/// the navigation stack rather than put on one screen: a test that has navigated to a card still
/// has to be able to release the stage its stream is waiting on. An ordinary launch has no
/// fixture installed, so the overlay holds nothing and the scene draws exactly what it drew
/// before; a Release build compiles the controls out with the rest of the seam (AC4).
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
        .overlay(alignment: .bottomTrailing) {
            fixtureStageControls
        }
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

    /// The two stage gates a fixture-backed launch is holding, identified the way a UI test
    /// reaches them: `fixture.releasePreview` and `fixture.releaseTerminal`.
    ///
    /// Tapping one opens that gate in this process, which is the only way a test driving the app
    /// from outside can let a held frame through — the transport that is waiting lives here, not
    /// in the test runner's process. For a launch that installed no fixture, and for every
    /// Release build, this is nothing.
    @ViewBuilder
    private var fixtureStageControls: some View {
        #if DEBUG
        if FixtureURLProtocol.isInstalled {
            HStack(spacing: 12) {
                Button("Release preview") {
                    FixtureURLProtocol.releasePreview()
                }
                .accessibilityIdentifier("fixture.releasePreview")

                Button("Release terminal") {
                    FixtureURLProtocol.releaseTerminal()
                }
                .accessibilityIdentifier("fixture.releaseTerminal")
            }
            .padding()
        }
        #endif
    }
}
