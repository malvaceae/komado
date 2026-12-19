import AppKit
import ApplicationServices
import CoreGraphics
import ScreenCaptureKit
import LiveKitWebRTC
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class WindowActionsTests: DesktopTestCase {
    @MainActor func testClosingMovedUntitledWindowUsesTheListedReference() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess(), CGDisplayIsActive(CGMainDisplayID()) != 0 else {
            throw XCTSkip("Accessibility, screen capture and an active display are required")
        }
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", #"""
            import AppKit
            final class Delegate: NSObject, NSWindowDelegate {
                let marker: URL
                init(marker: URL) { self.marker = marker }
                func windowWillClose(_ notification: Notification) {
                    try? Data().write(to: marker, options: .atomic)
                }
            }
            let root = URL(fileURLWithPath: CommandLine.arguments.last!)
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            let delegates = (0..<2).map { Delegate(marker: root.appending(path: "closed-\($0)")) }
            let windows = delegates.enumerated().map { index, delegate in
                let window = NSWindow(contentRect: CGRect(x: 100 + index * 350, y: 90, width: 310, height: 220),
                                      styleMask: [.titled, .closable], backing: .buffered, defer: false)
                window.delegate = delegate
                window.isReleasedWhenClosed = false
                window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
                window.orderBack(nil)
                window.display()
                return window
            }
            try Data(String(windows[0].windowNumber).utf8).write(to: root.appending(path: "selected"), options: .atomic)
            let timer = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { _ in
                Task { @MainActor in
                    guard (try? FileManager.default.removeItem(at: root.appending(path: "swap"))) != nil else { return }
                    let first = windows[0].frame
                    windows[0].setFrame(windows[1].frame, display: true)
                    windows[1].setFrame(first, display: true)
                    try? Data().write(to: root.appending(path: "swapped"), options: .atomic)
                }
            }
            withExtendedLifetime((delegates, timer)) { app.run() }
            """#, directory.path]
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        let pid = helper.processIdentifier
        let selected = directory.appending(path: "selected")
        let swapped = directory.appending(path: "swapped")
        let closedTarget = directory.appending(path: "closed-0")
        let closedOther = directory.appending(path: "closed-1")
        var windows: [SCWindow] = []
        for _ in 0..<80 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            windows = content.windows.filter { $0.owningApplication?.processID == pid && $0.isOnScreen && $0.frame.width == 310 }
            if windows.count == 2, FileManager.default.fileExists(atPath: selected.path) { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        let id = try XCTUnwrap(UInt32(String(contentsOf: selected, encoding: .utf8)))
        let target = try XCTUnwrap(windows.first { $0.windowID == id })
        XCTAssertEqual(windows.count, 2)
        XCTAssertTrue(windows.allSatisfy { $0.title?.isEmpty != false })
        let listed = try await WindowCatalog.all()
        let reference = try XCTUnwrap(listed.first { $0.info.id == id }?.accessibility)
        try Data().write(to: directory.appending(path: "swap"))
        for _ in 0..<40 where !FileManager.default.fileExists(atPath: swapped.path) {
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: swapped.path))

        XCTAssertFalse(WindowActions.perform(.close, window: target, windows: windows))
        XCTAssertTrue(WindowActions.perform(.close, window: target, windows: windows, reference: reference))
        for _ in 0..<40 {
            if FileManager.default.fileExists(atPath: closedTarget.path) || FileManager.default.fileExists(atPath: closedOther.path) { break }
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: closedTarget.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: closedOther.path))
    }

    @MainActor func testVisibleWindowsReuseAccessibilityFrames() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess(), CGDisplayIsActive(CGMainDisplayID()) != 0 else {
            throw XCTSkip("Accessibility, screen capture and an active display are required")
        }
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.environment = ProcessInfo.processInfo.environment.merging(["KOMADO_WINDOW_LOOKUP_TEST": directory.path]) { _, test in test }
        helper.arguments = ["-e", #"""
            import AppKit
            final class ProbeWindow: NSWindow {
                static var frameReads = 0
                override func accessibilityFrame() -> NSRect {
                    Self.frameReads += 1
                    return super.accessibilityFrame()
                }
            }
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            let windows = (0..<16).map { index in
                let x = 100 + CGFloat(index < 4 ? 0 : index) * 14
                let window = ProbeWindow(contentRect: NSRect(x: x, y: 110, width: 320, height: 240),
                                         styleMask: [.titled, .closable], backing: .buffered, defer: false)
                window.title = "Komado lookup fixture \(index)"
                window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
                window.orderBack(nil)
                window.display()
                return window
            }
            let test = URL(fileURLWithPath: ProcessInfo.processInfo.environment["KOMADO_WINDOW_LOOKUP_TEST"]!)
            Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { _ in
                let reset = test.appending(path: "reset")
                if FileManager.default.fileExists(atPath: reset.path) {
                    ProbeWindow.frameReads = 0
                    try? FileManager.default.removeItem(at: reset)
                }
                let report = test.appending(path: "report")
                if FileManager.default.fileExists(atPath: report.path) {
                    try? Data(String(ProbeWindow.frameReads).utf8).write(to: test.appending(path: "count"), options: .atomic)
                    try? FileManager.default.removeItem(at: report)
                }
            }
            withExtendedLifetime(windows) { app.run() }
            """#]
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        let pid = helper.processIdentifier
        var windows: [SCWindow] = []
        for _ in 0..<100 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            windows = content.windows.filter { $0.owningApplication?.processID == pid && $0.isOnScreen && $0.frame.width == 320 }
            if windows.count == 16 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(windows.count, 16)

        let reset = directory.appending(path: "reset")
        try Data().write(to: reset)
        for _ in 0..<40 where FileManager.default.fileExists(atPath: reset.path) {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: reset.path))
        let matches = WindowActions.visibleElements(processID: pid, among: windows)
        try Data().write(to: directory.appending(path: "report"))
        let count = directory.appending(path: "count")
        for _ in 0..<40 where !FileManager.default.fileExists(atPath: count.path) {
            try await Task.sleep(for: .milliseconds(50))
        }
        let reads = try XCTUnwrap(Int(String(contentsOf: count, encoding: .utf8)))
        XCTAssertGreaterThan(reads, 0)
        XCTAssertLessThanOrEqual(reads, windows.count * 4)
        XCTAssertEqual(matches.count, windows.count)
        for window in windows {
            let element = try XCTUnwrap(matches[window.windowID])
            var title: CFTypeRef?
            XCTAssertEqual(AXUIElementCopyAttributeValue(element, kAXTitleAttribute as CFString, &title), .success)
            XCTAssertEqual(title as? String, window.title)
        }
    }

    @MainActor func testClosingAnUnresponsiveWindowReturnsBeforeTheAppRecovers() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess(), CGDisplayIsActive(CGMainDisplayID()) != 0 else {
            throw XCTSkip("Accessibility, screen capture and an active display are required")
        }
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let request = directory.appending(path: "pause")
        let paused = directory.appending(path: "paused")
        let recovered = directory.appending(path: "recovered")
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.environment = ProcessInfo.processInfo.environment.merging(["KOMADO_WINDOW_ACTION_TEST": directory.path]) { _, test in test }
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            let window = NSWindow(contentRect: NSRect(x: 150, y: 150, width: 400, height: 260),
                                  styleMask: [.titled, .closable], backing: .buffered, defer: false)
            window.title = "Komado unresponsive window test"
            window.isReleasedWhenClosed = false
            window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
            window.orderBack(nil)
            let test = URL(fileURLWithPath: ProcessInfo.processInfo.environment["KOMADO_WINDOW_ACTION_TEST"]!)
            Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { timer in
                guard FileManager.default.fileExists(atPath: test.appending(path: "pause").path) else { return }
                timer.invalidate()
                try? Data().write(to: test.appending(path: "paused"), options: .atomic)
                Thread.sleep(forTimeInterval: 4)
                try? Data().write(to: test.appending(path: "recovered"), options: .atomic)
            }
            app.run()
            """]
        try helper.run()
        let pid = helper.processIdentifier
        defer {
            if helper.isRunning {
                helper.terminate()
                helper.waitUntilExit()
            }
        }
        var ready: (window: SCWindow, windows: [SCWindow])?
        for _ in 0..<100 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            if let window = content.windows.first(where: { $0.owningApplication?.processID == pid && $0.frame.width == 400 }),
               WindowActions.element(for: window, among: content.windows) != nil {
                ready = (window, content.windows)
                break
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        let target = try XCTUnwrap(ready)
        try Data().write(to: request)
        for _ in 0..<30 where !FileManager.default.fileExists(atPath: paused.path) {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: paused.path))

        let started = ContinuousClock.now
        let closed = WindowActions.perform(.close, window: target.window, windows: target.windows)
        XCTAssertLessThan(started.duration(to: .now), .milliseconds(1400))
        XCTAssertFalse(closed)

        for _ in 0..<100 where !FileManager.default.fileExists(atPath: recovered.path) {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: recovered.path))
        if !closed {
            XCTAssertTrue(WindowActions.perform(.close, window: target.window, windows: target.windows))
        }
    }

    @MainActor func testCloseRespectsApplicationRefusal() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess() else { throw XCTSkip("Accessibility and screen capture permissions are required") }
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            final class Delegate: NSObject, NSWindowDelegate {
                func windowShouldClose(_ sender: NSWindow) -> Bool { false }
            }
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            let delegate = Delegate()
            let window = NSWindow(contentRect: NSRect(x: 150, y: 150, width: 450, height: 300), styleMask: [.titled, .resizable, .closable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.delegate = delegate
            window.title = "Komado refusal test"; window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            app.run()
            """]
        helper.standardOutput = FileHandle.nullDevice; helper.standardError = FileHandle.nullDevice
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        var initial: ControlWindowSnapshot?
        for _ in 0..<150 {
            initial = ControlWindowSnapshot.onScreen()?.first { $0.processID == helper.processIdentifier && $0.bounds.width >= 300 }
            if initial != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let id = try XCTUnwrap(initial).id
        try await Task.sleep(for: .seconds(2))
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        let window = try XCTUnwrap(content.windows.first { $0.windowID == id && $0.owningApplication?.processID == helper.processIdentifier })
        XCTAssertTrue(WindowActions.perform(.close, window: window, windows: content.windows))
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertTrue(try XCTUnwrap(ControlWindowSnapshot.onScreen()).contains { $0.id == id })
    }

    @MainActor func testMinimizesRestoresAndClosesSelectedWindowInOtherProcess() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess() else { throw XCTSkip("Accessibility and screen capture permissions are required") }
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            final class Window: NSWindow {
                override func accessibilityTitle() -> String? { "Komado window action test (CPU)" }
            }
            let window = Window(contentRect: NSRect(x: 150, y: 150, width: 450, height: 300), styleMask: [.titled, .resizable, .closable, .miniaturizable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false
            window.title = "Komado window action test"
            let hidden = NSWindow(contentRect: NSRect(x: 170, y: 180, width: 250, height: 120),
                                  styleMask: .titled, backing: .buffered, defer: false)
            hidden.title = "Komado hidden panel"
            hidden.animationBehavior = .none
            hidden.orderBack(nil)
            hidden.orderOut(nil)
            window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            app.run()
            """]
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        var initial: ControlWindowSnapshot?
        for _ in 0..<150 {
            initial = ControlWindowSnapshot.onScreen()?.first { $0.processID == helper.processIdentifier && $0.bounds.width >= 300 }
            if initial != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let id = try XCTUnwrap(initial).id
        try await Task.sleep(for: .seconds(2))
        var content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        var window = try XCTUnwrap(content.windows.first { $0.windowID == id && $0.owningApplication?.processID == helper.processIdentifier })
        let target = try XCTUnwrap(WindowActions.element(for: window, among: content.windows))
        var title: CFTypeRef?
        XCTAssertEqual(AXUIElementCopyAttributeValue(target, kAXTitleAttribute as CFString, &title), .success)
        XCTAssertNotEqual(title as? String, window.title)
        XCTAssertTrue(WindowActions.perform(.minimize, window: window, windows: content.windows))
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id }) == false { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertFalse(try XCTUnwrap(ControlWindowSnapshot.onScreen()).contains { $0.id == id })
        content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        window = try XCTUnwrap(content.windows.first { $0.windowID == id && $0.owningApplication?.processID == helper.processIdentifier })
        XCTAssertFalse(window.isOnScreen)
        let minimizedWindows = try await WindowCatalog.all()
        XCTAssertFalse(minimizedWindows.contains { $0.processID == helper.processIdentifier && $0.info.title == "Komado hidden panel" })
        let minimized = try XCTUnwrap(minimizedWindows.first { $0.info.id == id })
        XCTAssertFalse(minimized.info.onScreen)
        XCTAssertTrue(WindowActions.perform(.restore, window: window, windows: content.windows))
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id }) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(try XCTUnwrap(ControlWindowSnapshot.onScreen()).contains { $0.id == id })
        try await Task.sleep(for: .seconds(1))
        content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        window = try XCTUnwrap(content.windows.first { $0.windowID == id && $0.owningApplication?.processID == helper.processIdentifier })
        XCTAssertTrue(window.isOnScreen)
        let restoredWindows = try await WindowCatalog.all()
        let restored = try XCTUnwrap(restoredWindows.first { $0.info.id == id })
        XCTAssertTrue(restored.info.onScreen)
        let factory = MediaFactory.create(), route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(window: window, displays: content.displays, source: factory.videoSource(forScreenCast: true), route: route) { _ in }
        for _ in 0..<50 {
            if capture.frameMapping != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNotNil(capture.frameMapping)
        try await capture.stop()
        content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        window = try XCTUnwrap(content.windows.first { $0.windowID == id && $0.owningApplication?.processID == helper.processIdentifier })
        let element = try XCTUnwrap(WindowActions.element(for: window, among: content.windows))
        let control = WindowControlSafety(target: try XCTUnwrap(initial), accessibilityElement: element)
        let actions: [PointerInput.Action] = [.click(.left), .drag(.begin), .scroll(horizontal: 0, vertical: 1)]
        for action in actions { XCTAssertTrue(control.canStart(action)) }
        XCTAssertTrue(WindowActions.perform(.close, window: window, windows: content.windows))
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id }) == false { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertFalse(try XCTUnwrap(ControlWindowSnapshot.onScreen()).contains { $0.id == id })
        for action in actions { XCTAssertFalse(control.canStart(action)) }
    }
}
