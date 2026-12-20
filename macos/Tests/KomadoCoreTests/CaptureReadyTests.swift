import Foundation
import XCTest
@testable import KomadoCore

final class CaptureReadyTests: XCTestCase {
    private func fixture(_ name: String) throws -> [String: [String]] {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/\(name).json"))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: [String]])
    }

    func testKeyboardFields() throws {
        let messages = KeyboardField.allCases.map { String(decoding: $0.message, as: UTF8.self) }
        XCTAssertEqual(messages, try fixture("keyboard-field")["valid"])
    }

    func testKeyboardFocusIncludesTheActionSequence() throws {
        let replies = [KeyboardFocus(sequence: 1, field: .text), KeyboardFocus(sequence: 7, field: .password),
                       KeyboardFocus(sequence: ControlInput.maximumSequence, field: nil)]
        XCTAssertEqual(try replies.map { String(decoding: try $0.encode(), as: UTF8.self) }, try fixture("keyboard-focus")["valid"])
        for invalid in [0, ControlInput.maximumSequence + 1] {
            XCTAssertThrowsError(try KeyboardFocus(sequence: invalid, field: nil).encode())
        }
    }

    func testOnlyDragMovesAreAcknowledged() throws {
        func reply(_ sequence: UInt64, _ action: PointerInput.Action) -> String? {
            let input = PointerInput(sequence: sequence, captureRevision: 1, x: 0, y: 0, action: action)
            return input.dragAcknowledgement.map { String(decoding: $0, as: UTF8.self) }
        }
        let replies = [2, ControlInput.maximumSequence].compactMap { reply($0, .drag(.move)) }
        XCTAssertEqual(replies, try fixture("pointer-drag-ack")["valid"])
        XCTAssertNil(reply(1, .drag(.begin)))
        XCTAssertNil(reply(3, .drag(.end)))
        XCTAssertNil(reply(4, .move))
    }

    func testPointerLayouts() throws {
        let fixture = try fixture("pointer-layout")
        let layouts = [PointerLayout(revision: 2, width: 1820, height: 1120),
                       PointerLayout(revision: ControlInput.maximumSequence, width: 65_535, height: 1)]
        XCTAssertEqual(try layouts.map { String(decoding: try $0.encode(), as: UTF8.self) }, fixture["valid"])
        for layout in [PointerLayout(revision: 0, width: 1, height: 1),
                       PointerLayout(revision: .max, width: 1, height: 1),
                       PointerLayout(revision: 2, width: 0, height: 1),
                       PointerLayout(revision: 2, width: 1, height: 65_536)] {
            XCTAssertThrowsError(try layout.encode())
        }
    }

    func testSharedMessages() throws {
        let fixture = try fixture("capture-ready")
        for value in try XCTUnwrap(fixture["valid"]) {
            let message = try CaptureReady.decode(Data(value.utf8))
            XCTAssertEqual(try CaptureReady.decode(message.encode()), message)
        }
        for value in try XCTUnwrap(fixture["invalid"]) { XCTAssertThrowsError(try CaptureReady.decode(Data(value.utf8))) }
        XCTAssertThrowsError(try CaptureReady(revision: 0).encode())
    }
}
