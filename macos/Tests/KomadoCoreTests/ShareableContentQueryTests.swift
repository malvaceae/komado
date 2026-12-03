import ScreenCaptureKit
import XCTest
@testable import KomadoCore

final class ShareableContentQueryTests: XCTestCase {
    @MainActor
    func testLookupErrorMakesTheCatalogUnavailable() async {
        do {
            _ = try await ShareableContentQuery.request { complete in
                complete(nil, SCStreamError(.internalError))
            }
            XCTFail("A failed lookup must report an unavailable catalog")
        } catch ShareableContentQuery.Failure.unavailable {
        } catch {
            XCTFail("Unexpected error: \(error)")
        }
    }

    @MainActor
    func testDeniedLookupRequiresScreenRecordingPermission() async {
        do {
            _ = try await ShareableContentQuery.request { complete in
                complete(nil, SCStreamError(.userDeclined))
            }
            XCTFail("A denied lookup must report that screen recording permission is required")
        } catch HostPermission.screenRecording {
        } catch {
            XCTFail("Unexpected error: \(error)")
        }
    }

    @MainActor
    func testMissingCompletionEndsTheRequest() async {
        do {
            _ = try await ShareableContentQuery.request { _ in }
            XCTFail("A request without a reply must fail")
        } catch ShareableContentQuery.Failure.unavailable {
        } catch {
            XCTFail("Unexpected error: \(error)")
        }
    }

    @MainActor
    func testCancellationEndsAWaitingRequest() async {
        let started = expectation(description: "request started")
        let request = Task {
            do {
                _ = try await ShareableContentQuery.request { _ in started.fulfill() }
                return false
            } catch is CancellationError {
                return true
            } catch {
                return false
            }
        }
        await fulfillment(of: [started], timeout: 2)
        request.cancel()
        let cancelled = await request.value
        XCTAssertTrue(cancelled)
    }
}
