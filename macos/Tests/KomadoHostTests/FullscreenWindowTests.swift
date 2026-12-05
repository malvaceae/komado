import AppKit
import ApplicationServices
import CoreGraphics
import LiveKitWebRTC
import ScreenCaptureKit
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class FullscreenWindowTests: XCTestCase {
    @MainActor func testOtherSpaceWindowCanBeSelectedAndActivated() async throws {
        guard ProcessInfo.processInfo.environment["KOMADO_GUI_TESTS"] == "1" else { throw XCTSkip("Requires an interactive desktop") }
        guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { throw XCTSkip("Screen capture and accessibility permissions are required") }
        guard let prior = NSWorkspace.shared.frontmostApplication else { throw XCTSkip("A foreground application is required") }
        let anyInput = CGEventType(rawValue: UInt32.max)!
        guard CGEventSource.secondsSinceLastEventType(.hidSystemState, eventType: anyInput) >= 20 else {
            throw XCTSkip("The user is interacting with the desktop")
        }
        var lastInput = CGEventSource.counterForEventType(.hidSystemState, eventType: anyInput)
        func checkUserActivity() throws {
            guard CGEventSource.counterForEventType(.hidSystemState, eventType: anyInput) == lastInput else {
                throw XCTSkip("The user resumed interaction")
            }
        }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("komado-fullscreen-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        let anchor = Process()
        anchor.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        anchor.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared; app.setActivationPolicy(.regular)
            let window = NSWindow(contentRect: NSRect(x: 100, y: 100, width: 300, height: 200),
                styleMask: [.titled, .closable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.title = "Komado space test"
            window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/anchor", contents: Data())
            app.run()
            """, directory.path]
        anchor.standardOutput = FileHandle.nullDevice
        anchor.standardError = FileHandle.nullDevice
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            final class ProbeTarget: NSObject {
                @objc func clicked(_ sender: Any?) {
                    FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/clicked", contents: Data())
                }
            }
            let app = NSApplication.shared; app.setActivationPolicy(.regular)
            let menuBar = NSMenu()
            menuBar.addItem(NSMenuItem(title: "Komado test", action: nil, keyEquivalent: ""))
            let windowMenuItem = NSMenuItem(title: "Window", action: nil, keyEquivalent: "")
            let windowMenu = NSMenu(title: "Window")
            menuBar.addItem(windowMenuItem)
            windowMenuItem.submenu = windowMenu
            app.mainMenu = menuBar
            app.windowsMenu = windowMenu
            let target = ProbeTarget()
            let normal = NSWindow(contentRect: NSRect(x: 140, y: 140, width: 500, height: 350),
                styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
            normal.isReleasedWhenClosed = false; normal.title = "Komado normal window test"
            normal.orderFront(nil)
            let window = NSWindow(contentRect: NSRect(x: 100, y: 100, width: 600, height: 400),
                styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.title = "Komado full screen test"
            window.collectionBehavior = [.fullScreenPrimary]
            window.contentView = NSButton(title: "Click", target: target, action: #selector(ProbeTarget.clicked(_:)))
            window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            try? String(window.windowNumber).write(toFile: CommandLine.arguments[1] + "/id", atomically: true, encoding: .utf8)
            try? String(normal.windowNumber).write(toFile: CommandLine.arguments[1] + "/normal-id", atomically: true, encoding: .utf8)
            let observer = NotificationCenter.default.addObserver(forName: NSWindow.didEnterFullScreenNotification, object: window, queue: nil) { _ in
                FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/full", contents: Data())
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) { window.toggleFullScreen(nil) }
            app.run(); NotificationCenter.default.removeObserver(observer)
            """, directory.path]
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        defer {
            if CGEventSource.counterForEventType(.hidSystemState, eventType: anyInput) == lastInput,
               let foreground = NSWorkspace.shared.frontmostApplication?.processIdentifier,
               (helper.isRunning && foreground == helper.processIdentifier) || (anchor.isRunning && foreground == anchor.processIdentifier) {
                _ = prior.activate(options: [])
            }
            if helper.isRunning { helper.terminate(); helper.waitUntilExit() }
            if anchor.isRunning { anchor.terminate(); anchor.waitUntilExit() }
            try? FileManager.default.removeItem(at: directory)
        }
        func waitForMarker(_ name: String, seconds: Int = 10) async throws {
            let deadline = ContinuousClock.now + .seconds(seconds)
            let file = directory.appendingPathComponent(name)
            while !FileManager.default.fileExists(atPath: file.path) {
                try checkUserActivity()
                guard ContinuousClock.now < deadline else { throw NSError(domain: "The test helper did not produce " + name, code: 1) }
                try await Task.sleep(for: .milliseconds(100))
            }
        }
        try anchor.run()
        try await waitForMarker("anchor")
        try checkUserActivity()
        try helper.run()
        try await waitForMarker("full")
        let id = try XCTUnwrap(UInt32(try String(contentsOf: directory.appendingPathComponent("id"), encoding: .utf8)))
        let normalID = try XCTUnwrap(UInt32(try String(contentsOf: directory.appendingPathComponent("normal-id"), encoding: .utf8)))
        let fullscreen = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        XCTAssertTrue(try XCTUnwrap(fullscreen.windows.first { $0.windowID == id }).isOnScreen)
        try checkUserActivity()
        XCTAssertEqual(AXUIElementSetAttributeValue(AXUIElementCreateApplication(anchor.processIdentifier),
                                                     kAXFrontmostAttribute as CFString, kCFBooleanTrue), .success)
        var content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        for _ in 0..<50 {
            try checkUserActivity()
            if content.windows.first(where: { $0.windowID == id })?.isOnScreen == false { break }
            try await Task.sleep(for: .milliseconds(100))
            content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        }
        let window = try XCTUnwrap(content.windows.first { $0.windowID == id })
        guard !window.isOnScreen else { return XCTFail("The fixture window is still on the active Space") }
        let listed = try await WindowCatalog.all().contains { $0.info.id == id }
        XCTAssertTrue(listed)
        let retained = try XCTUnwrap(WindowActions.visibleElements(processID: helper.processIdentifier,
                                                                  among: content.windows)[normalID])
        try checkUserActivity()
        let active = try await FocusedWindow.bringOnScreen(window, windows: content.windows)
        let activeWindow = try XCTUnwrap(active)
        XCTAssertTrue(activeWindow.isOnScreen)
        XCTAssertEqual(NSWorkspace.shared.frontmostApplication?.processIdentifier, helper.processIdentifier)
        try checkUserActivity()
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "fullscreen-test")
        let frames = FrameCounter()
        track.add(frames)
        defer { track.remove(frames) }
        let route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(window: activeWindow, source: source, route: route) { _ in }
        defer { route.close(); Task { try? await capture.stop() } }
        for _ in 0..<50 {
            try checkUserActivity()
            if capture.frameMapping != nil && frames.value > 0 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let mapping = try XCTUnwrap(capture.frameMapping)
        XCTAssertGreaterThan(frames.value, 0)
        let currentContent = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        let normal = try XCTUnwrap(currentContent.windows.first { $0.windowID == normalID })
        XCTAssertFalse(normal.isOnScreen)
        XCTAssertNotNil(WindowActions.retainedElement(retained, for: normal, among: currentContent.windows))
        let other = try XCTUnwrap(WindowActions.element(for: activeWindow, among: currentContent.windows))
        XCTAssertNil(WindowActions.retainedElement(other, for: normal, among: currentContent.windows))
        let snapshot = ControlWindowSnapshot(id: id, processID: helper.processIdentifier, bounds: activeWindow.frame)
        let windows = try XCTUnwrap(ControlWindowSnapshot.onScreen())
        let safety = WindowControlSafety(target: snapshot)
        let current = try XCTUnwrap(safety.currentTarget(in: windows))
        let bounds = try XCTUnwrap(safety.captureBounds(for: current, mapping: mapping, windows: windows))
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: bounds))
        // ウインドウ全体を占めるボタンの左側を押し、画面中央の通知を避ける。
        let click = PointerClick(sequence: 1, captureRevision: 1, x: 200_000, y: 500_000, button: .left)
        var validator = PointerClickValidator()
        let point = try XCTUnwrap(validator.point(for: click, in: geometry, mapping: mapping))
        let hit = try XCTUnwrap(ControlWindowSnapshot.at(point), "The test button must have a window at the click position")
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier,
              safety.permits(point: point, hit: hit, windows: windows) else {
            XCTFail("The test button is not the active click target")
            return
        }
        try checkUserActivity()
        XCTAssertTrue(PointerClickDispatcher().click(click, geometry: geometry, mapping: mapping, sessionAllowed: true))
        lastInput = CGEventSource.counterForEventType(.hidSystemState, eventType: anyInput)
        try await waitForMarker("clicked", seconds: 3)

        try checkUserActivity()
        let otherSpace = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        let inactiveNormal = try XCTUnwrap(otherSpace.windows.first { $0.windowID == normalID })
        XCTAssertFalse(inactiveNormal.isOnScreen)
        XCTAssertNil(WindowActions.element(for: inactiveNormal, among: otherSpace.windows))
        let opened = try await FocusedWindow.bringOnScreen(inactiveNormal, windows: otherSpace.windows)
        let activatedNormal = try XCTUnwrap(opened)
        XCTAssertEqual(activatedNormal.windowID, normalID)
        XCTAssertTrue(activatedNormal.isOnScreen)
        XCTAssertEqual(FocusedWindow.snapshot()?.bounds, activatedNormal.frame)
    }
}
