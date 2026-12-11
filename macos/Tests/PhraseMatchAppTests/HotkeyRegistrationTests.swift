import Foundation
import Testing

@testable import PhraseMatchApp

/// Coverage for the hotkey registration failure paths (T-010): when the
/// shortcut cannot be registered, the status menu must name the unavailable
/// combination and point at the "Look up" fallback (plan §10).
@MainActor
@Suite struct HotkeyRegistrationTests {
    /// A duplicate in-process registration is the closest headless analogue
    /// of another application holding the shortcut: `RegisterEventHotKey`
    /// rejects the combination, and the failure must report the shortcut and
    /// the menu fallback, leaving nothing registered behind.
    @Test func duplicateRegistrationFailsAndReportsTheShortcut() throws {
        let first = HotkeyRegistration { }
        try first.register()
        #expect(first.isRegistered)
        defer { first.unregister() }

        let second = HotkeyRegistration { }
        var failure: HotkeyRegistrationError?
        do {
            try second.register()
        } catch let error as HotkeyRegistrationError {
            failure = error
        }
        let unwrapped = try #require(failure, "duplicate registration should fail")

        // A failed registration must not leak the event handler or hotkey.
        #expect(second.isRegistered == false)

        // The status-menu message names the shortcut and the fallback route.
        let message = unwrapped.description
        #expect(message.contains(HotkeyRegistration.defaultShortcutDescription))
        #expect(message.contains("Look up"))
    }

    /// The cross-process case the in-process duplicate cannot cover: a
    /// *separate* process holding ⌃⌥⇧P must make this process's exclusive
    /// registration fail with a reportable conflict, so the status menu names
    /// the unavailable shortcut instead of HIToolbox silently suppressing
    /// delivery of an "successful" registration.
    @Test func crossProcessHolderMakesRegistrationFail() throws {
        let holder = try ShortcutConflictHolder.start()
        defer { holder.stop() }

        let registration = HotkeyRegistration { }
        var failure: HotkeyRegistrationError?
        do {
            try registration.register()
        } catch let error as HotkeyRegistrationError {
            failure = error
        }
        let reported = try #require(
            failure,
            """
            registration should fail while a separate process holds \
            \(HotkeyRegistration.defaultShortcutDescription) \
            (holder status: \(holder.statusLine))
            """
        )
        guard case .hotKey = reported else {
            Issue.record("expected a hot-key conflict failure, got \(reported)")
            return
        }
        // A failed registration must not leak the event handler or hotkey.
        #expect(registration.isRegistered == false)

        // The status-menu message names the shortcut and the fallback route.
        let message = reported.description
        #expect(message.contains(HotkeyRegistration.defaultShortcutDescription))
        #expect(message.contains("Look up"))
    }

    /// Both failure kinds name the shortcut so the user can identify the
    /// unavailable combination even without an OSStatus lookup.
    @Test func failureMessagesNameTheShortcutAndFallback() {
        for error in [
            HotkeyRegistrationError.eventHandler(-50),
            HotkeyRegistrationError.hotKey(-9878),
        ] {
            let message = error.description
            #expect(message.contains(HotkeyRegistration.defaultShortcutDescription))
            #expect(message.contains("Look up"))
        }
    }
}

// MARK: - Cross-process shortcut holder

/// Source of the helper process that holds the default shortcut. Compiled
/// with the toolchain running the tests and executed by
/// `ShortcutConflictHolder`; kept as a string so the check needs no extra
/// executable target (T-010 limits manifest changes to the test targets).
///
/// The helper reports its outcome through a status *file* rather than
/// stdout: in the worker sandbox a blocked pipe read on the parent side did
/// not reliably wake when the child wrote, while file writes were visible
/// immediately.
private let shortcutHolderSource = #"""
import Carbon.HIToolbox
import Foundation

// ⌃⌥⇧P, registered exclusively like PhraseMatch registers it.
let statusURL = URL(fileURLWithPath: CommandLine.arguments[1])

func report(_ message: String) {
    try? message.write(to: statusURL, atomically: true, encoding: .utf8)
}

let keyCode: UInt32 = 35 // kVK_ANSI_P
let modifiers: UInt32 = UInt32(controlKey) | UInt32(optionKey) | UInt32(shiftKey)

var eventType = EventTypeSpec(
    eventClass: OSType(kEventClassKeyboard),
    eventKind: UInt32(kEventHotKeyPressed)
)
var handler: EventHandlerRef?
let installStatus = InstallEventHandler(
    GetEventDispatcherTarget(),
    { _, _, _ in noErr },
    1,
    &eventType,
    nil,
    &handler
)
guard installStatus == noErr else {
    report("INSTALL-FAILED \(installStatus)")
    exit(1)
}

var ref: EventHotKeyRef?
let status = RegisterEventHotKey(
    keyCode,
    modifiers,
    EventHotKeyID(signature: 0x504D_484B, id: 99),
    GetEventDispatcherTarget(),
    UInt32(kEventHotKeyExclusive),
    &ref
)
guard status == noErr, ref != nil else {
    report("REGISTER-FAILED \(status)")
    exit(1)
}

report("READY")
RunLoop.main.run()
"""#

/// Failure modes of starting the helper process.
private enum HolderError: Error, CustomStringConvertible {
    case compilationFailed(Int32, String)
    case timeout
    case noStatusLine(String)

    var description: String {
        switch self {
        case .compilationFailed(let status, let diagnostics):
            return "shortcut holder compilation failed (status \(status)): \(diagnostics)"
        case .timeout:
            return "shortcut holder produced no status line within the timeout"
        case .noStatusLine(let diagnostics):
            return "shortcut holder exited without a status line: \(diagnostics)"
        }
    }
}

/// Launches a separate process that registers ⌃⌥⇧P exclusively and stays
/// alive: the headless stand-in for "another application holds the
/// shortcut". The helper is compiled with the toolchain selected for the
/// current process (`xcrun` honours `DEVELOPER_DIR`).
private struct ShortcutConflictHolder {
    /// The helper's reported status: `READY` when it holds the shortcut,
    /// `REGISTER-FAILED <status>` or `INSTALL-FAILED <status>` otherwise. A
    /// `FAILED` status means something *else* already holds the combination;
    /// the conflict assertion in the test still applies in that case.
    let statusLine: String

    private let process: Process
    private let directory: URL

    static func start(timeout: TimeInterval = 60) throws -> ShortcutConflictHolder {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent(
                "phrasematch-hotkey-holder-\(UUID().uuidString)",
                isDirectory: true
            )
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

        let sourceURL = directory.appendingPathComponent("ShortcutHolder.swift")
        try shortcutHolderSource.write(to: sourceURL, atomically: true, encoding: .utf8)
        let binaryURL = directory.appendingPathComponent("shortcut-holder")
        let statusURL = directory.appendingPathComponent("status.txt")
        let stderrURL = directory.appendingPathComponent("stderr.log")

        // Compile the helper with the selected toolchain (CLT in this
        // project's setup).
        let compile = Process()
        compile.executableURL = URL(fileURLWithPath: "/usr/bin/xcrun")
        compile.arguments = ["swiftc", sourceURL.path, "-o", binaryURL.path]
        let compileStderr = Pipe()
        compile.standardError = compileStderr
        try compile.run()
        compile.waitUntilExit()
        guard compile.terminationStatus == 0 else {
            let diagnostics = String(
                data: compileStderr.fileHandleForReading.readDataToEndOfFile(),
                encoding: .utf8
            ) ?? "<no compiler output>"
            throw HolderError.compilationFailed(compile.terminationStatus, diagnostics)
        }

        // Run the helper; it writes its status file before entering its run
        // loop and then keeps the shortcut until stopped.
        let process = Process()
        process.executableURL = binaryURL
        process.arguments = [statusURL.path]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle(forWritingAtPath: stderrURL.path) ?? FileHandle.nullDevice
        try process.run()

        let statusLine = try pollStatusFile(
            statusURL,
            stderrURL: stderrURL,
            process: process,
            timeout: timeout
        )
        return ShortcutConflictHolder(statusLine: statusLine, process: process, directory: directory)
    }

    /// Poll the helper's status file until it reports, the helper exits
    /// without reporting, or the deadline passes.
    private static func pollStatusFile(
        _ statusURL: URL,
        stderrURL: URL,
        process: Process,
        timeout: TimeInterval
    ) throws -> String {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let contents = try? String(contentsOf: statusURL, encoding: .utf8) {
                let statusLine = contents.trimmingCharacters(in: .whitespacesAndNewlines)
                if !statusLine.isEmpty {
                    return statusLine
                }
            }
            if !process.isRunning { break }
            Thread.sleep(forTimeInterval: 0.05)
        }

        let diagnostics = (try? String(contentsOf: stderrURL, encoding: .utf8)) ?? "<no stderr>"
        if process.isRunning {
            process.terminate()
            throw HolderError.timeout
        }
        throw HolderError.noStatusLine(diagnostics)
    }

    /// Terminate the helper and remove its temporary directory.
    func stop() {
        if process.isRunning {
            process.terminate()
        }
        process.waitUntilExit()
        try? FileManager.default.removeItem(at: directory)
    }
}