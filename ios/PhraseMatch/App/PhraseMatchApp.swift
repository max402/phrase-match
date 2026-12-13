import SwiftUI

/// iOS app entry point.
///
/// The scene owns nothing but `RootView`: navigation state belongs to
/// `RootView`, and lookup behaviour arrives with the next iOS ticket.
@main
struct PhraseMatchApp: App {
    var body: some Scene {
        WindowGroup {
            RootView()
        }
    }
}
