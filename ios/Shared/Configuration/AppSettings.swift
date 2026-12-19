import Foundation

/// Which of a card's two target languages the device shows.
///
/// Visibility filters *display* only (ADR 0001 item 13): a lookup still asks the backend
/// for `["de","en"]` in that order, and a stored or corrected card still carries both
/// targets with both variant sets. Hiding English on the screen therefore never drops
/// English from the request, the cache, a correction, or the next display.
enum TargetVisibility: String, Codable, Sendable {
    case both
    case german
    case english
}

/// Everything the user configures on the device, written as one value under
/// `AppSettings.defaultsKey`.
///
/// Storing the pair together is what makes a settings change a single atomic write: a
/// relaunch finds either the new address with the new language choice or the old address
/// with the old choice, never one of each. `baseURL` keeps the address **as it was
/// typed** — the Settings field can show what the user wrote, and the normalized form the
/// cache and history are scoped by comes from `ClientConfiguration` when a session is
/// built (`BackendSession.backendKey`), so nothing here re-implements those rules.
struct AppSettings: Codable, Equatable, Sendable {
    /// The backend address as entered, or nil when no backend is configured.
    ///
    /// A non-nil address here has already been accepted by `ClientConfiguration`
    /// (`AppModel.apply` validates before it persists), so a value read back after a
    /// restart is a storable spelling, not arbitrary text. An explicitly cleared address is
    /// a saved choice of its own: the stored value is present with no address, which is
    /// different from having no stored value at all.
    var baseURL: String?

    /// Which target languages the device shows.
    var targets: TargetVisibility

    init(baseURL: String? = nil, targets: TargetVisibility = .both) {
        self.baseURL = baseURL
        self.targets = targets
    }

    /// The versioned UserDefaults key holding the whole settings value.
    ///
    /// The version is part of the key rather than a field inside the value so a future
    /// shape change reads the new key and leaves the old one alone: `load` answers "nothing
    /// stored" for a key it does not recognise, which is the fresh-install answer.
    static let defaultsKey = "dev.phrasematch.ios.settings.v1"

    /// The development backend a simulator reaches without leaving the machine: loopback on
    /// the port `backend/` serves and `scripts/poc-smoke.sh` waits on.
    ///
    /// It is a *simulator-only* default on purpose. A physical device has no loopback
    /// backend of its own, and the mobile endpoint policy refuses plain http there
    /// whatever the host is, so defaulting a device to it would hand the user an address
    /// the client would then reject.
    static let defaultSimulatorEndpoint = "http://127.0.0.1:8080"

    /// What an install starts from when nothing is stored for `defaultsKey` yet.
    ///
    /// `isDebugSimulator` is a parameter rather than a compile-time test inside so both
    /// halves can be pinned by a test running on the simulator: a Debug simulator build
    /// defaults to the loopback development backend, and every other install — a physical
    /// device, a Release build, a Mac Catalyst experiment — starts with no backend and
    /// shows the Settings action instead of failing lookups.
    static func initial(isDebugSimulator: Bool) -> AppSettings {
        AppSettings(baseURL: isDebugSimulator ? defaultSimulatorEndpoint : nil,
                    targets: .both)
    }
}
