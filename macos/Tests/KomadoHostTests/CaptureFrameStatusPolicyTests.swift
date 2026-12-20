import KomadoCore
import ScreenCaptureKit
import XCTest
@testable import KomadoHost

final class CaptureFrameStatusPolicyTests: XCTestCase {
    @MainActor func testFullscreenToolbarIsIncludedOnlyWhenTheWindowSpansTheDisplay() {
        let display = CGRect(x: -1440, y: 120, width: 1440, height: 900)
        let page = CGRect(x: -1440, y: 208, width: 1440, height: 812)
        XCTAssertTrue(DisplayCapture.fillsDisplay(display, on: display, fullscreen: false))
        XCTAssertTrue(DisplayCapture.fillsDisplay(page, on: display, fullscreen: true))
        XCTAssertFalse(DisplayCapture.fillsDisplay(page, on: display, fullscreen: false))
        XCTAssertFalse(DisplayCapture.fillsDisplay(page.offsetBy(dx: 0, dy: -1), on: display, fullscreen: true))
        XCTAssertFalse(DisplayCapture.fillsDisplay(page.insetBy(dx: 10, dy: 0), on: display, fullscreen: true))
    }

    func testSpaceChangesAllowRoundingButRejectShiftedContent() throws {
        let frame = CGSize(width: 1820, height: 1136)
        func mapping(_ x: CGFloat) throws -> CaptureFrameMapping {
            try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect: CGRect(x: x, y: 0, width: 1817.6, height: 1136),
                                               pixelsPerSourcePoint: 1136.0 / 900))
        }
        var layout = CaptureLayout()
        layout.update(try mapping(1.2))
        layout.update(try mapping(0))
        layout.update(try mapping(1.2))
        XCTAssertFalse(layout.changed)
        var shifted = CaptureLayout()
        shifted.update(try mapping(0))
        shifted.update(try mapping(1.2))
        shifted.update(try mapping(2))
        XCTAssertTrue(shifted.changed)
    }

    func testSpaceAnimationDoesNotReplaceTheLastUsableFullscreenFrame() throws {
        func mapping(width: CGFloat) throws -> CaptureFrameMapping {
            let frame = CGSize(width: 1820, height: 1136)
            let scale = min(frame.width / width, frame.height / 900)
            return try XCTUnwrap(CaptureFrameMapping(frameSize: frame,
                contentRect: CGRect(x: 0, y: 0, width: width * scale, height: 900 * scale), pixelsPerSourcePoint: scale))
        }
        var layout = CaptureLayout()
        let initial = try mapping(width: 1440)
        XCTAssertTrue(layout.update(initial))
        layout.expectedSourceSize = CGSize(width: 1440, height: 900)
        for width: CGFloat in [1482, 1470] {
            XCTAssertFalse(layout.update(try mapping(width: width)))
            XCTAssertEqual(layout.current, initial)
        }
        XCTAssertTrue(layout.update(initial))
        XCTAssertFalse(layout.changed)

        layout.expectedSourceSize = nil
        XCTAssertTrue(layout.update(try mapping(width: 1200)))
        XCTAssertTrue(layout.changed)
    }

    func testCropChangeRejectsIntermediateFramesButAllowsSubsequentResizing() throws {
        func mapping(_ width: CGFloat) throws -> CaptureFrameMapping {
            let size = CGSize(width: width, height: 480)
            return try XCTUnwrap(CaptureFrameMapping(frameSize: size, contentRect: CGRect(origin: .zero, size: size),
                                                     pixelsPerSourcePoint: 1))
        }
        var layout = CaptureLayout()
        let window = try mapping(720)
        let display = try mapping(1440)
        layout.update(window)
        layout.expectedSourceSize = window.sourceSize
        XCTAssertFalse(layout.update(display))
        XCTAssertTrue(layout.update(window))
        layout.finishCropUpdate()
        XCTAssertFalse(layout.update(display))
        XCTAssertTrue(layout.update(window))
        XCTAssertFalse(layout.changed)
        XCTAssertTrue(layout.update(try mapping(760)))
        XCTAssertTrue(layout.changed)
    }

    func testOldFramesCannotProvideCoordinatesAfterMenuOrSheetResizesTheContent() throws {
        let frame = CGSize(width: 1280, height: 720)
        let content = CGRect(origin: .zero, size: frame)
        let initial = try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect: content, pixelsPerSourcePoint: 2))
        for next in [try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect: content.insetBy(dx: 0, dy: 20), pixelsPerSourcePoint: 2)),
                     try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect: content, pixelsPerSourcePoint: 1.75))] {
            var layout = CaptureLayout()
            layout.update(initial)
            layout.update(nil)
            layout.update(initial)
            XCTAssertFalse(layout.changed)
            layout.update(next)
            XCTAssertTrue(layout.changed)
            layout.update(initial)
            XCTAssertTrue(layout.changed)
            var refreshed = CaptureLayout()
            refreshed.update(next)
            XCTAssertFalse(refreshed.changed)
        }
    }

    func testStreamStopDistinguishesUserActionFromPermissionDenial() {
        func reason(_ code: SCStreamError.Code) -> DisplayCapture.StopReason {
            .init(error: NSError(domain: SCStreamError.errorDomain, code: code.rawValue))
        }
        XCTAssertEqual(reason(.userStopped), .userStopped)
        XCTAssertEqual(reason(.userDeclined), .permissionRequired)
        XCTAssertEqual(reason(.noCaptureSource), .sourceUnavailable)
        XCTAssertEqual(reason(.failedToStopAudioCapture), .audioUnavailable)
        XCTAssertEqual(.init(error: DisplayCapture.CaptureError.permissionRequired), DisplayCapture.StopReason.permissionRequired)
        XCTAssertEqual(.init(error: HostPermission.screenRecording), DisplayCapture.StopReason.permissionRequired)
    }

    func testSuspensionDiscardsTheLastFrameWithoutEndingCapture() {
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .complete), .deliver)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .idle), .repeatIfIdle)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .started), .reset)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .blank), .stop)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .suspended), .reset)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .stopped), .stop)
    }
}
