import AppKit
import CoreGraphics
import Foundation
import Network
import ScreenCaptureKit
import LiveKitWebRTC
import XCTest
@testable import KomadoHost

final class DisplayCaptureTests: XCTestCase {
    @MainActor
    func testStaticWindowFrameIsDeliveredAfterConnection() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        var target: SCWindow?
        for _ in 0..<30 {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
            target = content.windows.first { $0.windowID == CGWindowID(window.windowNumber) }
            if target != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "static-window-test")
        let counter = FrameCounter()
        track.add(counter)
        defer { track.remove(counter) }
        let route = MediaSessionGate()
        let capturedWindow = try XCTUnwrap(target)
        let audio = AudioCapture()
        let starting = Task { try await DisplayCapture.start(window: capturedWindow, source: source, route: route, audio: audio) { _ in } }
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
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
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
                                                     maximumMacroblocks: CaptureResolution.reduced.maximumMacroblocks) { _ in stoppedUnexpectedly.fulfill() }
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
        var target: SCWindow?
        for _ in 0..<30 {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
            target = content.windows.first {
                $0.windowID == CGWindowID(window.windowNumber) && $0.frame.width > 1 && $0.frame.height > 1
            }
            if target != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let capturedWindow = try XCTUnwrap(target)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "window-test")
        let counter = FrameCounter()
        track.add(counter)
        defer { track.remove(counter) }
        let route = MediaSessionGate()
        route.connected()
        let stopped = expectation(description: "closed window stops capture")
        let capture = try await DisplayCapture.start(window: capturedWindow, source: source, route: route) { _ in stopped.fulfill() }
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
    func testWindowResizeNotifiesOfNewLayoutAndKeepsCapture() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission unavailable for test runner") }
        let window = try makeWindow()
        defer { window.close() }
        var target: SCWindow?
        for _ in 0..<30 {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
            target = content.windows.first {
                $0.windowID == CGWindowID(window.windowNumber) && $0.frame.width > 1 && $0.frame.height > 1
            }
            if target != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let capturedWindow = try XCTUnwrap(target)
        let factory = MediaFactory.create()
        let source = factory.videoSource(forScreenCast: true)
        let route = MediaSessionGate()
        route.connected()
        let layout = expectation(description: "Initial and resized frame layout")
        layout.expectedFulfillmentCount = 2
        layout.assertForOverFulfill = false
        let capture = try await DisplayCapture.start(window: capturedWindow, source: source, route: route, onLayoutChanged: {
            layout.fulfill()
        }) { _ in }
        for _ in 0..<50 {
            if capture.frameMapping != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let originalMapping = try XCTUnwrap(capture.frameMapping)
        var frame = window.frame
        frame.size.width += 60
        frame.size.height += 40
        window.setFrame(frame, display: true)
        await fulfillment(of: [layout], timeout: 5)
        XCTAssertTrue(route.isAllowed)
        XCTAssertNotEqual(try XCTUnwrap(capture.frameMapping), originalMapping)
        try await capture.stop()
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
