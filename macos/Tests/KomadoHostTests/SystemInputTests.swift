import AppKit
import ApplicationServices
import CoreGraphics
@testable import KomadoCore
import XCTest
@testable import KomadoHost

final class SystemInputTests: DesktopTestCase {
    @MainActor
    func testWebTextFieldAllowsPreviewButLeavesInsertionToKeyEvents() async throws {
        try await checkKeyEventInsertion(in: "AXWebArea")
    }

    @MainActor
    func testToolbarFieldUsesKeyEventsToTriggerSuggestions() async throws {
        try await checkKeyEventInsertion(in: kAXToolbarRole as String)
    }

    @MainActor
    func testEditingKeysAndTextReachOrdinaryFieldInOrder() async throws {
        try await checkKeyEventInsertion(in: kAXGroupRole as String)
    }

    @MainActor
    private func checkKeyEventInsertion(in role: String) async throws {
        guard AXIsProcessTrusted() else { throw XCTSkip("Accessibility permission is required") }
        let input = try DesktopInput()
        let prior = NSWorkspace.shared.frontmostApplication
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            let window = NSWindow(contentRect: NSRect(x: 150, y: 150, width: 300, height: 100),
                                  styleMask: [.titled], backing: .buffered, defer: false)
            window.title = "Komado Input"
            let area = NSView(frame: window.contentView!.bounds)
            area.setAccessibilityElement(true)
            area.setAccessibilityRole(NSAccessibility.Role(rawValue: "\(role)"))
            window.contentView!.addSubview(area)
            let field = NSTextView(frame: area.bounds)
            field.string = "abc"
            area.addSubview(field)
            window.makeKeyAndOrderFront(nil)
            window.makeFirstResponder(field)
            field.setSelectedRange(NSRange(location: 3, length: 0))
            app.activate(ignoringOtherApps: true)
            app.run()
            """]
        try helper.run()
        defer {
            if input.isIdle, NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier {
                _ = prior?.activate(options: [])
            }
            if helper.isRunning { helper.terminate(); helper.waitUntilExit() }
        }
        let deadline = ContinuousClock.now + .seconds(15)
        while helper.isRunning && ContinuousClock.now < deadline {
            try input.check()
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier,
               let focus = FocusedWindow.snapshot(), focus.processID == helper.processIdentifier,
               let field = FocusedWindow.focusedField(in: focus.element),
               FocusedWindow.allowsKeyboardPreview(field: field, in: focus.element) {
                let keyboard = KeyboardDispatcher(post: { $0.postToPid(helper.processIdentifier) })
                func key(_ sequence: UInt64, _ key: KeyboardKey.Key) -> Bool {
                    keyboard.send(KeyboardKey(sequence: sequence, captureRevision: 1, key: key, modifiers: 0), captureRevision: 1)
                }
                func insert(_ sequence: UInt64, _ text: String) -> Bool {
                    FocusedWindow.sendText(text, in: focus.element, field: field, sheet: false) {
                        keyboard.send(KeyboardText(sequence: sequence, captureRevision: 1, text: text), captureRevision: 1)
                    }
                }
                XCTAssertTrue(key(1, .left))
                XCTAssertTrue(key(2, .backspace))
                XCTAssertTrue(insert(3, "文"))
                XCTAssertTrue(key(4, .right))
                XCTAssertTrue(insert(5, "!"))
                while ContinuousClock.now < deadline {
                    try input.check()
                    var value: CFTypeRef?
                    if AXUIElementCopyAttributeValue(field, kAXValueAttribute as CFString, &value) == .success,
                       value as? String == "a文c!" { return }
                    try await Task.sleep(for: .milliseconds(50))
                }
                return XCTFail("Text and editing keys arrived out of order in \(role)")
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTFail("Text field in \(role) did not receive focus")
    }

    @MainActor
    func testTextDispatcherDeliversUnicodeToOwnWindow() async throws {
        guard AXIsProcessTrusted() else { throw XCTSkip("Accessibility permission is required") }
        _ = NSApplication.shared
        let screen = try XCTUnwrap(NSScreen.screens.first)
        let window = NSWindow(contentRect: CGRect(x: screen.visibleFrame.minX + 80, y: screen.visibleFrame.minY + 80,
                                                   width: 240, height: 160),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        let view = NSTextView(frame: CGRect(x: 0, y: 0, width: 240, height: 160))
        window.contentView = view
        window.makeKeyAndOrderFront(nil)
        XCTAssertTrue(window.makeFirstResponder(view))
        defer { window.close() }

        let sendToSelf: (CGEvent) -> Void = { $0.postToPid(getpid()) }
        let keyboard = KeyboardDispatcher(post: sendToSelf)
        let samples = ["入力テスト😀", String(repeating: "あ", count: 170), "1\n2", "1\t2"]
        for (index, expected) in samples.enumerated() {
            view.string = ""
            XCTAssertTrue(keyboard.send(KeyboardText(sequence: UInt64(index + 1), captureRevision: 1, text: expected),
                                        captureRevision: 1))
            let deadline = ContinuousClock.now.advanced(by: .seconds(5))
            while view.string != expected, ContinuousClock.now < deadline {
                if let event = NSApp.nextEvent(matching: .any, until: Date(timeIntervalSinceNow: 0.05),
                                               inMode: .default, dequeue: true) {
                    NSApp.sendEvent(event)
                }
                await Task.yield()
            }
            XCTAssertEqual(view.string, expected)
        }
    }

    @MainActor func testClickEventsReachOwnProcess() async throws {
        guard AXIsProcessTrusted() else { throw XCTSkip("Accessibility permission is required") }
        _ = NSApplication.shared
        let screen = try XCTUnwrap(NSScreen.screens.first)
        let window = NSWindow(contentRect: CGRect(x: screen.visibleFrame.minX + 80, y: screen.visibleFrame.minY + 80, width: 240, height: 160),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        let button = NSButton(frame: CGRect(x: 50, y: 50, width: 140, height: 60))
        button.title = "Test"
        window.contentView = button
        window.makeKeyAndOrderFront(nil)
        defer { window.close() }
        let point = window.convertPoint(toScreen: CGPoint(x: window.contentView!.bounds.midX, y: window.contentView!.bounds.midY))
        let global = CGPoint(x: point.x, y: screen.frame.maxY - point.y)
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: global.x - 50, y: global.y - 50, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 100, height: 100), contentRect: CGRect(x: 0, y: 0, width: 100, height: 100)))
        let marker: Int64 = 0x4b4f4d41444f
        let dispatcher = PointerDispatcher(post: { event in
            event.setIntegerValueField(.eventSourceUserData, value: marker)
            event.postToPid(getpid())
        })
        XCTAssertTrue(dispatcher.dispatch(PointerInput(sequence: 1, captureRevision: 1, x: 500_000, y: 500_000, action: .click(.left)),
                                       geometry: geometry, mapping: mapping))
        var observed: [CGEventType] = []
        let deadline = ContinuousClock.now.advanced(by: .seconds(5))
        while observed.count < 2 && ContinuousClock.now < deadline {
            if let event = NSApp.nextEvent(matching: .any, until: Date(timeIntervalSinceNow: 0.05), inMode: .default, dequeue: true) {
                if let cg = event.cgEvent, cg.getIntegerValueField(.eventSourceUserData) == marker {
                    observed.append(cg.type)
                }
                NSApp.sendEvent(event)
            }
            await Task.yield()
        }
        XCTAssertEqual(observed, [.leftMouseDown, .leftMouseUp])
    }
}
