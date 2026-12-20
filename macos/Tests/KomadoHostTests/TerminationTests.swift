import XCTest
@testable import KomadoHost

final class TerminationTests: XCTestCase {
    @MainActor func testRepliesOnceAfterTheCleanupFinishes() async throws {
        var replies = 0
        let replied = expectation(description: "reply")
        HostAppDelegate.finish(within: .seconds(5), work: { try? await Task.sleep(for: .milliseconds(50)) }) {
            replies += 1
            replied.fulfill()
        }
        await fulfillment(of: [replied], timeout: 2)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(replies, 1)
    }

    @MainActor func testRepliesAtTheDeadlineWhenTheCleanupStalls() async throws {
        var replies = 0
        let replied = expectation(description: "reply")
        let started = ContinuousClock.now
        HostAppDelegate.finish(within: .milliseconds(200), work: { try? await Task.sleep(for: .seconds(30)) }) {
            replies += 1
            replied.fulfill()
        }
        await fulfillment(of: [replied], timeout: 2)
        XCTAssertLessThan(ContinuousClock.now - started, .seconds(2))
        XCTAssertEqual(replies, 1)
    }
}
