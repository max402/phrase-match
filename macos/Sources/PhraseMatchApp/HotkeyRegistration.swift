import Carbon
import Carbon.HIToolbox
import Foundation

/// Failure modes of system-wide hotkey registration, with user-facing text
/// for the status menu (see plan §10: report registration failure and offer
/// the menu-bar fallback instead of failing silently).
enum HotkeyRegistrationError: Error, CustomStringConvertible {
    /// `InstallEventHandler` failed.
    case eventHandler(OSStatus)
    /// `RegisterEventHotKey` failed, most likely because another app holds
    /// the same shortcut.
    case hotKey(OSStatus)

    var description: String {
        // Name the shortcut so the user can identify the unavailable
        // combination, and point at the menu-bar fallback (plan §10).
        switch self {
        case .eventHandler(let status):
            return "Hotkey \(HotkeyRegistration.defaultShortcutDescription) failed (OSStatus \(status)). Use Look up in the menu."
        case .hotKey(let status):
            return "Shortcut \(HotkeyRegistration.defaultShortcutDescription) unavailable (OSStatus \(status)). Use Look up in the menu."
        }
    }
}

/// Identifier handed to `RegisterEventHotKey` so the Carbon event handler can
/// tell its own hotkey apart from other applications'.
private let hotKeyIdentifier: UInt32 = 1

/// Four-char signature for this app's hotkey (`"PMHK"`).
private let hotKeySignature: OSType = 0x504D_484B

/// Callback payload bridged from the C event handler into Swift. Created once
/// per registration and passed as the handler's user data pointer. Only ever
/// touched from the main thread (Carbon delivers hot-key events on the main
/// run loop, and the callback hops through `MainActor.assumeIsolated`).
private final class HotkeyCallbackContext: @unchecked Sendable {
    let onTrigger: @MainActor () -> Void

    init(_ onTrigger: @escaping @MainActor () -> Void) {
        self.onTrigger = onTrigger
    }
}

/// Carbon hot-key event handler. Non-capturing C function pointer; the
/// registration identity is checked through `EventHotKeyID`, and the trigger
/// closure arrives through `userData`.
private let hotKeyEventCallback: EventHandlerUPP = { _, event, userData in
    guard let event, let userData else { return noErr }

    var hotKeyID = EventHotKeyID()
    let status = GetEventParameter(
        event,
        EventParamName(kEventParamDirectObject),
        EventParamType(typeEventHotKeyID),
        nil,
        MemoryLayout<EventHotKeyID>.size,
        nil,
        &hotKeyID
    )
    guard status == noErr else { return OSStatus(eventNotHandledErr) }
    guard hotKeyID.signature == hotKeySignature, hotKeyID.id == hotKeyIdentifier else {
        return OSStatus(eventNotHandledErr)
    }

    let context = Unmanaged<HotkeyCallbackContext>.fromOpaque(userData).takeUnretainedValue()
    MainActor.assumeIsolated {
        context.onTrigger()
    }
    return noErr
}

/// Registers the single system-wide shortcut (⌃⌥⇧P by default) through
/// HIToolbox's `RegisterEventHotKey` and invokes a handler when it fires.
///
/// The shortcut works without Accessibility or Input Monitoring access; the
/// menu-bar "Look up" item remains as the fallback when registration fails.
@MainActor
final class HotkeyRegistration {
    /// Virtual key code for the P key (`kVK_ANSI_P`).
    static let defaultKeyCode: UInt32 = UInt32(kVK_ANSI_P)

    /// ⌃⌥⇧P: Control + Option + Shift, no Command.
    static let defaultModifiers: UInt32 =
        UInt32(controlKey) | UInt32(optionKey) | UInt32(shiftKey)

    /// Human-readable form of the default shortcut for the status menu.
    /// Non-isolated so `HotkeyRegistrationError.description` can name it.
    nonisolated static let defaultShortcutDescription = "⌃⌥⇧P"

    private let keyCode: UInt32
    private let modifiers: UInt32
    private let callbackContext: HotkeyCallbackContext

    private var hotKeyRef: EventHotKeyRef?
    private var eventHandlerRef: EventHandlerRef?

    var isRegistered: Bool { hotKeyRef != nil }

    init(
        keyCode: UInt32 = HotkeyRegistration.defaultKeyCode,
        modifiers: UInt32 = HotkeyRegistration.defaultModifiers,
        onTrigger: @escaping @MainActor () -> Void
    ) {
        self.keyCode = keyCode
        self.modifiers = modifiers
        self.callbackContext = HotkeyCallbackContext(onTrigger)
    }

    /// Install the event handler and register the system-wide hot key.
    /// Throws `HotkeyRegistrationError` when either step fails; the handler
    /// is removed again when hot-key registration fails so no handler leaks.
    func register() throws {
        guard !isRegistered else { return }

        var eventType = EventTypeSpec(
            eventClass: OSType(kEventClassKeyboard),
            eventKind: UInt32(kEventHotKeyPressed)
        )
        var handler: EventHandlerRef?
        let installStatus = InstallEventHandler(
            GetEventDispatcherTarget(),
            hotKeyEventCallback,
            1,
            &eventType,
            Unmanaged.passUnretained(callbackContext).toOpaque(),
            &handler
        )
        guard installStatus == noErr else {
            throw HotkeyRegistrationError.eventHandler(installStatus)
        }
        eventHandlerRef = handler

        let hotKeyID = EventHotKeyID(signature: hotKeySignature, id: hotKeyIdentifier)
        var ref: EventHotKeyRef?
        // Register exclusively: with options `0` a non-exclusive registration
        // can report success while another app's exclusive registration of
        // the same combination silently suppresses delivery, leaving
        // PhraseMatch showing no failure. Exclusive registration either
        // wins the combination or fails with a reportable OSStatus.
        let registerStatus = RegisterEventHotKey(
            keyCode,
            modifiers,
            hotKeyID,
            GetEventDispatcherTarget(),
            UInt32(kEventHotKeyExclusive),
            &ref
        )
        guard registerStatus == noErr else {
            if let handler { RemoveEventHandler(handler) }
            eventHandlerRef = nil
            throw HotkeyRegistrationError.hotKey(registerStatus)
        }
        hotKeyRef = ref
    }

    /// Unregister the hot key and remove the event handler. Safe to call
    /// when nothing is registered.
    func unregister() {
        if let hotKeyRef {
            UnregisterEventHotKey(hotKeyRef)
            self.hotKeyRef = nil
        }
        if let eventHandlerRef {
            RemoveEventHandler(eventHandlerRef)
            self.eventHandlerRef = nil
        }
    }
}