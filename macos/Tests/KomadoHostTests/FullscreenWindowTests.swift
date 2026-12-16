import AppKit
import ApplicationServices
import CoreGraphics
import LiveKitWebRTC
import ScreenCaptureKit
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class FullscreenWindowTests: DesktopTestCase {
    @MainActor func testOtherSpaceWindowCanBeSelectedAndActivated() async throws {
        guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { throw XCTSkip("Screen capture and accessibility permissions are required") }
        guard let prior = NSWorkspace.shared.frontmostApplication else { throw XCTSkip("A foreground application is required") }
        var input = try DesktopInput()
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
            final class ProbeButton: NSButton {
                var marked = true
                var color = NSColor.blue
                var center: CGPoint { CGPoint(x: bounds.width * 0.2, y: bounds.height * 0.45) }
                override func draw(_ rect: NSRect) {
                    NSColor.black.setFill()
                    bounds.fill()
                    if marked {
                        color.setFill()
                        CGRect(x: center.x - 10, y: center.y - 10, width: 20, height: 20).fill()
                    }
                }
                func record(_ name: String) {
                    guard let window else { return }
                    let p = window.convertPoint(toScreen: convert(center, to: nil))
                    let location = [p.x, CGDisplayBounds(CGMainDisplayID()).height - p.y]
                    try? JSONEncoder().encode(location).write(to: URL(fileURLWithPath: CommandLine.arguments[1] + "/" + name), options: .atomic)
                }
            }
            final class ProbeTarget: NSObject {
                @MainActor func button() -> ProbeButton {
                    let button = ProbeButton(frame: .zero)
                    button.target = self
                    button.action = #selector(clicked(_:))
                    return button
                }

                @MainActor @objc func clicked(_ sender: ProbeButton) {
                    guard let window = sender.window else { return }
                    if let parent = window.sheetParent {
                        parent.endSheet(window)
                        if let original = parent.contentView as? ProbeButton {
                            original.marked = true
                            original.needsDisplay = true
                        }
                        FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/closed", contents: Data())
                        return
                    }
                    FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/clicked", contents: Data())
                    if #available(macOS 14.2, *) {
                        sender.marked = false
                        sender.needsDisplay = true
                        let sheet = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 840, height: 180),
                                             styleMask: [.titled], backing: .buffered, defer: false)
                        sheet.isReleasedWhenClosed = false
                        let marker = button()
                        marker.color = .green
                        window.beginSheet(sheet, completionHandler: nil)
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.75) {
                            sheet.contentView = marker
                            sheet.display()
                            marker.record("sheet")
                        }
                    }
                }
            }
            final class ProbeApplication: NSApplication {
                var normal: NSWindow?
                override func accessibilityChildren() -> [Any]? {
                    var children = super.accessibilityChildren() ?? []
                    if let normal, !children.contains(where: { ($0 as? NSWindow) === normal }) { children.append(normal) }
                    return children
                }
            }
            let app = ProbeApplication.shared as! ProbeApplication
            app.setActivationPolicy(.regular)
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
            app.normal = normal
            let window = NSWindow(contentRect: NSRect(x: 100, y: 100, width: 600, height: 400),
                styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.title = "Komado full screen test"
            window.collectionBehavior = [.fullScreenPrimary]
            let marker = MainActor.assumeIsolated { target.button() }
            window.contentView = marker
            window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            try? String(window.windowNumber).write(toFile: CommandLine.arguments[1] + "/id", atomically: true, encoding: .utf8)
            try? String(normal.windowNumber).write(toFile: CommandLine.arguments[1] + "/normal-id", atomically: true, encoding: .utf8)
            let observer = NotificationCenter.default.addObserver(forName: NSWindow.didEnterFullScreenNotification, object: window, queue: nil) { _ in
                MainActor.assumeIsolated { marker.record("full") }
            }
            Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { timer in
                guard FileManager.default.fileExists(atPath: CommandLine.arguments[1] + "/background") else { return }
                timer.invalidate()
                MainActor.assumeIsolated {
                    marker.color = .green
                    marker.needsDisplay = true
                    window.display()
                }
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) { window.toggleFullScreen(nil) }
            app.run(); NotificationCenter.default.removeObserver(observer)
            """, directory.path]
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        defer {
            if input.isIdle,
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
                try input.check()
                guard ContinuousClock.now < deadline else { throw NSError(domain: "The test helper did not produce " + name, code: 1) }
                try await Task.sleep(for: .milliseconds(100))
            }
        }
        try anchor.run()
        try await waitForMarker("anchor")
        try input.check()
        try helper.run()
        try await waitForMarker("full")
        let id = try XCTUnwrap(UInt32(try String(contentsOf: directory.appendingPathComponent("id"), encoding: .utf8)))
        let normalID = try XCTUnwrap(UInt32(try String(contentsOf: directory.appendingPathComponent("normal-id"), encoding: .utf8)))
        let fullscreen = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        XCTAssertTrue(try XCTUnwrap(fullscreen.windows.first { $0.windowID == id }).isOnScreen)
        try input.check()
        XCTAssertEqual(AXUIElementSetAttributeValue(AXUIElementCreateApplication(anchor.processIdentifier),
                                                     kAXFrontmostAttribute as CFString, kCFBooleanTrue), .success)
        var content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        for _ in 0..<50 {
            try input.check()
            if content.windows.first(where: { $0.windowID == id })?.isOnScreen == false { break }
            try await Task.sleep(for: .milliseconds(100))
            content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        }
        let window = try XCTUnwrap(content.windows.first { $0.windowID == id })
        guard !window.isOnScreen else { return XCTFail("The fixture window is still on the active Space") }
        let listed = try await WindowCatalog.all().contains { $0.info.id == id }
        XCTAssertTrue(listed)
        let retained = try XCTUnwrap(WindowActions.visibleElements(processID: helper.processIdentifier,
                                                                  among: content.windows)[normalID])
        try input.check()
        let active = try await FocusedWindow.bringOnScreen(window, windows: content.windows)
        let activeWindow = try XCTUnwrap(active)
        XCTAssertTrue(activeWindow.isOnScreen)
        XCTAssertEqual(NSWorkspace.shared.frontmostApplication?.processIdentifier, helper.processIdentifier)
        try input.check()
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "fullscreen-test")
        let marker = WindowMarkerRenderer()
        track.add(marker)
        defer { track.remove(marker) }
        let route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(window: activeWindow, displays: content.displays, source: source, route: route) { _ in }
        defer { route.close(); Task { try? await capture.stop() } }
        for _ in 0..<50 {
            try input.check()
            if capture.frameMapping != nil && marker.point != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let mapping = try XCTUnwrap(capture.frameMapping)
        let currentContent = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        let normal = try XCTUnwrap(currentContent.windows.first { $0.windowID == normalID })
        XCTAssertFalse(normal.isOnScreen)
        XCTAssertNotNil(WindowActions.retainedElement(retained, for: normal, among: currentContent.windows))
        let other = try XCTUnwrap(WindowActions.element(for: activeWindow, among: currentContent.windows))
        XCTAssertNil(WindowActions.retainedElement(other, for: normal, among: currentContent.windows))
        let snapshot = ControlWindowSnapshot(id: id, processID: helper.processIdentifier, bounds: activeWindow.frame)
        let windows = try XCTUnwrap(ControlWindowSnapshot.onScreen())
        let safety = WindowControlSafety(target: snapshot, accessibilityElement: other)
        let current = try XCTUnwrap(safety.currentTarget(in: windows))
        let bounds = try XCTUnwrap(safety.captureBounds(for: current, mapping: mapping, windows: windows))
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: bounds))
        func clickMarker(_ marker: WindowMarkerRenderer, mapping: CaptureFrameMapping, name: String, sequence: UInt64) throws {
            let location = try XCTUnwrap(marker.point)
            let click = PointerInput(sequence: sequence, captureRevision: 1,
                                     x: UInt32((location.x * 1_000_000).rounded()), y: UInt32((location.y * 1_000_000).rounded()), action: .click(.left))
            let dispatcher = PointerDispatcher()
            let event = try XCTUnwrap(dispatcher.resolve(click, geometry: geometry, mapping: mapping))
            let point = event.point
            let expected = try JSONDecoder().decode([CGFloat].self, from: Data(contentsOf: directory.appendingPathComponent(name)))
            guard expected.count == 2, abs(point.x - expected[0]) <= 1, abs(point.y - expected[1]) <= 1 else {
                return XCTFail("Click \(sequence) at \(point) missed the marker at \(expected)")
            }
            let latest = try XCTUnwrap(ControlWindowSnapshot.onScreen())
            let surface = ControlSurface.window(safety, try XCTUnwrap(safety.currentTarget(in: latest)), latest)
            guard NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier,
                  capture.frameMapping?.hasSameCoordinates(as: mapping) == true,
                  surface.access(at: point, for: click.action, mapping: mapping) == .allowed else {
                return XCTFail("The test button is not the active click target")
            }
            try input.check()
            XCTAssertTrue(dispatcher.send(event))
            input.didClick()
        }
        try clickMarker(marker, mapping: mapping, name: "full", sequence: 1)
        try await waitForMarker("clicked", seconds: 3)
        if #available(macOS 14.2, *) {
            try await waitForMarker("sheet")
            let sheet = WindowMarkerRenderer(green: true)
            track.add(sheet)
            defer { track.remove(sheet) }
            for _ in 0..<50 {
                try input.check()
                if sheet.point != nil { break }
                try await Task.sleep(for: .milliseconds(100))
            }
            try clickMarker(sheet, mapping: mapping, name: "sheet", sequence: 2)
            try await waitForMarker("closed", seconds: 3)
        }

        try input.check()
        let otherSpace = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        let inactiveNormal = try XCTUnwrap(otherSpace.windows.first { $0.windowID == normalID })
        XCTAssertFalse(inactiveNormal.isOnScreen)
        XCTAssertNil(WindowActions.element(for: inactiveNormal, among: otherSpace.windows))
        let app = AXUIElementCreateApplication(helper.processIdentifier)
        let child = try XCTUnwrap(WindowActions.childWindow(for: inactiveNormal, among: otherSpace.windows, application: app))
        XCTAssertTrue(CFEqual(child, retained))
        XCTAssertNil(WindowActions.childWindow(for: inactiveNormal, among: otherSpace.windows + [inactiveNormal], application: app))
        let opened = try await FocusedWindow.bringOnScreen(inactiveNormal, windows: otherSpace.windows)
        let activatedNormal = try XCTUnwrap(opened)
        XCTAssertEqual(activatedNormal.windowID, normalID)
        XCTAssertTrue(activatedNormal.isOnScreen)
        XCTAssertEqual(FocusedWindow.snapshot()?.bounds, activatedNormal.frame)
        let inactive = try XCTUnwrap(ControlWindowSnapshot.windowState(withID: id))
        XCTAssertFalse(inactive.isOnScreen)
        let background = WindowMarkerRenderer(green: true)
        track.add(background)
        defer { track.remove(background) }
        try Data().write(to: directory.appendingPathComponent("background"))
        for _ in 0..<50 {
            try input.check()
            if background.point != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNotNil(background.point)
        let backgroundMapping = try XCTUnwrap(capture.frameMapping)
        XCTAssertTrue(backgroundMapping.hasSameCoordinates(as: mapping))
        try input.check()
        let updated = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        let hidden = try XCTUnwrap(updated.windows.first { $0.windowID == id })
        XCTAssertFalse(hidden.isOnScreen)
        let returned = try await FocusedWindow.bringOnScreen(hidden, windows: updated.windows, retained: safety.accessibilityElement)
        XCTAssertEqual(returned?.windowID, id)
        let visible = try XCTUnwrap(ControlWindowSnapshot.windowState(withID: id))
        XCTAssertTrue(visible.isOnScreen)
        let foreground = WindowMarkerRenderer(green: true)
        track.add(foreground)
        defer { track.remove(foreground) }
        for _ in 0..<50 {
            try input.check()
            if foreground.point != nil, let windows = ControlWindowSnapshot.onScreen(),
               safety.currentTarget(in: windows) != nil, capture.frameMapping == mapping { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        try FileManager.default.removeItem(at: directory.appendingPathComponent("clicked"))
        XCTAssertNotNil(foreground.point)
        try clickMarker(background, mapping: backgroundMapping, name: "full", sequence: 3)
        try await waitForMarker("clicked", seconds: 3)
    }
}
