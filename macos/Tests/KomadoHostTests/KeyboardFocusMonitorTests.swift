import AppKit
import ApplicationServices
import Foundation
import KomadoCore
import XCTest
@testable import KomadoHost

final class KeyboardFocusMonitorTests: XCTestCase {
    @MainActor func testTracksFocusedTextAndSecureFields() async throws {
        guard AXIsProcessTrusted() else { throw XCTSkip("Accessibility permission is required") }
        let prior = NSWorkspace.shared.frontmostApplication
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("komado-focus-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let root = URL(fileURLWithPath: CommandLine.arguments[1])
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            let window = NSWindow(contentRect: NSRect(x: 150, y: 150, width: 360, height: 180),
                                  styleMask: [.titled, .closable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false
            window.title = "Komado入力欄検証"
            let view = NSView(frame: NSRect(x: 0, y: 0, width: 360, height: 180))
            let normal = NSTextField(frame: NSRect(x: 20, y: 80, width: 280, height: 28))
            let secure = NSSecureTextField(frame: NSRect(x: 20, y: 40, width: 280, height: 28))
            view.addSubview(normal)
            view.addSubview(secure)
            window.contentView = view
            window.makeKeyAndOrderFront(nil)
            window.makeFirstResponder(secure)
            let timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { _ in
                for (name, field) in [("normal", normal), ("secure", secure)] {
                    let path = root.appendingPathComponent(name)
                    if (try? FileManager.default.removeItem(at: path)) != nil { window.makeFirstResponder(field) }
                }
            }
            FileManager.default.createFile(atPath: root.appendingPathComponent("ready").path, contents: Data())
            app.run()
            timer.invalidate()
            """, directory.path]
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        try helper.run()
        defer {
            if helper.isRunning { helper.terminate(); helper.waitUntilExit() }
            if let prior { _ = prior.activate(options: [.activateAllWindows]) }
            try? FileManager.default.removeItem(at: directory)
        }

        func wait(_ condition: @MainActor () -> Bool) async throws {
            for _ in 0..<120 {
                if condition() { return }
                try await Task.sleep(for: .milliseconds(100))
            }
            XCTFail("Timed out waiting for the focused input field")
        }
        try await wait { FileManager.default.fileExists(atPath: directory.appendingPathComponent("ready").path) }
        _ = NSRunningApplication(processIdentifier: helper.processIdentifier)?.activate(options: [.activateAllWindows])
        try await wait { NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier }
        var received: [KeyboardInputType] = []
        let monitor = KeyboardFocusMonitor { received.append($0) }
        monitor.start()
        defer { monitor.stop() }
        try await wait { received.last == .secure }
        try Data().write(to: directory.appendingPathComponent("normal"), options: .atomic)
        try await wait { received.last == .text }
        try Data().write(to: directory.appendingPathComponent("secure"), options: .atomic)
        try await wait { received.last == .secure }
    }
}
