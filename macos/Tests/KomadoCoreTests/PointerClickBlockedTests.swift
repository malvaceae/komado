import Foundation
import XCTest
import KomadoCore

final class PointerClickBlockedTests: XCTestCase {
    func testMatchesSharedMessage() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/pointer-click-blocked.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
        XCTAssertEqual(fixture["valid"], [String(decoding: PointerClickBlocked.message, as: UTF8.self)])
    }
}
