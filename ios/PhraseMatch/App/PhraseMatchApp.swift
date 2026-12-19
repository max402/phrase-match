import SwiftUI

/// iOS app entry point.
///
/// The scene owns nothing but `AppModel` and `RootView`: the model owns the settings and the
/// backend session, and `RootView` owns navigation (GH-57.5). The model is built over the
/// storage this process resolves — the App Group container and its defaults suite when the
/// group is available, app-private storage when it is not — so the app and the Share
/// extension read one settings value and one card cache as soon as the group is provisioned,
/// and the app still runs on its own before then.
@main
struct PhraseMatchApp: App {
    @State private var model: AppModel

    init() {
        _model = State(initialValue: AppModel(storage: DatabaseLocation.resolveStorage()))
    }

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
        }
    }
}
