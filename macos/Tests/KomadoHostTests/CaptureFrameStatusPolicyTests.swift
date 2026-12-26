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

    func testCandidateCropOnlyPublishesMatchingFramesAndDoesNotReuseARevision() throws {
        func mapping(width: Int, height: Int, sourceHeight: CGFloat) throws -> CaptureFrameMapping {
            let size = CGSize(width: width, height: height)
            let scale = min(size.width / 1010, size.height / sourceHeight)
            return try XCTUnwrap(CaptureFrameMapping(frameSize: size, contentRect:
                CGRect(x: 0, y: 0, width: 1010 * scale, height: sourceHeight * scale), pixelsPerSourcePoint: scale))
        }
        let bounds = CGRect(x: 106, y: 45, width: 1010, height: 476)
        let crop = CGRect(x: 106, y: 45, width: 1010, height: 622)
        let parent = try mapping(width: 920, height: 432, sourceHeight: 476)
        let expanded = try mapping(width: 808, height: 496, sourceHeight: 622)
        let transitional = try mapping(width: 808, height: 496, sourceHeight: 476)
        var layout = CaptureLayout()
        XCTAssertTrue(layout.update(parent))
        layout.beginCropUpdate(from: bounds, to: crop, frameSize: expanded.frameSize)
        XCTAssertFalse(layout.update(parent))
        XCTAssertFalse(layout.update(transitional))
        XCTAssertNil(layout.current)
        XCTAssertNil(layout.pointerLayout)
        XCTAssertTrue(layout.update(expanded))
        layout.finishCropUpdate()
        XCTAssertFalse(layout.update(transitional))
        XCTAssertTrue(layout.update(expanded))
        XCTAssertEqual(layout.pointerLayout, PointerLayout(revision: 2, width: 808, height: 496))
        layout.beginCropUpdate(from: crop, to: bounds, frameSize: parent.frameSize)
        layout.finishCropUpdate()
        XCTAssertFalse(layout.update(expanded))
        XCTAssertTrue(layout.update(parent))
        XCTAssertFalse(layout.update(expanded))
        XCTAssertEqual(layout.current, parent)
        XCTAssertEqual(layout.pointerLayout, PointerLayout(revision: 3, width: 920, height: 432))
        XCTAssertFalse(layout.changed)
    }

    func testChangingOnlyTheCaptureFilterKeepsDragCoordinates() throws {
        let bounds = CGRect(x: 141, y: 65, width: 656, height: 422)
        let frame = CGRect(origin: .zero, size: bounds.size)
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: frame.size, contentRect: frame, pixelsPerSourcePoint: 1))
        var layout = CaptureLayout()
        XCTAssertTrue(layout.update(mapping))
        layout.beginCropUpdate(from: bounds, to: bounds, frameSize: frame.size)
        XCTAssertEqual(layout.current, mapping)
        layout.finishCropUpdate()
        XCTAssertTrue(layout.update(mapping))
        XCTAssertNil(layout.pointerLayout)

        var resized = layout
        resized.beginCropUpdate(from: bounds, to: bounds, frameSize: CGSize(width: 328, height: 211))
        XCTAssertNil(resized.current)
        var moved = layout
        moved.beginCropUpdate(from: bounds, to: bounds.offsetBy(dx: 1, dy: 0), frameSize: frame.size)
        XCTAssertNil(moved.current)
        let expanded = bounds.insetBy(dx: -1, dy: 0)
        layout.beginCropUpdate(from: expanded, to: expanded, frameSize: frame.size)
        XCTAssertNil(layout.current)
    }

    func testSlightCandidateOverflowUpdatesCoordinatesEvenAtTheSameResolution() throws {
        let frame = CGSize(width: 912, height: 434)
        let parent = CGRect(x: 100, y: 80, width: 1010, height: 480)
        let expanded = parent.union(CGRect(x: 250, y: 406, width: 180, height: 155))
        func mapping(_ bounds: CGRect) throws -> CaptureFrameMapping {
            let scale = min(frame.width / bounds.width, frame.height / bounds.height)
            return try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect:
                CGRect(x: 0, y: 0, width: bounds.width * scale, height: bounds.height * scale), pixelsPerSourcePoint: scale))
        }
        var layout = CaptureLayout()
        let original = try mapping(parent)
        let next = try mapping(expanded)
        XCTAssertTrue(layout.update(original))
        layout.beginCropUpdate(from: parent, to: parent, frameSize: frame)
        layout.finishCropUpdate()
        XCTAssertTrue(layout.update(original))
        XCTAssertNil(layout.pointerLayout)
        layout.beginCropUpdate(from: parent, to: expanded, frameSize: frame)
        layout.finishCropUpdate()
        XCTAssertFalse(layout.update(original))
        XCTAssertNil(layout.current)
        XCTAssertTrue(layout.update(next))
        XCTAssertEqual(layout.pointerLayout, PointerLayout(revision: 2, width: 912, height: 434))
        layout.beginCropUpdate(from: expanded, to: parent, frameSize: frame)
        layout.finishCropUpdate()
        XCTAssertFalse(layout.update(next))
        XCTAssertTrue(layout.update(original))
        XCTAssertEqual(layout.pointerLayout, PointerLayout(revision: 3, width: 912, height: 434))
        XCTAssertFalse(layout.changed)
    }

    func testOpeningAndClosingAnOverflowingMenuOnlyRevisesPointerCoordinates() throws {
        let frame = CGSize(width: 1728, height: 1186)
        func mapping(width: CGFloat = 970, height: CGFloat) throws -> CaptureFrameMapping {
            let scale = frame.height / height
            return try XCTUnwrap(CaptureFrameMapping(frameSize: frame, contentRect:
                CGRect(x: 0, y: 0, width: width * scale, height: frame.height), pixelsPerSourcePoint: scale))
        }
        let parent = try mapping(height: 666)
        let preview = try mapping(width: 971, height: 667)
        let menu = try mapping(height: 745)
        var layout = CaptureLayout()
        layout.update(parent)
        for next in [preview, parent] {
            layout.update(next, windowSizeUnchanged: true)
            layout.update(next)
            XCTAssertEqual(layout.current, next)
            XCTAssertNil(layout.pointerLayout)
            XCTAssertFalse(layout.changed)
        }
        for (index, next) in [menu, parent, menu, parent].enumerated() {
            layout.update(next, windowSizeUnchanged: true)
            layout.update(next)
            XCTAssertEqual(layout.current, next)
            XCTAssertEqual(layout.pointerLayout, PointerLayout(revision: UInt64(index + 2), width: 1728, height: 1186))
            XCTAssertFalse(layout.changed)
        }
        layout.update(preview)
        XCTAssertTrue(layout.changed)
    }

    func testOldFramesCannotProvideCoordinatesAfterWindowResize() throws {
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
