import Foundation
import XCTest
@testable import KomadoCore

final class KeyboardTextTests: XCTestCase {
    func testSharedPostingResults() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/keyboard-text-result.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
        for value in try XCTUnwrap(fixture["valid"]) {
            let message = try KeyboardTextResult.decode(Data(value.utf8))
            XCTAssertEqual(try KeyboardTextResult.decode(message.encode()), message)
        }
        for value in try XCTUnwrap(fixture["invalid"]) { XCTAssertThrowsError(try KeyboardTextResult.decode(Data(value.utf8))) }
        XCTAssertThrowsError(try KeyboardTextResult(sequence: 0, status: .posted).encode())
        XCTAssertThrowsError(try KeyboardTextResult.decode(Data(repeating: 0, count: 257)))
    }
}
