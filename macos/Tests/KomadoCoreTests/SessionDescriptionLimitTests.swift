import XCTest
@testable import KomadoCore

final class SessionDescriptionLimitTests: XCTestCase {
    private func sdp(candidates: [(priority: UInt32, address: String)], padding: Int) -> String {
        let lines = candidates.map { "a=candidate:1 1 udp \($0.priority) \($0.address) 50000 typ host generation 0" }
        var sections: [String] = []
        for media in ["video", "audio", "application"] {
            sections.append("m=\(media) 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:\(media)\r\n" + lines.joined(separator: "\r\n"))
        }
        return "v=0\r\na=x:" + String(repeating: "a", count: padding) + "\r\n" + sections.joined(separator: "\r\n") + "\r\n"
    }

    func testKeepsDescriptionsWithinTheLimit() {
        let small = sdp(candidates: [(100, "192.0.2.1")], padding: 10)
        XCTAssertEqual(SessionDescriptionLimit.fit(small), small)
    }

    func testRemovesLowestPriorityCandidatesFromEverySection() throws {
        let candidates: [(UInt32, String)] = (0..<40).map { (UInt32(1_000 + $0), "2001:db8::\($0)") } + [(2_000_000_000, "192.0.2.10")]
        let large = sdp(candidates: candidates, padding: 5_000)
        XCTAssertGreaterThan(large.utf8.count, SessionDescriptionLimit.maximumBytes)
        let fitted = try XCTUnwrap(SessionDescriptionLimit.fit(large))
        XCTAssertLessThanOrEqual(fitted.utf8.count, SessionDescriptionLimit.maximumBytes)
        XCTAssertEqual(fitted.components(separatedBy: "192.0.2.10").count - 1, 3)
        XCTAssertFalse(fitted.contains("2001:db8::0 "))
        XCTAssertTrue(fitted.contains("2001:db8::39 "))
        let remaining = fitted.components(separatedBy: "\r\n").filter { $0.hasPrefix("a=candidate:") }
        XCTAssertEqual(remaining.count % 3, 0)
    }

    func testFailsWhenOnlyOneCandidateCannotFit() {
        let large = sdp(candidates: [(1, "192.0.2.1"), (2, "192.0.2.2")], padding: 13_000)
        XCTAssertNil(SessionDescriptionLimit.fit(large))
    }
}
