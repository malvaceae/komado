import Foundation
import XCTest
@testable import KomadoCore

final class ClipboardMessageTests: XCTestCase {
    func testSharedRequestsAndResponses() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/clipboard-messages.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String: [String]]])
        for raw in try XCTUnwrap(fixture["requests"]?["valid"]) {
            guard case .clipboard = ControlInput.decode(Data(raw.utf8)) else { return XCTFail("Expected clipboard request") }
        }
        for raw in try XCTUnwrap(fixture["requests"]?["invalid"]) { XCTAssertNil(ControlInput.decode(Data(raw.utf8))) }
        for raw in try XCTUnwrap(fixture["responses"]?["valid"]) {
            let value = try ClipboardResponse.decode(Data(raw.utf8))
            XCTAssertEqual(try ClipboardResponse.decode(value.encode()), value)
        }
        for raw in try XCTUnwrap(fixture["responses"]?["invalid"]) { XCTAssertThrowsError(try ClipboardResponse.decode(Data(raw.utf8))) }
        func set(_ count: Int) throws -> ControlInput? {
            ControlInput.decode(try JSONSerialization.data(withJSONObject:
                ["1", "clipboard.set", "1", "1", String(repeating: "a", count: count)]))
        }
        XCTAssertNotNil(try set(16_384))
        XCTAssertNil(try set(16_385))
        XCTAssertNil(ControlInput.decode(Data(repeating: 32, count: 65_537)))
        XCTAssertThrowsError(try ClipboardResponse(sequence: 1, result: .text(String(repeating: "a", count: 16_385))).encode())
        XCTAssertThrowsError(try ClipboardResponse.decode(Data(repeating: 0, count: 65_537)))
    }
}
