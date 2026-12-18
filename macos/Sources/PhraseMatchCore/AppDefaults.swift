/// Stable app defaults shared by the PhraseMatch targets and the bundled app.
///
/// These values are asserted in `PhraseMatchCoreTests` and mirrored in
/// `macos/Info.plist` and `macos/scripts/build-app.sh`. Change them here
/// first, then update the bundle files so the packaged app and the library
/// stay in sync.
public enum AppDefaults {
    /// Stable bundle identifier (`CFBundleIdentifier` in Info.plist).
    public static let bundleIdentifier = "dev.phrasematch.PhraseMatch"

    /// User-facing app name shown in bundle metadata and the Quit item.
    public static let displayName = "PhraseMatch"

    /// Short, unobtrusive title for the menu-bar status item.
    public static let statusItemTitle = "PM"

    /// Title of the menu-bar Quit menu item.
    public static var quitItemTitle: String { "Quit \(displayName)" }

    /// Minimum supported macOS version (`LSMinimumSystemVersion`).
    public static let minimumOSVersion = "14.0"
}