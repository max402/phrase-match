import SwiftUI

/// Root of the iOS scene: the only place that owns navigation.
///
/// The screen follows `model.session`. With no backend there is nothing to look
/// up, so the scene says so and offers the one action that changes that —
/// Settings, which is what a physical device that has never been configured
/// shows (AC10). With a backend the scene is `LookupView` over one
/// `LookupCoordinator` built for that session: the coordinator is created here,
/// registered with the session's cancellations so replacing the backend stops
/// the lookup with it, and kept — the same instance — across a settings change
/// that only alters target visibility, which keeps the session.
///
/// Navigation is keyed to the session's identity, so changing backend discards
/// this stack — and the coordinator holder below is keyed the same way, which is
/// what discards the coordinator when its backend is replaced — while a
/// visibility-only change, which keeps the session, leaves the screen exactly
/// where the user left it, input and result included (AC7, AC8, AC9).
///
/// The scene also carries the fixture stage controls a Debug UI-test launch needs, overlaid on
/// the navigation stack rather than put on one screen: a test that has navigated to a card still
/// has to be able to release the stage its stream is waiting on. An ordinary launch has no
/// fixture installed, so the overlay holds nothing and the scene draws exactly what it drew
/// before; a Release build compiles the controls out with the rest of the seam (AC4).
struct RootView: View {
    let model: AppModel

    /// The lookup coordinator for the active session, or the one it was rebuilt
    /// from. Held in a reference so the rebuild on a backend change is a plain
    /// mutation the surrounding view update does not see as state churn: the
    /// session's identity is the only thing that decides a rebuild, so a
    /// visibility change keeps the instance the running lookup belongs to.
    @State private var coordinatorHolder = CoordinatorHolder()

    /// The card whose editor the user asked for, by the UUID `LookupView`'s
    /// `onEdit` carries. Nothing presents an editor yet — GH-57.10 connects the
    /// presenter and starts consuming this selection — so the stored value is
    /// the whole of what this screen does with it today.
    @State private var selectedCardID: UUID?

    var body: some View {
        NavigationStack {
            Group {
                if let session = model.session {
                    lookupScreen(for: session)
                } else {
                    unconfiguredBackend
                }
            }
            .navigationTitle("Phrase Match")
        }
        .id(model.session?.id)
        .overlay(alignment: .bottomTrailing) {
            fixtureStageControls
        }
    }

    /// The lookup screen over the coordinator built for `session`, rebuilt only
    /// when the session's identity changed — a fresh backend gets a fresh
    /// coordinator and a fresh cancellation registration, and the same backend
    /// keeps the coordinator its running lookup belongs to.
    @MainActor
    private func lookupScreen(for session: BackendSession) -> some View {
        let coordinator = Self.rebuildCoordinatorIfNeeded(session, in: coordinatorHolder)
        return LookupView(coordinator: coordinator,
                          targets: model.settings.targets,
                          onEdit: { cardID in selectedCardID = cardID })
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

    /// The state a device with no configured backend starts in: no lookup, and
    /// one action that leads to the screen where the backend is chosen. No
    /// fallback backend is constructed here — the unconfigured state is the
    /// truth, and fixing it is Settings' job (AC10).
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

    /// Return the coordinator the holder already holds for `session`, building a
    /// new one only when the held coordinator belongs to another session (or
    /// there is none).
    ///
    /// The new coordinator is registered with the session's cancellations, so
    /// `AppModel.apply` retiring a replaced backend — or a session already
    /// retired when registration happens, which `registerCancellation` runs at
    /// once — stops this lookup with it. The holder is a reference, so mutating
    /// it during the view update is not state churn and cannot loop.
    @MainActor
    static func rebuildCoordinatorIfNeeded(_ session: BackendSession,
                                           in holder: CoordinatorHolder)
        -> LookupCoordinator {
        if let coordinator = holder.coordinator, holder.sessionID == session.id {
            return coordinator
        }
        let coordinator = LookupCoordinator(client: session.client, store: session.store)
        session.registerCancellation { coordinator.cancel() }
        holder.coordinator = coordinator
        holder.sessionID = session.id
        return coordinator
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

/// The lookup coordinator RootView holds, tagged with the session identity it
/// was built for. A class so the tag and the coordinator swap together, and so
/// replacing them during a view update is invisible to SwiftUI's state
/// bookkeeping. Internal so the rebuild rule — the same session keeps its
/// coordinator, a replacement gets a fresh one — has a unit test of its own.
final class CoordinatorHolder {
    var sessionID: UUID?
    var coordinator: LookupCoordinator?
}