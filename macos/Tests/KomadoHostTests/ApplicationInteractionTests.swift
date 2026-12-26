import AppKit
import ApplicationServices
import CoreGraphics
import CoreMedia
import CoreVideo
import ScreenCaptureKit
import LiveKitWebRTC
import XCTest
@testable import KomadoCore
@testable import KomadoHost

private final class MenuFrameProbe: NSObject, LKRTCVideoRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var image: CVPixelBuffer?
    func setSize(_ size: CGSize) {}
    func renderFrame(_ frame: LKRTCVideoFrame?) {
        guard let buffer = frame?.buffer as? LKRTCCVPixelBuffer else { return }
        lock.withLock { image = buffer.pixelBuffer }
    }
    func pixel(at point: CGPoint) -> [UInt8]? {
        guard let buffer = lock.withLock({ image }), let image = CaptureTestFrame.bgra(buffer),
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let address = CVPixelBufferGetBaseAddress(image) else { return nil }
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image)
        let x = max(0, min(width - 1, Int(point.x * CGFloat(width))))
        let y = max(0, min(height - 1, Int(point.y * CGFloat(height))))
        let bytes = address.advanced(by: y * CVPixelBufferGetBytesPerRow(image) + x * 4).assumingMemoryBound(to: UInt8.self)
        return [bytes[0], bytes[1], bytes[2]]
    }
}
final class ApplicationInteractionTests: DesktopTestCase {
    @MainActor
    func testSelectionIndicatorExpandsCaptureOnlyWhileTextIsSelected() async throws {
        guard AXIsProcessTrusted() else { throw XCTSkip("アクセシビリティの許可が必要です。") }
        let input = try DesktopInput()
        let prior = NSWorkspace.shared.frontmostApplication
        _ = NSApplication.shared
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            let parent = NSWindow(contentRect: NSRect(x: 220, y: 200, width: 500, height: 300),
                                  styleMask: [.titled, .closable], backing: .buffered, defer: false)
            let text = NSTextView(frame: parent.contentView!.bounds)
            if #available(macOS 15, *) { text.writingToolsBehavior = .none }
            text.string = "選択範囲"
            parent.animationBehavior = .none
            parent.contentView = text
            parent.makeKeyAndOrderFront(nil)
            parent.makeFirstResponder(text)
            text.setSelectedRange(NSRange(location: 0, length: 2))
            let first = text.firstRect(forCharacterRange: NSRange(location: 0, length: 1), actualRange: nil)
            let panel = NSPanel(contentRect: NSRect(x: parent.frame.minX - 31, y: first.midY - 24, width: 53, height: 48),
                                styleMask: .borderless, backing: .buffered, defer: false)
            panel.animationBehavior = .none
            panel.setAccessibilitySubrole(NSAccessibility.Subrole(rawValue: "AXDialog"))
            for role in [NSAccessibility.Role.button, .image] {
                let child = NSView(frame: panel.contentView!.bounds)
                child.setAccessibilityElement(true)
                child.setAccessibilityRole(role)
                panel.contentView!.addSubview(child)
            }
            parent.addChildWindow(panel, ordered: .above)
            panel.orderFront(nil)
            app.activate(ignoringOtherApps: true)
            app.run()
            """]
        try helper.run()
        let pid = helper.processIdentifier
        defer {
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == pid { _ = prior?.activate() }
            if helper.isRunning { helper.terminate(); helper.waitUntilExit() }
        }
        var windows: [ControlWindowSnapshot] = []
        for _ in 0..<120 {
            try input.check()
            windows = ControlWindowSnapshot.onScreen()?.filter { $0.processID == pid } ?? []
            if windows.contains(where: { $0.bounds.width == 53 }),
               let focus = FocusedWindow.snapshot(), focus.processID == pid,
               let parent = windows.first(where: { $0.bounds == focus.bounds && $0.bounds.width == 500 }),
               ControlWindowSnapshot.at(CGPoint(x: parent.bounds.midX, y: parent.bounds.midY)) == parent { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let parent = try XCTUnwrap(windows.first { $0.bounds.width == 500 })
        let panel = try XCTUnwrap(windows.first { $0.bounds.width == 53 })
        try input.check()
        let focus = try XCTUnwrap(FocusedWindow.snapshot())
        let owner = try XCTUnwrap(focus.processID == pid && focus.bounds == parent.bounds ? focus.element : nil)
        let safety = WindowControlSafety(target: parent, accessibilityElement: owner)
        let indicator = try XCTUnwrap(FocusedWindow.attachedPanel(for: owner, target: parent))
        XCTAssertEqual(indicator.window, panel)
        XCTAssertEqual(indicator.captureBounds, parent.bounds)
        let area = parent.bounds.union(panel.bounds)
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: area.size, contentRect: CGRect(origin: .zero, size: area.size),
                                                        pixelsPerSourcePoint: 1))
        XCTAssertEqual(safety.captureBounds(for: parent, mapping: mapping, windows: windows), area)
        XCTAssertNil(safety.captureBounds(for: parent, mapping: mapping, windows: [parent]))
        let other = ControlWindowSnapshot(id: panel.id, processID: Int32.max, bounds: panel.bounds)
        XCTAssertNil(safety.captureBounds(for: parent, mapping: mapping, windows: [parent, other]))
        let surface = ControlSurface.window(safety, parent, windows, panel: indicator)
        let center = CGPoint(x: area.midX, y: area.midY)
        XCTAssertEqual(ControlWindowSnapshot.at(center), parent)
        XCTAssertEqual(surface.access(at: center, for: .click(.left), mapping: mapping), .allowed)
        let outside = CGPoint(x: area.minX + 1, y: panel.bounds.midY)
        XCTAssertNotEqual(surface.access(at: outside, for: .click(.left), mapping: mapping), .allowed)
        let edge = CGPoint(x: parent.bounds.minX - 1, y: parent.bounds.midY)
        XCTAssertNotEqual(surface.access(at: edge, for: .click(.left), mapping: mapping), .allowed)
        let button = CGPoint(x: panel.bounds.midX, y: panel.bounds.midY)
        XCTAssertNotEqual(surface.access(at: button, for: .click(.left), mapping: mapping), .allowed)
        let field = try XCTUnwrap(FocusedWindow.focusedField(in: owner))
        var empty = CFRange()
        let value = try XCTUnwrap(AXValueCreate(.cfRange, &empty))
        XCTAssertEqual(AXUIElementSetAttributeValue(field, kAXSelectedTextRangeAttribute as CFString, value), .success)
        XCTAssertNil(FocusedWindow.attachedPanel(for: owner, target: parent))
        XCTAssertNil(safety.captureBounds(for: parent, mapping: mapping, windows: windows))
    }

    @MainActor
    func testInputCandidatesFollowTheSharedWindowAndKeepItsCoordinates() async throws {
        guard #available(macOS 14.2, *), CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else {
            throw XCTSkip("Requires screen capture and accessibility")
        }
        let input = try DesktopInput()
        let prior = NSWorkspace.shared.frontmostApplication
        let close = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        let move = close.appendingPathExtension("move")
        defer {
            try? FileManager.default.removeItem(at: move)
            try? FileManager.default.removeItem(at: close)
        }
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            let app = NSApplication.shared
            app.setActivationPolicy(.regular)
            let parent = NSWindow(contentRect: NSRect(x: 200, y: 270, width: 620, height: 320),
                                  styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
            parent.title = "Komado Parent"
            parent.isReleasedWhenClosed = false
            let field = NSTextField(frame: NSRect(x: 10, y: 226, width: 220, height: 36))
            parent.contentView!.addSubview(field)
            let popup = NSPanel(contentRect: NSRect(x: 550, y: 300, width: 166, height: 82), styleMask: .borderless,
                                backing: .buffered, defer: false)
            popup.title = "Komado Popup"
            popup.setAccessibilitySubrole(NSAccessibility.Subrole(rawValue: "AXUnknown"))
            let candidates = NSPanel(contentRect: NSRect(x: 207, y: 370, width: 170, height: 124),
                                     styleMask: .borderless, backing: .buffered, defer: false)
            candidates.setAccessibilitySubrole(NSAccessibility.Subrole(rawValue: "AXDialog"))
            candidates.level = .floating
            let list = NSView(frame: candidates.contentView!.bounds)
            list.setAccessibilityElement(true)
            list.setAccessibilityRole(.list)
            list.wantsLayer = true
            list.layer?.backgroundColor = NSColor.green.cgColor
            candidates.contentView = list
            let indicator = NSPanel(contentRect: NSRect(x: 184, y: 308, width: 60, height: 42), styleMask: .borderless,
                                    backing: .buffered, defer: false)
            indicator.setAccessibilitySubrole(NSAccessibility.Subrole(rawValue: "AXDialog"))
            indicator.level = .floating
            indicator.contentView!.addSubview(NSButton(frame: indicator.contentView!.bounds))
            let dialog = NSPanel(contentRect: NSRect(x: 440, y: 425, width: 164, height: 94), styleMask: [.titled, .closable],
                                 backing: .buffered, defer: false)
            dialog.setAccessibilitySubrole(NSAccessibility.Subrole(rawValue: "AXDialog"))
            dialog.level = .floating
            parent.animationBehavior = .none
            parent.backgroundColor = .red
            parent.makeKeyAndOrderFront(nil)
            parent.makeFirstResponder(field)
            app.activate(ignoringOtherApps:true)
            for panel in [popup, indicator, dialog, candidates] {
                panel.hidesOnDeactivate = false
                panel.animationBehavior = .none
                panel.orderFront(nil)
            }
            let close = CommandLine.arguments.last!
            Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { timer in
                if let position = try? String(contentsOfFile: close + ".move", encoding: .utf8) {
                    try? FileManager.default.removeItem(atPath: close + ".move")
                    Task { @MainActor in candidates.setFrameOrigin(NSPointFromString(position)) }
                }
                if FileManager.default.fileExists(atPath: close) {
                    timer.invalidate()
                    Task { @MainActor in
                        candidates.orderOut(nil)
                        indicator.orderOut(nil)
                    }
                }
            }
            app.run()
            """, close.path]
        try helper.run()
        let pid = helper.processIdentifier
        defer {
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == pid { _ = prior?.activate() }
            if helper.isRunning { helper.terminate(); helper.waitUntilExit() }
        }
        var snapshot: SCShareableContent?
        for _ in 0..<120 {
            try input.check()
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: true)
            if content.windows.contains(where: { $0.owningApplication?.processID == pid && $0.frame.width == 170 }) {
                snapshot = content
                break
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        let content = try XCTUnwrap(snapshot)
        let owned = content.windows.filter { $0.owningApplication?.processID == pid }
        let parent = try XCTUnwrap(owned.first { $0.title == "Komado Parent" })
        let candidate = try XCTUnwrap(owned.first { $0.frame.width == 170 })
        let dialog = try XCTUnwrap(owned.first { $0.frame.width == 164 })
        let popup = try XCTUnwrap(owned.first { $0.title == "Komado Popup" })
        let element = try XCTUnwrap(WindowActions.element(for: parent, among: owned))
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "candidates")
        let output = MenuFrameProbe()
        track.add(output)
        defer { track.remove(output) }
        let route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(window: parent, displays: content.displays, element: element,
                                                     source: source, route: route) { _ in }
        defer { Task { try? await capture.stop() } }
        let point = CGPoint(x: candidate.frame.midX, y: candidate.frame.midY)
        let normalized = CGPoint(x: (point.x - parent.frame.minX) / parent.frame.width,
                                 y: (point.y - parent.frame.minY) / parent.frame.height)
        for _ in 0..<50 {
            if capture.attachedPanel?.window.id == candidate.windowID, let pixel = output.pixel(at: normalized), pixel[1] > 180 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        try input.check()
        let listed = try await WindowCatalog.all().filter { $0.processID == pid }
        XCTAssertEqual(Set(listed.map(\.info.id)), [parent.windowID, dialog.windowID])
        XCTAssertEqual(capture.attachedPanel?.window.id, candidate.windowID)
        XCTAssertGreaterThan(try XCTUnwrap(output.pixel(at: normalized))[1], 180)
        let mapping = try XCTUnwrap(capture.frameMapping)
        XCTAssertTrue(mapping.sourceSizeMatches(parent.frame.size), "\(mapping) for \(parent.frame)")
        let current = try XCTUnwrap(ControlWindowSnapshot.window(withID: parent.windowID))
        let indicator = try XCTUnwrap(owned.first { $0.frame.width == 60 })
        let extended = parent.frame.union(indicator.frame).size
        let transient = try XCTUnwrap(CaptureFrameMapping(frameSize: extended, contentRect: CGRect(origin: .zero, size: extended),
                                                          pixelsPerSourcePoint: 1))
        XCTAssertTrue(current.extendsToInputIndicator(transient))
        XCTAssertFalse(current.extendsToInputIndicator(mapping))
        let safety = WindowControlSafety(target: current, accessibilityElement: element)
        let windows = try XCTUnwrap(ControlWindowSnapshot.onScreen())
        let surface = ControlSurface.window(safety, current, windows, panel: capture.attachedPanel)
        XCTAssertEqual(ControlSurface.window(safety, current, windows).access(at: point, for: .click(.left), mapping: mapping), .covered)
        XCTAssertEqual(surface.access(at: point, for: .click(.left), mapping: mapping), .allowed)
        let other = CGPoint(x: dialog.frame.midX, y: dialog.frame.midY)
        XCTAssertEqual(ControlWindowSnapshot.at(other)?.id, dialog.windowID)
        XCTAssertEqual(surface.access(at: other, for: .click(.left), mapping: mapping), .covered)
        let unrelated = try XCTUnwrap(WindowActions.element(for: popup, among: owned))
        XCTAssertEqual(WindowOverlay.identify(unrelated), .popup)
        XCTAssertNil(FocusedWindow.popupOwner(of: unrelated, processID: pid))
        XCTAssertNil(capture.pointerLayout)
        func checkCandidate(at origin: NSPoint) async throws {
            let revision = capture.pointerRevision + 1
            try NSStringFromPoint(origin).write(to: move, atomically: true, encoding: .utf8)
            for _ in 0..<50 {
                if capture.pointerRevision >= revision, capture.attachedPanel?.window.bounds.minX == origin.x,
                   capture.frameMapping != nil { break }
                try await Task.sleep(for: .milliseconds(100))
            }
            try input.check()
            let panel = try XCTUnwrap(capture.attachedPanel)
            let expanded = try XCTUnwrap(capture.frameMapping)
            XCTAssertEqual(panel.window.bounds.minX, origin.x)
            XCTAssertFalse(parent.frame.contains(panel.window.bounds))
            XCTAssertTrue(expanded.sourceSizeMatches(panel.captureBounds.size))
            XCTAssertEqual(capture.pointerLayout, PointerLayout(revision: revision, width: Int(expanded.frameSize.width),
                                                                height: Int(expanded.frameSize.height)))
            XCTAssertFalse(capture.needsNewWindowMapping)
            let center = CGPoint(x: panel.window.bounds.midX, y: panel.window.bounds.midY)
            XCTAssertFalse(parent.frame.contains(center))
            let location = CGPoint(x: (center.x - panel.captureBounds.minX) / panel.captureBounds.width,
                                   y: (center.y - panel.captureBounds.minY) / panel.captureBounds.height)
            for _ in 0..<30 {
                if let pixel = output.pixel(at: location), pixel[1] > 180 { break }
                try await Task.sleep(for: .milliseconds(100))
            }
            XCTAssertGreaterThan(try XCTUnwrap(output.pixel(at: location))[1], 180)
            let visible = try XCTUnwrap(ControlWindowSnapshot.onScreen())
            let bounds = try XCTUnwrap(safety.captureBounds(for: current, mapping: expanded, windows: visible, attachedPanel: panel))
            let geometry = try XCTUnwrap(CaptureGeometry(revision: capture.pointerRevision, bounds: bounds))
            let surface = ControlSurface.window(safety, current, visible, panel: panel)
            // 変換候補だけを収録しても、実際のクリック先にはシステムのダイアログが重なることがある。
            var checkedVisiblePoint = false
            for fraction: CGFloat in [0.5, 0.25, 0.75] {
                let x = panel.window.bounds.minX + panel.window.bounds.width * fraction
                let point = CGPoint(x: x, y: center.y)
                guard !parent.frame.contains(point) else { continue }
                let normalizedX = (x - panel.captureBounds.minX) / panel.captureBounds.width
                let click = PointerInput(sequence: revision, captureRevision: revision, x: UInt32((normalizedX * 1_000_000).rounded()),
                                         y: UInt32((location.y * 1_000_000).rounded()), action: .click(.left))
                let mapped = try XCTUnwrap(click.point(in: geometry, mapping: expanded))
                XCTAssertEqual(mapped.x, point.x, accuracy: 1)
                XCTAssertEqual(mapped.y, point.y, accuracy: 1)
                let access = surface.access(at: mapped, for: .click(.left), mapping: expanded)
                if ControlWindowSnapshot.at(point) == panel.window {
                    XCTAssertEqual(access, .allowed)
                    checkedVisiblePoint = true
                } else {
                    XCTAssertNotEqual(access, .allowed)
                }
            }
            XCTAssertTrue(checkedVisiblePoint, "親ウインドウの外に表示された変換候補の位置を確認できませんでした。")
        }
        try await checkCandidate(at: NSPoint(x: 207, y: 140))
        for _ in 0..<2 {
            try await checkCandidate(at: NSPoint(x: 100, y: 370))
            let leftSize = try XCTUnwrap(capture.frameMapping).frameSize
            try await checkCandidate(at: NSPoint(x: 750, y: 370))
            XCTAssertEqual(capture.frameMapping?.frameSize, leftSize)
        }
        try Data().write(to: close)
        for _ in 0..<50 {
            if capture.attachedPanel == nil, capture.frameMapping != nil, let pixel = output.pixel(at: normalized), pixel[2] > 180 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNil(capture.attachedPanel)
        XCTAssertGreaterThan(try XCTUnwrap(output.pixel(at: normalized))[2], 180)
        XCTAssertTrue(try XCTUnwrap(capture.frameMapping).hasSameCoordinates(as: mapping))
        XCTAssertEqual(capture.pointerRevision, 7)
        XCTAssertFalse(capture.needsNewWindowMapping)
        XCTAssertFalse(current.extendsToInputIndicator(transient))
        XCTAssertTrue(current.extendsToInputIndicator(transient, previous: transient))
        try input.check()
        var size = extended
        let value = try XCTUnwrap(AXValueCreate(.cgSize, &size))
        XCTAssertEqual(AXUIElementSetAttributeValue(element, kAXSizeAttribute as CFString, value), .success)
        for _ in 0..<50 {
            if capture.needsNewWindowMapping, ControlWindowSnapshot.window(withID: parent.windowID)?.bounds.size == size { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertEqual(ControlWindowSnapshot.window(withID: parent.windowID)?.bounds.size, size)
        XCTAssertTrue(capture.needsNewWindowMapping)
        XCTAssertFalse(current.extendsToInputIndicator(transient, previous: transient))
    }

    @MainActor func testMenuAndDialogAreCapturedAndCanBeClicked() async throws {
        guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { throw XCTSkip("Permissions unavailable") }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("komado-menu-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let openFile = directory.appendingPathComponent("open")
        let selectedFile = directory.appendingPathComponent("selected")
        let dialogFile = directory.appendingPathComponent("open-dialog")
        let dialogSelectedFile = directory.appendingPathComponent("dialog-selected")
        let helper = Process(); helper.executableURL = URL(fileURLWithPath: "/usr/bin/swift")
        helper.arguments = ["-e", """
            import AppKit
            final class MenuTarget: NSObject { @objc func selected(_ sender: Any?) { FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/selected", contents: Data()) } }
            let app = NSApplication.shared; app.setActivationPolicy(.regular); let target = MenuTarget()
            let window = NSWindow(contentRect: NSRect(x: 200, y: 200, width: 360, height: 240), styleMask: [.titled, .closable], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false; window.title = "Komado Menu Probe"
            let view = NSView(); view.wantsLayer = true; view.layer?.backgroundColor = NSColor.red.cgColor; window.contentView = view
            window.makeKeyAndOrderFront(nil); app.activate(ignoringOtherApps: true)
            let timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { _ in
                let file = CommandLine.arguments[1] + "/open"
                if FileManager.default.fileExists(atPath: file) {
                    try? FileManager.default.removeItem(atPath: file)
                    let menu = NSMenu(); let item = menu.addItem(withTitle: "Komado Probe Item", action: #selector(MenuTarget.selected(_:)), keyEquivalent: ""); item.target = target
                    let event = NSEvent.mouseEvent(with: .rightMouseDown, location: NSPoint(x: 110, y: 100),
                                                   modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime,
                                                   windowNumber: window.windowNumber, context: nil, eventNumber: 1, clickCount: 1, pressure: 1)!
                    NSMenu.popUpContextMenu(menu, with: event, for: view)
                }
                let dialogPath = CommandLine.arguments[1] + "/open-dialog"
                if FileManager.default.fileExists(atPath: dialogPath) {
                    try? FileManager.default.removeItem(atPath: dialogPath)
                    let alert = NSAlert(); alert.messageText = "Komado Test Dialog"; alert.addButton(withTitle: "Confirm")
                    alert.layout()
                    alert.window.setFrameTopLeftPoint(NSPoint(x: window.frame.minX, y: window.frame.maxY))
                    alert.window.makeKeyAndOrderFront(nil)
                    if alert.runModal() == .alertFirstButtonReturn {
                        FileManager.default.createFile(atPath: CommandLine.arguments[1] + "/dialog-selected", contents: Data())
                    }
                }
            }
            app.run(); timer.invalidate()
            """, directory.path]
        helper.standardOutput = FileHandle.nullDevice; helper.standardError = FileHandle.nullDevice
        var input = try DesktopInput()
        let prior = NSWorkspace.shared.frontmostApplication
        try helper.run()
        defer {
            if helper.isRunning {
                if input.isIdle, NSWorkspace.shared.frontmostApplication?.processIdentifier == helper.processIdentifier {
                    _ = prior?.activate(options: [])
                }
                helper.terminate()
                helper.waitUntilExit()
            }
        }
        var content: SCShareableContent?
        for _ in 0..<150 {
            content = try await ShareableContentQuery.content(excludingDesktopWindows: false, onScreenWindowsOnly: true)
            if content?.windows.contains(where: { $0.owningApplication?.processID == helper.processIdentifier }) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let snapshot = try XCTUnwrap(content)
        let app = try XCTUnwrap(snapshot.applications.first { $0.processID == helper.processIdentifier })
        let display = try XCTUnwrap(snapshot.displays.first { $0.displayID == CGMainDisplayID() })
        let baseline = Set((ControlWindowSnapshot.onScreen() ?? []).filter { $0.processID == helper.processIdentifier }.map(\.id))
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "application-menu-test")
        let output = MenuFrameProbe()
        track.add(output)
        defer { track.remove(output) }
        let route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(application: app, display: display, source: source, route: route) { _ in }
        defer { Task { try? await capture.stop() } }
        try input.check()
        FileManager.default.createFile(atPath: openFile.path, contents: Data())
        var menuPoint: CGPoint?
        for _ in 0..<100 {
            let candidates = (ControlWindowSnapshot.onScreen() ?? []).filter {
                $0.processID == helper.processIdentifier && !baseline.contains($0.id) && $0.bounds.width > 20 && $0.bounds.height > 10
            }
            for popup in candidates {
                let point = CGPoint(x: popup.bounds.midX, y: popup.bounds.midY)
                var element: AXUIElement?, role: CFTypeRef?
                if AXUIElementCopyElementAtPosition(AXUIElementCreateSystemWide(), Float(point.x), Float(point.y), &element) == .success,
                   let element, AXUIElementCopyAttributeValue(element, kAXRoleAttribute as CFString, &role) == .success,
                   role as? String == kAXMenuItemRole as String, FocusedWindow.processID(at: point) == helper.processIdentifier {
                    menuPoint = point
                    break
                }
            }
            if menuPoint != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let point = try XCTUnwrap(menuPoint, "Menu item must be topmost")
        let hitProcessID = try XCTUnwrap(FocusedWindow.processID(at: point))
        XCTAssertTrue(ApplicationControlSafety(processID: helper.processIdentifier).permits(hitProcessID: hitProcessID))
        let windows = try XCTUnwrap(ControlWindowSnapshot.onScreen())
        let parent = try XCTUnwrap(windows.first { baseline.contains($0.id) && $0.bounds.contains(point) })
        let surface = ControlSurface.window(WindowControlSafety(target: parent), parent, windows)
        let windowMapping = try XCTUnwrap(CaptureFrameMapping(frameSize: parent.bounds.size,
            contentRect: CGRect(origin: .zero, size: parent.bounds.size), pixelsPerSourcePoint: 1))
        XCTAssertEqual(surface.access(at: point, for: .click(.left), mapping: windowMapping), .allowed)
        let samplePoint = CGPoint(x: (point.x - display.frame.minX) / display.frame.width,
                                  y: (point.y - display.frame.minY) / display.frame.height)
        var menuVisible = false
        for _ in 0..<50 {
            if let pixel = output.pixel(at: samplePoint), pixel[0] > 40, pixel[1] > 40 { menuVisible = true; break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(menuVisible, "The menu must appear in the application video")
        let bounds = CGDisplayBounds(display.displayID)
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: bounds))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: bounds.size, contentRect: CGRect(origin: .zero, size: bounds.size)))
        let x = UInt32(((point.x - bounds.minX) / bounds.width * 1_000_000).rounded())
        let y = UInt32(((point.y - bounds.minY) / bounds.height * 1_000_000).rounded())
        let dispatcher = PointerDispatcher()
        try input.check()
        guard FocusedWindow.processID(at: point) == helper.processIdentifier else { return XCTFail("Menu lost focus") }
        XCTAssertTrue(dispatcher.dispatch(PointerInput(sequence: 1, captureRevision: 1, x: x, y: y, action: .click(.left)), geometry: geometry, mapping: mapping))
        input.didClick()
        for _ in 0..<50 {
            if FileManager.default.fileExists(atPath: selectedFile.path) { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: selectedFile.path), "Menu item should receive the click")

        try input.check()
        FileManager.default.createFile(atPath: dialogFile.path, contents: Data())
        let applicationElement = AXUIElementCreateApplication(helper.processIdentifier)
        var button: AXUIElement?
        for _ in 0..<100 {
            button = findButton(in: applicationElement, title: "Confirm", depth: 8)
            if button != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let buttonBounds = try XCTUnwrap(button.flatMap { FocusedWindow.bounds(of: $0) }, "Dialog button must be accessible")
        let dialogPoint = CGPoint(x: buttonBounds.midX, y: buttonBounds.midY)
        for _ in 0..<30 {
            if FocusedWindow.processID(at: dialogPoint) == helper.processIdentifier { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        guard FocusedWindow.processID(at: dialogPoint) == helper.processIdentifier else { return XCTFail("Dialog is not topmost") }
        let dialogSample = CGPoint(x: (dialogPoint.x - bounds.minX) / bounds.width,
                                   y: (dialogPoint.y - bounds.minY) / bounds.height)
        var dialogVisible = false
        for _ in 0..<50 {
            if let pixel = output.pixel(at: dialogSample), pixel[0] > 40, pixel[1] > 40 { dialogVisible = true; break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(dialogVisible, "The dialog must appear in the application video")
        try await capture.stop()

        let contentWithDialog = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        let listed = try await WindowCatalog.shareableWindows(for: parent.processID, among: contentWithDialog.windows)
        XCTAssertEqual(listed.map(\.windowID), [parent.id])
        let owner = try XCTUnwrap(listed.first)
        let element = try XCTUnwrap(WindowActions.element(for: owner, among: contentWithDialog.windows))
        let windowRoute = MediaSessionGate()
        windowRoute.connected()
        let selected = try await DisplayCapture.start(window: owner, displays: contentWithDialog.displays, element: element,
                                                      source: source, route: windowRoute) { _ in }
        defer { Task { try? await selected.stop() } }
        for _ in 0..<50 {
            if selected.hasFrame, selected.attachedPanel != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let panel = try XCTUnwrap(selected.attachedPanel)
        let selectedMapping = try XCTUnwrap(selected.frameMapping)
        let safety = WindowControlSafety(target: parent, accessibilityElement: element)
        let visible = try XCTUnwrap(ControlWindowSnapshot.onScreen())
        let shared = ControlSurface.window(safety, parent, visible, panel: panel)
        XCTAssertEqual(shared.access(at: dialogPoint, for: .click(.left), mapping: selectedMapping), .allowed)
        let keyTarget = try XCTUnwrap(shared.keyboardTarget(isKey: true, bounds: parent.bounds))
        XCTAssertEqual(keyTarget.element, FocusedWindow.snapshot()?.element)
        XCTAssertNil(ControlSurface.window(safety, parent, visible).keyboardTarget(isKey: true, bounds: parent.bounds))
        let crop = try XCTUnwrap(safety.captureBounds(for: parent, mapping: selectedMapping, windows: visible, attachedPanel: panel))
        let location = CGPoint(x: (dialogPoint.x - crop.minX) / crop.width, y: (dialogPoint.y - crop.minY) / crop.height)
        let pixel = try XCTUnwrap(output.pixel(at: location))
        XCTAssertGreaterThan(pixel[0], 40)
        XCTAssertGreaterThan(pixel[1], 40)
        let dialogX = UInt32((location.x * 1_000_000).rounded())
        let dialogY = UInt32((location.y * 1_000_000).rounded())
        let selectedGeometry = try XCTUnwrap(CaptureGeometry(revision: selected.pointerRevision, bounds: crop))
        try input.check()
        guard FocusedWindow.processID(at: dialogPoint) == helper.processIdentifier else { return XCTFail("Dialog lost focus") }
        let click = PointerInput(sequence: 2, captureRevision: selected.pointerRevision, x: dialogX, y: dialogY, action: .click(.left))
        XCTAssertTrue(dispatcher.dispatch(click, geometry: selectedGeometry, mapping: selectedMapping))
        input.didClick()
        for _ in 0..<50 {
            if FileManager.default.fileExists(atPath: dialogSelectedFile.path),
               selected.attachedPanel == nil, selected.frameMapping?.sourceSizeMatches(parent.bounds.size) == true { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: dialogSelectedFile.path), "Dialog button should receive the click")
        XCTAssertNil(selected.attachedPanel)
        XCTAssertTrue(try XCTUnwrap(selected.frameMapping).sourceSizeMatches(parent.bounds.size))
        XCTAssertFalse(selected.needsNewWindowMapping)
        try await selected.stop()
    }

    private func findButton(in element: AXUIElement, title: String, depth: Int) -> AXUIElement? {
        var role: CFTypeRef?, value: CFTypeRef?
        if AXUIElementCopyAttributeValue(element, kAXRoleAttribute as CFString, &role) == .success,
           role as? String == kAXButtonRole as String,
           AXUIElementCopyAttributeValue(element, kAXTitleAttribute as CFString, &value) == .success,
           value as? String == title { return element }
        guard depth > 0, AXUIElementCopyAttributeValue(element, kAXChildrenAttribute as CFString, &value) == .success,
              let children = value as? [AXUIElement] else { return nil }
        for child in children {
            if let result = findButton(in: child, title: title, depth: depth - 1) { return result }
        }
        return nil
    }
}
