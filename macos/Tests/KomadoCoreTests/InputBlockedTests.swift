import Foundation
import XCTest
import KomadoCore

final class InputBlockedTests: XCTestCase {
    func testMatchesSharedMessages() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/input-blocked.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
        XCTAssertEqual(fixture["valid"], InputBlocked.allCases.map { String(decoding: $0.message, as: UTF8.self) })
    }
}
