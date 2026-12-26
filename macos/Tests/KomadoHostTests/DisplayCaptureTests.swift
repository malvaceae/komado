import AppKit
import CoreGraphics
import CoreImage
import CoreVideo
import Foundation
import KomadoCore
import Network
import ScreenCaptureKit
import LiveKitWebRTC
import XCTest
@testable import KomadoHost

final class DisplayCaptureTests: DesktopTestCase {
    @MainActor
    func testWindowMarkerMapsToItsScreenLocation() async throws {
        try await checkWindowMarkerMapsToItsScreenLocation(attachedSheet: false)
    }

    @MainActor
    func testAttachedSheetMarkerMapsToItsScreenLocation() async throws {
        guard #available(macOS 14.2, *) else { throw XCTSkip("Requires macOS 14.2") }
        try await checkWindowMarkerMapsToItsScreenLocation(attachedSheet: true)
    }

    @MainActor
    private func checkWindowMarkerMapsToItsScreenLocation(attachedSheet: Bool) async throws {
        guard #available(macOS 14, *), CGPreflightScreenCaptureAccess() else { throw XCTSkip("Requires macOS 14 and screen capture permission") }
        let window = try makeWindow()
        let sheet = attachedSheet ? NSWindow(contentRect: CGRect(x: 0, y: 0, width: 220, height: 130),
                                             styleMask: [.titled], backing: .buffered, defer: false) : nil
        sheet?.isReleasedWhenClosed = false
        defer {
            if let sheet {
                if sheet.sheetParent === window { window.endSheet(sheet) }
                sheet.close()
            }
            window.close()
        }
        let markerWindow = sheet ?? window
        let marker = WindowMarkerView(frame: try XCTUnwrap(markerWindow.contentView).bounds)
        if !attachedSheet { markerWindow.contentView = marker }
        window.hasShadow = true
        window.display()
        let (capturedWindow, displays) = try await shareableWindow(window)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "window-marker-test")
        let renderer = WindowMarkerRenderer()
        track.add(renderer)
        defer { track.remove(renderer) }
        let route = MediaSessionGate()
        route.connected()
        let capture = try await DisplayCapture.start(window: capturedWindow, displays: displays, source: source, route: route) { _ in }
        if let sheet {
            window.beginSheet(sheet, completionHandler: nil)
            // シートの表示アニメーションが終わってから座標を測る目印を描画する。
            try await Task.sleep(for: .milliseconds(750))
            sheet.contentView = marker
            sheet.display()
        }
        for _ in 0..<50 {
            if renderer.point != nil && capture.frameMapping != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let normalizedFrame = try XCTUnwrap(renderer.point)
        let mapping = try XCTUnwrap(capture.frameMapping)
        try await capture.stop()
        let normalized = try XCTUnwrap(mapping.normalizedContentPoint(x: normalizedFrame.x, y: normalizedFrame.y))
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: capturedWindow.frame))
        let mapped = try XCTUnwrap(geometry.point(x: normalized.x, y: normalized.y, captureRevision: 1))
        let expected = markerWindow.convertPoint(toScreen: marker.convert(marker.center, to: nil))
        XCTAssertEqual(mapped.x, expected.x, accuracy: 1)
        XCTAssertEqual(mapped.y, CGDisplayBounds(CGMainDisplayID()).height - expected.y, accuracy: 1)
    }

    @MainActor
    func testStaticWindowFrameIsDeliveredAfterConnection() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        let (capturedWindow, displays) = try await shareableWindow(window)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "static-window-test")
        let counter = FrameCounter()
        track.add(counter)
        defer { track.remove(counter) }
        let route = MediaSessionGate()
        let audio = AudioCapture()
        let starting = Task { try await DisplayCapture.start(window: capturedWindow, displays: displays, source: source, route: route, audio: audio) { _ in } }
        try await Task.sleep(for: .seconds(2))
        XCTAssertEqual(counter.value, 0)
        route.connected()
        let capture = try await starting.value
        for _ in 0..<50 {
            if capture.frameMapping != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNotNil(capture.frameMapping)
        for _ in 0..<30 {
            if counter.value > 0 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertGreaterThan(counter.value, 0, "A static window must be shown after the peer connects")
        let scale = Double(window.screen?.backingScaleFactor ?? 1)
        let expected = try DisplayCapture.dimensions(width: Int(capturedWindow.frame.width.rounded(.up)),
                                                     height: Int(capturedWindow.frame.height.rounded(.up)), scale: scale)
        XCTAssertEqual(counter.frameSize, CGSize(width: expected.width, height: expected.height))
        try await capture.setAudioEnabled(true)
        try await capture.setAudioEnabled(false)
        try await capture.stop()
    }

    @MainActor
    func testDisplayFramesReachVideoTrackAndStop() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: false, onScreenWindowsOnly: true)
        guard let display = content.displays.first(where: { $0.displayID == CGMainDisplayID() }) else {
            throw XCTSkip("Main display unavailable")
        }
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "test")
        let counter = FrameCounter()
        track.add(counter)
        defer { track.remove(counter) }
        let route = MediaSessionGate()
        route.connected()
        let stoppedUnexpectedly = expectation(description: "capture remains stable")
        stoppedUnexpectedly.isInverted = true
        let capture = try await DisplayCapture.start(display: display, source: source, route: route,
                                                     limits: CaptureLimits(resolution: .reduced, frameRate: .reduced)) { _ in stoppedUnexpectedly.fulfill() }
        try await Task.sleep(for: .seconds(2))
        XCTAssertNotNil(capture.frameMapping)
        let size = try XCTUnwrap(counter.frameSize)
        let blocksWide = (Int(size.width) + 15) / 16, blocksHigh = (Int(size.height) + 15) / 16
        XCTAssertLessThanOrEqual(blocksWide * blocksHigh, 1620)
        XCTAssertLessThanOrEqual(size.width, CGFloat(display.width))
        XCTAssertLessThanOrEqual(size.height, CGFloat(display.height))
        await fulfillment(of: [stoppedUnexpectedly], timeout: 0.1)
        try await capture.stop()
        let countAfterStop = counter.value
        XCTAssertGreaterThan(countAfterStop, 0)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(counter.value, countAfterStop)
    }

    @MainActor
    func testOwnWindowFramesReachVideoTrackAndStop() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        let (capturedWindow, displays) = try await shareableWindow(window)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "window-test")
        let counter = FrameCounter()
        track.add(counter)
        defer { track.remove(counter) }
        let route = MediaSessionGate()
        route.connected()
        let stopped = expectation(description: "closed window stops capture")
        let capture = try await DisplayCapture.start(window: capturedWindow, displays: displays, source: source, route: route) { _ in stopped.fulfill() }
        try await Task.sleep(for: .seconds(2))
        XCTAssertGreaterThan(counter.value, 0)
        let lateViewer = FrameCounter()
        track.add(lateViewer)
        defer { track.remove(lateViewer) }
        for _ in 0..<30 {
            if lateViewer.value > 0 { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertGreaterThan(lateViewer.value, 0, "A viewer attaching to an unchanged window must still receive a frame")
        window.close()
        await fulfillment(of: [stopped], timeout: 10)
        try await capture.stop()
        let countAfterStop = counter.value
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(counter.value, countAfterStop)
    }

    @MainActor
    func testWindowTitleFollowsTheSharedWindowWithoutRestartingCapture() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        let (capturedWindow, displays) = try await shareableWindow(window)
        let factory = MediaFactory.create()
        let route = MediaSessionGate()
        route.connected()
        let initial = expectation(description: "Current window title")
        let renamed = expectation(description: "New window title")
        let untitled = expectation(description: "Cleared window title")
        var titles: [String] = []
        let capture = try await DisplayCapture.start(window: capturedWindow, displays: displays,
            source: factory.videoSource(forScreenCast: true), route: route, onTitleChanged: { title in
                titles.append(title)
                switch titles.count {
                case 1: initial.fulfill()
                case 2: renamed.fulfill()
                case 3: untitled.fulfill()
                default: XCTFail("Unexpected title update")
                }
            }, onStopped: { _ in XCTFail("Title change stopped capture") })
        await fulfillment(of: [initial], timeout: 5)
        window.title = "改名後の文書"
        await fulfillment(of: [renamed], timeout: 5)
        window.title = ""
        await fulfillment(of: [untitled], timeout: 5)
        XCTAssertEqual(titles, ["Komado capture test", "改名後の文書", "タイトルなし"])
        XCTAssertTrue(route.isAllowed)
        XCTAssertFalse(capture.needsNewWindowMapping)
        try await capture.stop()
    }

    @MainActor
    func testWindowResizeNotifiesOfNewLayoutAndKeepsCapture() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        let (capturedWindow, displays) = try await shareableWindow(window)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let route = MediaSessionGate()
        route.connected()
        let layout = expectation(description: "Initial and resized frame layout")
        layout.expectedFulfillmentCount = 2
        layout.assertForOverFulfill = false
        let capture = try await DisplayCapture.start(window: capturedWindow, displays: displays, source: source, route: route, onLayoutChanged: {
            layout.fulfill()
        }) { _ in }
        for _ in 0..<50 {
            if capture.frameMapping != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNotNil(capture.frameMapping)
        var frame = window.frame
        frame.size.width += 60
        frame.size.height += 40
        window.setFrame(frame, display: true)
        await fulfillment(of: [layout], timeout: 5)
        XCTAssertTrue(route.isAllowed)
        XCTAssertNil(capture.frameMapping)
        XCTAssertTrue(capture.needsNewWindowMapping)
        try await capture.stop()
    }

    @MainActor
    private func shareableWindow(_ window: NSWindow) async throws -> (SCWindow, [SCDisplay]) {
        let id = CGWindowID(window.windowNumber)
        for _ in 0..<30 {
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: false, onScreenWindowsOnly: false)
            if let target = content.windows.first(where: { $0.windowID == id && $0.frame.width > 1 && $0.frame.height > 1 }) {
                return (target, content.displays)
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        throw DisplayCapture.CaptureError.targetUnavailable
    }

    @MainActor
    private func makeWindow() throws -> NSWindow {
        guard CGDisplayIsActive(CGMainDisplayID()) != 0 else { throw XCTSkip("Window capture requires an active display") }
        let app = NSApplication.shared
        let previousPolicy = app.activationPolicy()
        app.setActivationPolicy(.accessory)
        addTeardownBlock { @MainActor in app.setActivationPolicy(previousPolicy) }
        let window = NSWindow(contentRect: CGRect(x: 40, y: 40, width: 320, height: 240),
                              styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.animationBehavior = .none
        window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        window.title = "Komado capture test"
        window.contentView = NSTextField(labelWithString: "Komado")
        window.orderBack(nil)
        window.display()
        return window
    }
}

private final class WindowMarkerView: NSView {
    let center = CGPoint(x: 70, y: 55)
    override func draw(_ dirtyRect: NSRect) {
        NSColor.black.setFill()
        bounds.fill()
        NSColor.blue.setFill()
        CGRect(x: center.x - 10, y: center.y - 10, width: 20, height: 20).fill()
    }
}

enum CaptureTestFrame {
    private static let context = CIContext()

    // 収録したYUVの輝度と色差は別の面にある。色を比較するときだけBGRAに変換する。
    static func bgra(_ input: CVPixelBuffer) -> CVPixelBuffer? {
        if CVPixelBufferGetPixelFormatType(input) == kCVPixelFormatType_32BGRA { return input }
        var output: CVPixelBuffer?
        let attributes = [kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary] as CFDictionary
        guard CVPixelBufferCreate(nil, CVPixelBufferGetWidth(input), CVPixelBufferGetHeight(input),
                                  kCVPixelFormatType_32BGRA, attributes, &output) == kCVReturnSuccess,
              let output else { return nil }
        context.render(CIImage(cvPixelBuffer: input), to: output)
        return output
    }
}

final class WindowMarkerRenderer: NSObject, LKRTCVideoRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var detected: CGPoint?
    private let green: Bool

    init(green: Bool = false) { self.green = green }

    var point: CGPoint? { lock.withLock { detected } }
    func setSize(_ size: CGSize) {}

    func renderFrame(_ frame: LKRTCVideoFrame?) {
        guard point == nil, let buffer = frame?.buffer as? LKRTCCVPixelBuffer else { return }
        guard let image = CaptureTestFrame.bgra(buffer.pixelBuffer),
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let bytes = CVPixelBufferGetBaseAddress(image)?.assumingMemoryBound(to: UInt8.self) else { return }
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image)
        let rowBytes = CVPixelBufferGetBytesPerRow(image)
        // マウスポインターが目印に重なっても中心がずれないよう、矩形の両端から測る。
        var minX = width, minY = height, maxX = -1, maxY = -1
        for y in 0..<height {
            for x in 0..<width {
                let pixel = bytes.advanced(by: y * rowBytes + x * 4)
                guard pixel[green ? 1 : 0] > 200, pixel[green ? 0 : 1] < 140, pixel[2] < 140 else { continue }
                minX = min(minX, x)
                maxX = max(maxX, x)
                minY = min(minY, y)
                maxY = max(maxY, y)
            }
        }
        if maxX >= minX, maxY >= minY {
            let x = Double(minX + maxX + 1) / (2 * Double(width))
            let y = Double(minY + maxY + 1) / (2 * Double(height))
            lock.withLock { detected = CGPoint(x: x, y: y) }
        }
    }
}

final class FrameCounter: NSObject, LKRTCVideoRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    private var lastFrameSize: CGSize?
    var value: Int { lock.withLock { count } }
    var frameSize: CGSize? { lock.withLock { lastFrameSize } }
    func setSize(_ size: CGSize) {}
    func renderFrame(_ frame: LKRTCVideoFrame?) {
        if let frame { lock.withLock { count += 1; lastFrameSize = CGSize(width: Int(frame.width), height: Int(frame.height)) } }
    }
}
