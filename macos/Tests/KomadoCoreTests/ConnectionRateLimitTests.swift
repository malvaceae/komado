import XCTest
@testable import KomadoCore

final class ConnectionRateLimitTests: XCTestCase {
    func testLimitsAttemptsAndRecoversAfterWindow() {
        var limit = ConnectionRateLimit()
        for _ in 0..<10 { XCTAssertNil(limit.admit(at: .zero)) }
        XCTAssertEqual(limit.admit(at: .seconds(1)), .seconds(59))
        XCTAssertEqual(limit.admit(at: .seconds(59)), .seconds(1))
        XCTAssertNil(limit.admit(at: .seconds(60)))
    }

    func testAuthenticationOnlyRemovesTheLatestAttempt() {
        var limit = ConnectionRateLimit()
        for _ in 0..<9 { XCTAssertNil(limit.admit(at: .zero)) }
        XCTAssertNil(limit.admit(at: .seconds(1)))
        limit.confirmAuthentication()
        XCTAssertNil(limit.admit(at: .seconds(2)))
        XCTAssertEqual(limit.admit(at: .seconds(2)), .seconds(58))
    }
}
