import Network
import XCTest
@testable import KomadoCore

final class ConnectionRateLimitTests: XCTestCase {
    func testLimitsAttemptsPerSourceAndRecoversAfterWindow() {
        var limit = ConnectionRateLimit()
        for _ in 0..<10 { XCTAssertTrue(limit.admit("192.0.2.1", at: .zero)) }
        XCTAssertFalse(limit.admit("192.0.2.1", at: .seconds(1)))
        XCTAssertTrue(limit.admit("192.0.2.2", at: .seconds(1)))
        XCTAssertFalse(limit.admit("192.0.2.1", at: .seconds(59)))
        XCTAssertTrue(limit.admit("192.0.2.1", at: .seconds(60)))
    }

    func testAuthenticationOnlyRemovesTheLatestAttemptOfThatSource() {
        var limit = ConnectionRateLimit()
        for _ in 0..<10 { XCTAssertTrue(limit.admit("192.0.2.1", at: .zero)) }
        limit.confirmAuthentication("192.0.2.2")
        XCTAssertFalse(limit.admit("192.0.2.1", at: .seconds(1)))
        limit.confirmAuthentication("192.0.2.1")
        XCTAssertTrue(limit.admit("192.0.2.1", at: .seconds(2)))
        XCTAssertFalse(limit.admit("192.0.2.1", at: .seconds(2)))
    }

    func testSourceGroupsIPv6AddressesByPrefix() throws {
        func source(_ host: String) throws -> String {
            ConnectionRateLimit.source(of: .hostPort(host: .ipv6(try XCTUnwrap(IPv6Address(host))), port: 1))
        }
        XCTAssertEqual(try source("2001:db8:1:2::1"), try source("2001:db8:1:2:ffff::9"))
        XCTAssertNotEqual(try source("2001:db8:1:2::1"), try source("2001:db8:1:3::1"))
        XCTAssertEqual(try source("::ffff:192.0.2.1"), "192.0.2.1")
        XCTAssertEqual(ConnectionRateLimit.source(of: .hostPort(host: .ipv4(try XCTUnwrap(IPv4Address("192.0.2.1"))), port: 1)), "192.0.2.1")
    }
}
