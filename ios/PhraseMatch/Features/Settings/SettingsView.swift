import SwiftUI
import PhraseMatchCore

/// The screen where the backend address and the visible target languages are chosen.
///
/// Two fields and one decision: the address is validated by `AppModel.apply` — the same
/// `ClientConfiguration` the session is built from — so the message this screen shows for a
/// refused address is the message the client itself produced, not a second rule written for
/// the UI. A refused Save leaves the previous backend, its running lookup and its cached
/// cards exactly as they were, so this screen keeps the text the user typed for them to fix.
///
/// Clearing the address and saving is a choice in itself: the backend is retired, the app
/// returns to its unconfigured state, and the cleared value is what a relaunch finds (AC3).
///
/// The screen also carries the Account section (GH-313): the one place a writer signs in with
/// Google, over the account session owner of the active backend. Android's Settings pattern —
/// the signed-in text replaces the button while the stored session belongs to an account, and
/// a build with no Google client id shows the disabled button with the not-configured text.
struct SettingsView: View {
    private let model: AppModel

    /// This build's Google client id, from the `PMGoogleClientID` Info.plist key (empty by
    /// default; a Debug launch argument can override it — see `GoogleClientId`). An empty
    /// client id disables sign-in outright.
    private let googleClientId: String

    /// The account session owner a test hands in to replace the one the model's session
    /// holds, or nil for an ordinary launch.
    private let injectedAccountSession: IOSAccountSession?

    /// The account session owner of the active backend (GH-313): the owner the session
    /// itself holds — Android's pattern, one owner per backend, built once when first
    /// read — or nil when no backend is configured. Reading it here instead of building
    /// an owner in `init` keeps nothing running at construction: a `NavigationLink`
    /// destination is evaluated without this screen being shown, and an owner built in
    /// `init` would read the Keychain on every such evaluation and give a reopened
    /// screen a second owner whose `isSigningIn` guard covers nothing.
    private var accountSession: IOSAccountSession? {
        injectedAccountSession ?? model.session?.account
    }

    @Environment(\.dismiss) private var dismiss

    @State private var address: String
    @State private var visibility: TargetVisibility
    @State private var validationMessage: String?

    /// - Parameter injectedAccountSession: the account session owner to use
    ///   instead of the one derived from the model's session. A test hands in
    ///   an owner it prepared (a fake exchange over an in-memory store); an
    ///   ordinary launch derives the owner from the active backend.
    init(model: AppModel,
         googleClientId: String = GoogleClientId.current(),
         injectedAccountSession: IOSAccountSession? = nil) {
        self.model = model
        self.googleClientId = googleClientId
        self.injectedAccountSession = injectedAccountSession
        // Prefilled with the address as it was typed, not as the cache normalized it, so
        // reopening Settings never shows a spelling the user never wrote.
        _address = State(initialValue: model.settings.baseURL ?? "")
        _visibility = State(initialValue: model.settings.targets)
    }

    var body: some View {
        Form {
            Section(LocalizedStringResource("settings.backend").resolved) {
                // The placeholder doubles as the field's explicit accessible
                // name (GH-72), so the field is named the same way in every
                // state.
                let placeholder =
                    LocalizedStringResource("settings.address.placeholder").resolved
                // The field itself is at least 44 points tall (GH-72, AC4), so
                // all of it focuses on tap.
                AddressTextField(placeholder: placeholder,
                                 identifier: "settings.address",
                                 text: $address)
                    .accessibilityLabel(placeholder)
                Text(LocalizedStringResource("settings.backend.help").resolved)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

            Section(LocalizedStringResource("settings.targets.title").resolved) {
                // At least 44 points tall on every iOS version (GH-72, AC4).
                TallSegmentedControl(
                    label: LocalizedStringResource("settings.targets.label").resolved,
                    identifier: "settings.visibility",
                    segments: [
                        .init(value: TargetVisibility.both,
                              title: LocalizedStringResource("settings.targets.both").resolved),
                        .init(value: .german,
                              title: LocalizedStringResource("settings.targets.german").resolved),
                        .init(value: .english,
                              title: LocalizedStringResource("settings.targets.english").resolved),
                    ],
                    selection: $visibility)
                Text(LocalizedStringResource("settings.targets.help").resolved)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

            accountSection

            Section {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button(action: save) {
                    Text(LocalizedStringResource("common.save").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("settings.save")
                if let validationMessage {
                    Text(validationMessage)
                        .foregroundStyle(.red)
                        .accessibilityIdentifier("settings.validationMessage")
                }
            }
        }
        .navigationTitle(LocalizedStringResource("settings.title").resolved)
    }

    /// The Account section (GH-313), on Android's `AccountSection` pattern:
    ///
    /// - a signed-in session shows only the `account.signedIn` text — the
    ///   sign-in button is gone, not disabled — and only a stored *account*
    ///   session reaches that state (an anonymous credential never does);
    /// - while signed out the `account.signIn` button starts the exchange,
    ///   disabled while an attempt is in flight, and disabled outright when
    ///   the build carries no Google client id — where the section also says
    ///   the feature is not configured (`account.notConfigured`);
    /// - a failed attempt shows the generic `account.error` text; the stored
    ///   session survives every failure except the nonce route's 401, which
    ///   `IOSAccountSession` clears itself.
    @ViewBuilder
    private var accountSection: some View {
        let configured = !googleClientId.isEmpty
        let signedIn = accountSession?.isSignedIn == true
        let canAttempt = accountSession != nil
            && configured
            && !(accountSession?.isSigningIn ?? false)
        Section(LocalizedStringResource("account.title").resolved) {
            if signedIn {
                Text(LocalizedStringResource("account.signedIn").resolved)
                    .accessibilityIdentifier("account.signedIn")
            } else {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // the same rule the Save button follows.
                Button(action: signIn) {
                    Text(LocalizedStringResource("account.signIn").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .disabled(!canAttempt)
                .accessibilityIdentifier("account.signIn")
                if !configured {
                    Text(LocalizedStringResource("account.notConfigured").resolved)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("account.notConfigured")
                }
            }
            if accountSession?.hasFailed == true {
                Text(LocalizedStringResource("account.error").resolved)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("account.error")
            }
        }
    }

    /// Start the sign-in exchange over the production ID-token provider:
    /// Google Sign-In carrying the server's nonce, with this build's client id
    /// as the audience. The session owner decides the rest — the route order,
    /// the stored session, and what a failure changes.
    ///
    /// The sign-in belongs to the backend it was started against: its task is
    /// registered with that session's cancellations, so replacing or clearing
    /// the backend retires the sign-in with it instead of letting it continue
    /// (or write) after the backend it started on is gone. A cancelled sign-in
    /// is not a failure — `IOSAccountSession` shows nothing for it.
    private func signIn() {
        guard let accountSession else { return }
        let clientId = googleClientId
        let task = Task {
            await accountSession.signIn(idTokenProvider: GoogleIdTokenProvider(clientId: clientId))
        }
        model.session?.registerCancellation { task.cancel() }
    }

    /// Commit what is on the screen.
    ///
    /// An empty field means no backend, and trimming is this screen's doing rather than the
    /// validator's: copy-pasted whitespace is not part of the address the user meant. Anything
    /// the validator refuses is reported here and changes nothing else (AC4).
    private func save() {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        let requested = AppSettings(baseURL: trimmed.isEmpty ? nil : trimmed,
                                    targets: visibility)
        do {
            try model.apply(requested)
        } catch let error as ClientConfigurationError {
            validationMessage = Self.message(for: error)
            return
        } catch {
            validationMessage = LocalizedStringResource(
                "settings.error.unknown \(error.localizedDescription)").resolved
            return
        }
        validationMessage = nil
        dismiss()
    }

    /// The user-facing reason for a refusal, wording the fix rather than the
    /// rule. Every message is a catalog key with the refused value as an
    /// interpolated argument (GH-71): the wording is localized, and the
    /// value the validator refused travels verbatim.
    private static func message(for error: ClientConfigurationError) -> String {
        switch error {
        case let .invalidBaseURL(value):
            LocalizedStringResource("settings.error.invalidBaseURL \(value)").resolved
        case let .schemeNotAllowed(scheme) where scheme == "http":
            LocalizedStringResource("settings.error.hostNotAllowedByPolicy \(scheme)").resolved
        case let .schemeNotAllowed(scheme):
            LocalizedStringResource("settings.error.schemeNotAllowed \(scheme)").resolved
        case let .invalidHost(host):
            LocalizedStringResource("settings.error.invalidHost \(host)").resolved
        case let .invalidPort(port):
            LocalizedStringResource("settings.error.invalidPort \(port)").resolved
        case .credentialsNotAllowed:
            LocalizedStringResource("settings.error.credentialsNotAllowed").resolved
        case .queryNotAllowed:
            LocalizedStringResource("settings.error.queryNotAllowed").resolved
        case .fragmentNotAllowed:
            LocalizedStringResource("settings.error.fragmentNotAllowed").resolved
        case let .hostNotAllowedByPolicy(host):
            LocalizedStringResource("settings.error.hostNotAllowedByPolicy \(host)").resolved
        case let .invalidDeadline(field, value):
            // The deadline travels as the string the sentence always carried,
            // so the localized composition cannot reformat it.
            LocalizedStringResource(
                "settings.error.invalidDeadline \(field) \(String(describing: value))")
                .resolved
        }
    }
}
