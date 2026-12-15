import AppKit
import ApplicationServices
import CoreGraphics
import KomadoCore
import XCTest
@testable import KomadoHost

final class WindowRestorationTests: XCTestCase {
    @MainActor
    func testRestorationPreservesManualChanges() {
        let original = CGRect(x: 110, y: 60, width: 700, height: 350)
        let applied = CGRect(x: 110, y: 30, width: 320, height: 720)
        XCTAssertEqual(WindowResize.restorationBounds(original: original, applied: applied, current: applied), original)
        let moved = applied.offsetBy(dx: 25, dy: 12)
        XCTAssertEqual(WindowResize.restorationBounds(original: original, applied: applied, current: moved),
                       CGRect(origin: moved.origin, size: original.size))
        XCTAssertNil(WindowResize.restorationBounds(original: original, applied: applied, current: moved.insetBy(dx: 40, dy: 60)))
    }
}

final class WindowResizeTests: DesktopTestCase {
    @MainActor
    func testResizesOtherProcessAndRestoresFrame() async throws {
        guard AXIsProcessTrusted(), CGPreflightScreenCaptureAccess() else { throw XCTSkip("Accessibility and screen capture permissions are required") }
        guard CGDisplayIsActive(CGMainDisplayID()) != 0 else { throw XCTSkip("Window resizing requires an active display") }
        let name = "Komado resize \(UUID().uuidString)"
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            app.finishLaunching()
            let window = NSWindow(contentRect: NSRect(x: 160, y: 160, width: 500, height: 300), styleMask: [.titled, .resizable, .closable, .miniaturizable], backing: .buffered, defer: false)
            window.animationBehavior = .none
            window.isReleasedWhenClosed = false
            window.title = CommandLine.arguments[1]
            window.minSize = NSSize(width: 300, height: 240)
            window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
            window.orderBack(nil)
            FileHandle.standardOutput.write(Data("\\(window.windowNumber)\\n".utf8))
            app.run()
            """, name]
        let output = Pipe()
        helper.standardOutput = output
        helper.standardError = FileHandle.nullDevice
        try helper.run()
        defer { if helper.isRunning { helper.terminate(); helper.waitUntilExit() } }
        let data = output.fileHandleForReading.availableData
        let id = try XCTUnwrap(UInt32(String(decoding: data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)))
        let app = AXUIElementCreateApplication(helper.processIdentifier)
        var resizeResult: WindowResize?
        var initial: ControlWindowSnapshot?
        var element: AXUIElement?
        for _ in 0..<150 {
            initial = ControlWindowSnapshot.onScreen()?.first { $0.id == id && $0.processID == helper.processIdentifier }
            var value: CFTypeRef?
            if let initial, AXUIElementCopyAttributeValue(app, kAXWindowsAttribute as CFString, &value) == .success,
               let windows = value as? [AXUIElement] {
                element = windows.first { FocusedWindow.bounds(of: $0) == initial.bounds }
                if element != nil {
                    resizeResult = WindowResize.start(target: initial, desired: WindowSize(width: 400, height: 900))
                    if resizeResult != nil { break }
                }
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        let target = try XCTUnwrap(initial)
        let window = try XCTUnwrap(element)
        let resize = try XCTUnwrap(resizeResult)
        var resized: ControlWindowSnapshot?
        for _ in 0..<50 {
            resized = ControlWindowSnapshot.onScreen()?.first { $0.id == target.id && $0.processID == target.processID }
            if let resized, resized.bounds != target.bounds { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let changed = try XCTUnwrap(resized)
        XCTAssertNotEqual(changed.bounds.size, target.bounds.size)
        XCTAssertGreaterThanOrEqual(changed.bounds.width, 300)
        XCTAssertGreaterThanOrEqual(changed.bounds.height, 240)
        XCTAssertEqual(AXUIElementSetAttributeValue(window, kAXMinimizedAttribute as CFString, kCFBooleanTrue), .success)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id }) == false { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(resize.restore(), .retry)
        XCTAssertEqual(AXUIElementSetAttributeValue(window, kAXMinimizedAttribute as CFString, kCFBooleanFalse), .success)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(changed) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(resize.restore(), .finished)
        var restored: ControlWindowSnapshot?
        for _ in 0..<50 {
            restored = ControlWindowSnapshot.onScreen()?.first { $0.id == target.id && $0.processID == target.processID }
            if restored?.bounds == target.bounds { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(restored?.bounds, target.bounds)

        let movedResize = try XCTUnwrap(WindowResize.start(target: target, desired: WindowSize(width: 400, height: 900)))
        let adjusted = try XCTUnwrap(FocusedWindow.bounds(of: window))
        var position = CGPoint(x: adjusted.minX + 60, y: adjusted.minY)
        let encodedPosition = try XCTUnwrap(AXValueCreate(.cgPoint, &position))
        XCTAssertEqual(AXUIElementSetAttributeValue(window, kAXPositionAttribute as CFString, encodedPosition), .success)
        let movedBounds = CGRect(origin: position, size: adjusted.size)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id && $0.bounds == movedBounds }) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(FocusedWindow.bounds(of: window), movedBounds)
        XCTAssertEqual(movedResize.restore(), .finished)
        let expectedBounds = CGRect(origin: position, size: target.bounds.size)
        XCTAssertEqual(FocusedWindow.bounds(of: window), expectedBounds)
        let movedTarget = ControlWindowSnapshot(id: id, processID: target.processID, bounds: expectedBounds)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(movedTarget) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }

        let firstResize = try XCTUnwrap(WindowResize.start(target: movedTarget, desired: WindowSize(width: 400, height: 900)))
        var manualSize = CGSize(width: 640, height: 360)
        let encoded = try XCTUnwrap(AXValueCreate(.cgSize, &manualSize))
        XCTAssertEqual(AXUIElementSetAttributeValue(window, kAXSizeAttribute as CFString, encoded), .success)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id && $0.bounds.size == manualSize }) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        guard case let .changed(manuallyResized) = firstResize.restore() else { return XCTFail("Manual change was lost") }
        XCTAssertEqual(manuallyResized.id, target.id)
        XCTAssertEqual(manuallyResized.bounds.size, manualSize)
        XCTAssertEqual(FocusedWindow.bounds(of: window)?.size, manualSize)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(manuallyResized) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let secondResize = try XCTUnwrap(WindowResize.start(target: manuallyResized, desired: WindowSize(width: 400, height: 900)))
        var originalSize = manuallyResized.bounds.size
        let originalEncoded = try XCTUnwrap(AXValueCreate(.cgSize, &originalSize))
        XCTAssertEqual(AXUIElementSetAttributeValue(window, kAXSizeAttribute as CFString, originalEncoded), .success)
        for _ in 0..<50 {
            if ControlWindowSnapshot.onScreen()?.contains(where: { $0.id == id && $0.bounds.size == originalSize }) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        guard case let .changed(changedAgain) = secondResize.restore() else { return XCTFail("Manual size was restored again") }
        XCTAssertEqual(changedAgain.bounds.size, originalSize)
        XCTAssertEqual(FocusedWindow.bounds(of: window)?.size, originalSize)
    }
}
