import Foundation
import XCTest
@testable import KomadoCore

final class KeyboardTextTests: XCTestCase {
    func testSharedMessagesAndLimits() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/keyboard-text.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
        let valid = try XCTUnwrap(fixture["valid"]), invalid = try XCTUnwrap(fixture["invalid"])
        XCTAssertFalse(valid.isEmpty)
        XCTAssertFalse(invalid.isEmpty)
        for value in valid {
            let message = try KeyboardText.decode(Data(value.utf8))
            XCTAssertEqual(try KeyboardText.decode(message.encode()), message)
        }
        for value in invalid { XCTAssertThrowsError(try KeyboardText.decode(Data(value.utf8))) }
        XCTAssertNoThrow(try KeyboardText(sequence: 1, captureRevision: 1, text: String(repeating: "あ", count: 170)).encode())
        XCTAssertThrowsError(try KeyboardText(sequence: 1, captureRevision: 1, text: String(repeating: "あ", count: 171)).encode())
        XCTAssertThrowsError(try KeyboardText.decode(Data(repeating: 0, count: 2049)))
    }

    func testPreviewContainsOnlySequenceAndCaptureRevision() throws {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/keyboard-preview.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
        for value in try XCTUnwrap(fixture["valid"]) {
            let message = try KeyboardPreview.decode(Data(value.utf8))
            XCTAssertEqual(try message.encode(), Data(value.utf8))
        }
        for value in try XCTUnwrap(fixture["invalid"]) { XCTAssertThrowsError(try KeyboardPreview.decode(Data(value.utf8))) }
        XCTAssertThrowsError(try KeyboardPreview(sequence: 0, captureRevision: 2).encode())
        XCTAssertThrowsError(try KeyboardPreview.decode(Data(repeating: 0, count: 257)))
    }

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
