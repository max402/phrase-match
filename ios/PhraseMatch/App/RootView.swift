import Network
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
///
/// The history surface (GH-121) hangs off the same stack as two routes: the list, which the
/// toolbar's History action pushes, and the card detail a row selection opens. One
/// `HistoryCoordinator` serves the active session — built and held exactly the way the lookup
/// coordinator is, retired with the session it was built on — and the card route is opened by
/// the selection itself and its selection cleared when the route is left, so going back to the
/// list ends the open card instead of leaving one behind (see `historyRouteContent`).
struct RootView: View {
    let model: AppModel

    /// The lookup coordinator for the active session, or the one it was rebuilt
    /// from. Held in a reference so the rebuild on a backend change is a plain
    /// mutation the surrounding view update does not see as state churn: the
    /// session's identity is the only thing that decides a rebuild, so a
    /// visibility change keeps the instance the running lookup belongs to.
    @State private var coordinatorHolder = CoordinatorHolder()

    /// The history coordinator for the active session, held and rebuilt by the
    /// same rule as the lookup coordinator above: one coordinator per session,
    /// kept across a visibility-only change, replaced — and the old one retired
    /// with its session — when the backend changes.
    @State private var historyHolder = HistoryCoordinatorHolder()

    /// The history routes currently on the navigation stack (GH-121): the list
    /// the History action pushed, and the card detail the open selection
    /// opened. Empty on every ordinary launch, and cleared whenever the session
    /// changes, because the stack below is keyed to the session's identity.
    @State private var historyPath: [HistoryRoute] = []

    /// The card whose editor the user asked for, by the UUID the lookup and
    /// history screens' `onEdit` carry. Nothing presents an editor yet —
    /// GH-57.10 connects the presenter and starts consuming this selection —
    /// so the stored value is the whole of what this screen does with it today.
    @State private var selectedCardID: UUID?

    var body: some View {
        NavigationStack(path: $historyPath) {
            Group {
                if let session = model.session {
                    lookupScreen(for: session)
                } else {
                    unconfiguredBackend
                }
            }
            .navigationTitle("Phrase Match")
            .navigationDestination(for: HistoryRoute.self) { route in
                historyRouteContent(route)
            }
        }
        .id(model.session?.id)
        .onChange(of: model.session?.id) { _, _ in
            // The stack above is keyed to the session's identity and is
            // discarded with it; the path is RootView's own state and would
            // otherwise re-apply a stale route to the rebuilt stack.
            historyPath = []
        }
        .onChange(of: historyPath) { _, path in
            // Leaving the card detail route — by its back control or by
            // popping past it — clears the open selection, so the list the
            // writer lands on holds no card that is no longer on screen.
            guard !path.contains(.cardDetail), let session = model.session else { return }
            Self.rebuildHistoryCoordinatorIfNeeded(session, in: historyHolder).clearSelection()
        }
        .overlay(alignment: .bottomTrailing) {
            fixtureStageControls
        }
    }

    /// The lookup screen over the coordinator built for `session`, rebuilt only
    /// when the session's identity changed — a fresh backend gets a fresh
    /// coordinator and a fresh cancellation registration, and the same backend
    /// keeps the coordinator its running lookup belongs to.
    ///
    /// The history surface rides along with this screen (GH-121): the toolbar's
    /// History action pushes the list route, and the selection the list opens —
    /// a change of the history coordinator's own `cardState` — pushes the card
    /// detail route. Watching that state here, on the screen that stays under
    /// the pushed routes, is what ties the route to the selection rather than
    /// to a tap this screen never sees.
    @MainActor
    private func lookupScreen(for session: BackendSession) -> some View {
        let coordinator = Self.rebuildCoordinatorIfNeeded(session, in: coordinatorHolder)
        let historyCoordinator = Self.rebuildHistoryCoordinatorIfNeeded(session,
                                                                        in: historyHolder)
        // Read here so the observation follows the coordinator: a selection
        // starting anywhere on the history surface repaints this screen's
        // `onChange`, which is what opens the card detail route.
        let cardState = historyCoordinator.cardState
        return LookupView(coordinator: coordinator,
                          targets: model.settings.targets,
                          onEdit: { cardID in selectedCardID = cardID })
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("History") {
                        if !historyPath.contains(.list) {
                            historyPath.append(.list)
                        }
                    }
                    .accessibilityIdentifier("history.action")
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    NavigationLink {
                        SettingsView(model: model)
                    } label: {
                        Text("Settings")
                    }
                    .accessibilityIdentifier("settings.action")
                }
            }
            .onChange(of: cardState) { _, newState in
                // A selection that has started — loading, loaded or failed —
                // owns the card detail route; one that has been cleared owns
                // nothing, and the route's own leaving clears the selection.
                if newState != .idle, !historyPath.contains(.cardDetail) {
                    historyPath.append(.cardDetail)
                }
            }
    }

    /// The content of one history route (GH-121), over the coordinator the
    /// active session holds: the list, or the card detail the open selection
    /// opened. Both hand the session's edit action to the card's own UUID;
    /// nothing presents an editor yet (GH-57.10).
    @MainActor
    @ViewBuilder
    private func historyRouteContent(_ route: HistoryRoute) -> some View {
        if let session = model.session {
            let coordinator = Self.rebuildHistoryCoordinatorIfNeeded(session,
                                                                     in: historyHolder)
            switch route {
            case .list:
                HistoryView(coordinator: coordinator,
                            targets: model.settings.targets,
                            onEdit: { cardID in selectedCardID = cardID })
            case .cardDetail:
                HistoryCardView(coordinator: coordinator,
                                targets: model.settings.targets,
                                onEdit: { cardID in selectedCardID = cardID })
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

    /// Return the history coordinator the holder already holds for `session`,
    /// building a new one only when the held coordinator belongs to another
    /// session (or there is none) — the same rebuild rule the lookup
    /// coordinator above follows, for the same reason (GH-121).
    ///
    /// The new coordinator ties itself to the session in its own initializer:
    /// `HistoryCoordinator(session:isOnline:)` registers its retirement with
    /// `BackendSession.registerCancellation`, so retiring the backend stops
    /// every read and request this surface has in flight. The connectivity
    /// answer is the device's own reachability, read per operation, so an
    /// offline device keeps reading the copy its store holds instead of sending
    /// requests it cannot deliver — a request that goes out while the connection
    /// dies is still answered by the client's typed offline failure.
    @MainActor
    static func rebuildHistoryCoordinatorIfNeeded(_ session: BackendSession,
                                                  in holder: HistoryCoordinatorHolder)
        -> HistoryCoordinator {
        if let coordinator = holder.coordinator, holder.sessionID == session.id {
            return coordinator
        }
        let reachability = Reachability.shared
        let coordinator = HistoryCoordinator(session: session,
                                             isOnline: { reachability.isOnline })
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

/// The history coordinator RootView holds, tagged with the session identity it
/// was built for, and held and rebuilt by exactly the rule
/// `CoordinatorHolder` follows: one coordinator for the active session, kept
/// across a visibility-only change, replaced when the backend changes (GH-121).
final class HistoryCoordinatorHolder {
    var sessionID: UUID?
    var coordinator: HistoryCoordinator?
}

/// Whether the device has a network path. A Debug `-PMOffline YES` launch is always offline.
@MainActor
@Observable
final class Reachability {
    static let shared = Reachability()
    private(set) var isOnline = true
    private let monitor = NWPathMonitor()

    private init() {
        #if DEBUG
        if UITestConfiguration.current()?.offline == true {
            isOnline = false
            return
        }
        #endif
        monitor.pathUpdateHandler = { [weak self] path in
            let online = path.status == .satisfied
            Task { @MainActor in self?.isOnline = online }
        }
        monitor.start(queue: DispatchQueue(label: "dev.phrasematch.ios.reachability"))
    }
}

/// One route of the history surface on the scene's navigation stack (GH-121):
/// the list the History action pushes, and the card detail the open selection
/// opened. Both routes read the same session-held coordinator; what tells them
/// apart is only which one the stack is on.
enum HistoryRoute: Hashable {
    case list
    case cardDetail
}