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
struct SettingsView: View {
    private let model: AppModel

    @Environment(\.dismiss) private var dismiss

    @State private var address: String
    @State private var visibility: TargetVisibility
    @State private var validationMessage: String?

    init(model: AppModel) {
        self.model = model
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
                // The field's tappable area is at least 44 points tall
                // (GH-72, AC4).
                TextField(placeholder, text: $address)
                    .keyboardType(.URL)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .accessibilityLabel(placeholder)
                    .accessibilityIdentifier("settings.address")
                    .frame(minHeight: 44)
                    .contentShape(Rectangle())
                Text(LocalizedStringResource("settings.backend.help").resolved)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

            Section(LocalizedStringResource("settings.targets.title").resolved) {
                Picker(LocalizedStringResource("settings.targets.label").resolved,
                       selection: $visibility) {
                    Text(LocalizedStringResource("settings.targets.both").resolved)
                        .tag(TargetVisibility.both)
                    Text(LocalizedStringResource("settings.targets.german").resolved)
                        .tag(TargetVisibility.german)
                    Text(LocalizedStringResource("settings.targets.english").resolved)
                        .tag(TargetVisibility.english)
                }
                .pickerStyle(.segmented)
                // The system's large control size gives the segmented control
                // its accessibility hit height (GH-72, AC4); the UI test
                // measures the rendered control rather than a reflected frame.
                .controlSize(.large)
                .accessibilityIdentifier("settings.visibility")
                Text(LocalizedStringResource("settings.targets.help").resolved)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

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
