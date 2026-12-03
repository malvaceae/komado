import KomadoCore
import ScreenCaptureKit
import XCTest
@testable import KomadoHost

final class CaptureFrameStatusPolicyTests: XCTestCase {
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

    func testBlankSuspendedOrStoppedFramesEndCapture() {
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .complete), .deliver)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .idle), .repeatIfIdle)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .started), .reset)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .blank), .stop)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .suspended), .stop)
        XCTAssertEqual(CaptureFrameStatusPolicy.action(for: .stopped), .stop)
    }
}
