import AppKit
import ApplicationServices
import CoreGraphics
import ScreenCaptureKit
import XCTest
@testable import KomadoCore

final class WindowTitleTests: XCTestCase {
    func testLongLabelsRetainDistinctEndingsAndWholeCharacters() {
        let common = String(repeating: "家族👨‍👩‍👧‍👦", count: 20)
        let first = catalogLabel(common + "原稿1.txt", fallback: "")
        let second = catalogLabel(common + "原稿2.txt", fallback: "")
        XCTAssertLessThanOrEqual(first.utf8.count, 96)
        XCTAssertNotEqual(first, second)
        XCTAssertTrue(first.hasPrefix("家族👨‍👩‍👧‍👦"))
        XCTAssertTrue(first.hasSuffix("原稿1.txt"))
        XCTAssertTrue(second.hasSuffix("原稿2.txt"))
        XCTAssertEqual(catalogLabel(" \n\t ", fallback: "アプリ"), "アプリ")
        XCTAssertEqual(catalogLabel("  企画\n書  ", fallback: ""), "企画書")
    }
}

final class WindowChangeMonitorTests: XCTestCase {
    @MainActor
    func testWorkspaceChangesNotifyUntilStopped() {
        let changes = expectation(description: "Workspace changes")
        changes.expectedFulfillmentCount = 2
        changes.assertForOverFulfill = true
        let monitor = WindowChangeMonitor(processID: 0) { changes.fulfill() }
        let center = NSWorkspace.shared.notificationCenter
        monitor.start()
        center.post(name: NSWorkspace.activeSpaceDidChangeNotification, object: nil)
        center.post(name: NSWorkspace.didActivateApplicationNotification, object: nil)
        monitor.stop()
        center.post(name: NSWorkspace.activeSpaceDidChangeNotification, object: nil)
        center.post(name: NSWorkspace.didActivateApplicationNotification, object: nil)
        wait(for: [changes], timeout: 1)
    }
}

final class WindowCatalogTests: XCTestCase {
    override func setUpWithError() throws {
        try super.setUpWithError()
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_GUI_TESTS"] == "1", "Requires an interactive desktop")
    }

    @MainActor
    func testUntitledStandardWindowIsListedButOverlayIsHidden() async throws {
        guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted(), CGDisplayIsActive(CGMainDisplayID()) != 0 else {
            throw XCTSkip("Screen capture, accessibility and an active display are required")
        }
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let move = directory.appending(path: "move")
        let moved = directory.appending(path: "moved")
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            let standard = NSWindow(contentRect: NSRect(x: 80, y: 80, width: 320, height: 240),
                                    styleMask: [.titled, .closable], backing: .buffered, defer: false)
            let overlay = NSWindow(contentRect: NSRect(x: 140, y: 140, width: 100, height: 100),
                                   styleMask: .borderless, backing: .buffered, defer: false)
            let overlappingOverlay = NSWindow(contentRect: standard.frame, styleMask: .borderless,
                                               backing: .buffered, defer: false)
            overlappingOverlay.level = NSWindow.Level(rawValue: NSWindow.Level.normal.rawValue - 1)
            let secondBounds = NSRect(x: 102, y: 106, width: 280, height: 208)
            let second = NSWindow(contentRect: secondBounds, styleMask: [.titled, .closable],
                                  backing: .buffered, defer: false)
            let third = NSWindow(contentRect: secondBounds, styleMask: [.titled, .closable],
                                 backing: .buffered, defer: false)
            third.level = overlappingOverlay.level
            for window in [standard, overlay, overlappingOverlay, second, third] {
                window.title = ""
                window.animationBehavior = .none
                window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
                window.orderBack(nil)
                window.display()
            }
            overlappingOverlay.title = "Overlay"
            overlappingOverlay.setFrame(standard.frame, display: true)
            third.setFrame(second.frame, display: true)
            let move = URL(fileURLWithPath: CommandLine.arguments.last!)
            let timer = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { _ in
                Task { @MainActor in
                    guard (try? FileManager.default.removeItem(at: move)) != nil else { return }
                    standard.setFrame(standard.frame.offsetBy(dx: 72, dy: 0), display: true)
                    try? Data().write(to: move.deletingLastPathComponent().appending(path: "moved"), options: .atomic)
                }
            }
            withExtendedLifetime(timer) { app.run() }
            """, move.path]
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        var windows: [SCWindow] = []
        let normalLayer = Int(CGWindowLevelForKey(.normalWindow))
        for _ in 0..<100 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            windows = content.windows.filter { $0.owningApplication?.processID == helper.processIdentifier }
            if let standard = windows.first(where: { $0.frame.width == 320 && $0.windowLayer == normalLayer }),
               windows.contains(where: { $0.frame == standard.frame && $0.windowLayer != normalLayer }),
               windows.contains(where: { $0.frame.width == 100 }),
               windows.filter({ $0.frame.width == 280 }).count == 2 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let standard = try XCTUnwrap(windows.first { $0.frame.width == 320 && $0.windowLayer == normalLayer })
        let standardID = standard.windowID
        let overlayID = try XCTUnwrap(windows.first { $0.frame.width == 100 }).windowID
        let overlappingOverlayID = try XCTUnwrap(windows.first { $0.frame == standard.frame && $0.windowLayer != normalLayer }).windowID
        let coincidentWindows = windows.filter { $0.frame.width == 280 }
        XCTAssertEqual(coincidentWindows.count, 2)
        XCTAssertEqual(coincidentWindows.first?.frame, coincidentWindows.last?.frame)
        XCTAssertNotEqual(coincidentWindows.first?.windowLayer, coincidentWindows.last?.windowLayer)
        var catalog: [WindowSelection] = []
        for _ in 0..<30 {
            catalog = try await WindowCatalog.all()
            if catalog.contains(where: { $0.info.id == standardID || $0.info.id == overlayID }) { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(catalog.first { $0.info.id == standardID }?.info.title, "タイトルなし")
        XCTAssertFalse(catalog.contains { $0.info.id == overlayID })
        XCTAssertFalse(catalog.contains { $0.info.id == overlappingOverlayID })
        XCTAssertTrue(Set(coincidentWindows.map(\.windowID)).isSubset(of: Set(catalog.map(\.info.id))))

        let application = NSApplication.shared
        let originalPolicy = application.activationPolicy()
        application.setActivationPolicy(.accessory)
        defer { application.setActivationPolicy(originalPolicy) }
        let healthy = NSWindow(contentRect: CGRect(x: 460, y: 120, width: 300, height: 220),
                               styleMask: [.titled, .closable], backing: .buffered, defer: false)
        healthy.isReleasedWhenClosed = false
        healthy.title = "Komado responsive catalog window"
        healthy.animationBehavior = .none
        healthy.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        healthy.orderBack(nil)
        defer { healthy.close() }
        let healthyID = CGWindowID(healthy.windowNumber)
        var healthyIsListed = false
        for _ in 0..<30 {
            healthyIsListed = try await WindowCatalog.all().contains { $0.info.id == healthyID }
            if healthyIsListed { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertTrue(healthyIsListed)

        let pid = helper.processIdentifier
        var helpers = [helper]
        defer {
            for other in helpers.dropFirst() where other.isRunning {
                _ = kill(other.processIdentifier, SIGCONT)
                other.terminate()
                other.waitUntilExit()
            }
        }
        for index in 1...2 {
            let other = Process()
            other.executableURL = helper.executableURL
            other.arguments = Array(try XCTUnwrap(helper.arguments).dropLast()) + [directory.appending(path: "move-\(index)").path]
            try other.run()
            helpers.append(other)
        }
        let pids = Set(helpers.map(\.processIdentifier))
        for _ in 0..<100 {
            catalog = try await WindowCatalog.all()
            if pids.isSubset(of: Set(catalog.map(\.processID))) { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(pids.isSubset(of: Set(catalog.map(\.processID))))
        let running = helpers
        let unfreeze = DispatchWorkItem {
            for app in running where app.isRunning { _ = kill(app.processIdentifier, SIGCONT) }
        }
        DispatchQueue.global().asyncAfter(deadline: .now() + 5, execute: unfreeze)
        defer {
            unfreeze.cancel()
            for app in running where app.isRunning { _ = kill(app.processIdentifier, SIGCONT) }
        }
        for app in running { XCTAssertEqual(kill(app.processIdentifier, SIGSTOP), 0) }
        let started = ContinuousClock.now
        let responsive = Task { @MainActor in
            try await Task.sleep(for: .milliseconds(100))
            return started.duration(to: .now)
        }
        let whileUnresponsive = try await WindowCatalog.all()
        let duration = started.duration(to: .now)
        let mainDelay = try await responsive.value
        XCTAssertLessThan(duration, .seconds(3))
        XCTAssertLessThan(mainDelay, .seconds(1))
        XCTAssertTrue(pids.isDisjoint(with: Set(whileUnresponsive.map(\.processID))))
        XCTAssertTrue(whileUnresponsive.contains { $0.info.id == healthyID })
        XCTAssertFalse(whileUnresponsive.contains { $0.info.id == standardID })

        for app in running { XCTAssertEqual(kill(app.processIdentifier, SIGCONT), 0) }
        let afterRecovery = try await WindowCatalog.all()
        XCTAssertTrue(afterRecovery.contains { $0.info.id == standardID })
        XCTAssertFalse(afterRecovery.contains { $0.info.id == overlayID })
        XCTAssertFalse(afterRecovery.contains { $0.info.id == overlappingOverlayID })

        try Data().write(to: move, options: .atomic)
        for _ in 0..<50 where !FileManager.default.fileExists(atPath: moved.path) {
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: moved.path))
        let shareable = try await WindowCatalog.shareableWindows(for: pid, among: [standard])
        XCTAssertEqual(shareable.map(\.windowID), [standardID])
    }

    @MainActor
    func testSelectedWindowRemainsValidAfterTitleAndSizeChange() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable") }
        let application = NSApplication.shared
        let originalPolicy = application.activationPolicy()
        application.setActivationPolicy(.accessory)
        defer { application.setActivationPolicy(originalPolicy) }
        let window = NSWindow(contentRect: CGRect(x: 80, y: 80, width: 320, height: 240),
                              styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.title = "Komado catalog test"
        window.animationBehavior = .none
        window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        window.orderBack(nil)
        defer { window.close() }

        let windowID = CGWindowID(window.windowNumber)
        var initial: WindowSelection?
        for _ in 0..<30 {
            initial = try await WindowCatalog.all().first { $0.info.id == windowID }
            if initial != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let selected = try XCTUnwrap(initial)
        XCTAssertEqual(selected.info.applicationID, UInt32(ProcessInfo.processInfo.processIdentifier))
        window.title = "Komado catalog changed"
        var renamed: SCWindow?
        for _ in 0..<30 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            renamed = content.windows.first { $0.windowID == windowID && $0.title == "Komado catalog changed" }
            if renamed != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(selected.matches(try XCTUnwrap(renamed)))

        var bounds = window.frame
        bounds.size.width += 80
        bounds.size.height += 40
        window.setFrame(bounds, display: true)

        var changed: SCWindow?
        for _ in 0..<30 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
            changed = content.windows.first { $0.windowID == windowID && $0.title == "Komado catalog changed" && $0.frame.width > CGFloat(selected.info.width) }
            if changed != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let current = try XCTUnwrap(changed)
        XCTAssertTrue(selected.matches(current))
        let anotherApp = WindowSelection(info: selected.info, bundleIdentifier: selected.bundleIdentifier + ".other")
        XCTAssertFalse(anotherApp.matches(current))
        func candidate(id: UInt32, processID: UInt32) -> WindowSelection {
            let info = WindowInfo(id: id, width: selected.info.width, height: selected.info.height,
                                  application: selected.info.application, title: selected.info.title,
                                  onScreen: selected.info.onScreen, applicationID: processID)
            return WindowSelection(info: info, bundleIdentifier: selected.bundleIdentifier)
        }
        XCTAssertFalse(candidate(id: selected.info.id, processID: selected.info.applicationID + 1).matches(current))
        XCTAssertFalse(candidate(id: 0, processID: selected.info.applicationID).matches(current))
        let stillMatches = try await WindowCatalog.matches(selected)
        XCTAssertTrue(stillMatches)
    }
}
