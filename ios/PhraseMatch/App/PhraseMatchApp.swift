import SwiftUI

/// iOS app entry point.
///
/// The scene owns nothing but `AppModel` and `RootView`: the model owns the settings and the
/// backend session, and `RootView` owns navigation (GH-57.5). The model is built over the
/// storage this process resolves — the App Group container and its defaults suite when the
/// group is available, app-private storage when it is not — so the app and the Share
/// extension read one settings value and one card cache as soon as the group is provisioned,
/// and the app still runs on its own before then.
///
/// A Debug launch that passed the UI-test arguments takes the other branch: the fixture
/// transport is installed, this launch's own storage namespace is put over the resolved
/// storage, and the model is opened over the fixture session, so the app process it drives is
/// the same composition a user gets with a fixture in place of the network. A fixture the build
/// cannot read stops that launch with a diagnostic naming it, rather than opening the ordinary
/// transport and letting the test drive a real backend. Without those arguments — every
/// ordinary launch, and every Release build, which compiles the seam out — nothing here installs
/// a transport or moves the storage.
@main
struct PhraseMatchApp: App {
    @State private var model: AppModel

    init() {
        let storage = DatabaseLocation.resolveStorage()
        #if DEBUG
        if let uiTest = UITestConfiguration.current() {
            do {
                let transport = try uiTest.installFixtureSession()
                _model = State(initialValue: AppModel(storage: uiTest.storage(over: storage),
                                                      transport: transport))
            } catch {
                // A fixture run whose fixture cannot be read is a broken setup, not a scenario:
                // say which fixture and stop, instead of opening the ordinary transport and letting
                // the test drive a real backend while it believed it was replaying bytes.
                fatalError("UI-test launch could not install the \(uiTest.fixtureName) fixture: \(error)")
            }
            return
        }
        #endif
        _model = State(initialValue: AppModel(storage: storage))
    }

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
        }
    }
}
