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
