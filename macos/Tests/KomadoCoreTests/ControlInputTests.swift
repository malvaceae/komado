import CoreGraphics
import Foundation
import XCTest
@testable import KomadoCore

final class ControlInputTests: XCTestCase {
    private func check(_ name: String, limit: Int, accepts: (ControlInput) -> Bool) throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/\(name).json"))
        let fixture = try JSONDecoder().decode([String: [String]].self, from: data)
        let valid = try XCTUnwrap(fixture["valid"]), invalid = try XCTUnwrap(fixture["invalid"])
        XCTAssertFalse(valid.isEmpty)
        XCTAssertFalse(invalid.isEmpty)
        for value in valid {
            let bytes = Data(value.utf8)
            let message = try XCTUnwrap(ControlInput.decode(bytes), name)
            XCTAssertTrue(accepts(message))
            let fields = try JSONDecoder().decode([String].self, from: bytes)
            XCTAssertEqual(String(message.sequence), fields[2])
            XCTAssertEqual(String(message.captureRevision), fields[3])
            if case let .preview(request) = message { XCTAssertEqual(try request.encode(), bytes) }
            let padded = bytes + Data(repeating: 32, count: limit - bytes.count)
            XCTAssertEqual(ControlInput.decode(padded), message)
            XCTAssertNil(ControlInput.decode(padded + Data([32])))
        }
        for value in invalid { XCTAssertNil(ControlInput.decode(Data(value.utf8)), name) }
    }

    func testPointerClicks() throws {
        try check("pointer-click", limit: 1024) {
            if case let .pointer(input) = $0, case .click = input.action { return true }
            return false
        }
    }

    func testPointerDrag() throws {
        try check("pointer-drag", limit: 1024) {
            if case let .pointer(input) = $0, case .drag = input.action { return true }
            return false
        }
    }

    func testPointerModifiers() throws {
        func decode(_ fields: [String]) throws -> PointerInput? {
            guard case let .pointer(input) = ControlInput.decode(try JSONSerialization.data(withJSONObject: fields)) else { return nil }
            return input
        }
        XCTAssertEqual(try decode(["1", "pointer.click", "1", "2", "3", "4", "left", "1", "9"]),
                       PointerInput(sequence: 1, captureRevision: 2, x: 3, y: 4, action: .click(.left), modifiers: 9))
        XCTAssertEqual(try decode(["1", "pointer.click", "1", "2", "3", "4", "left", "2", "15"]),
                       PointerInput(sequence: 1, captureRevision: 2, x: 3, y: 4, action: .click(.left, count: 2), modifiers: 15))
        XCTAssertEqual(try decode(["1", "pointer.drag", "1", "2", "3", "4", "move", "2"]),
                       PointerInput(sequence: 1, captureRevision: 2, x: 3, y: 4, action: .drag(.move), modifiers: 2))
        XCTAssertEqual(try decode(["1", "pointer.click", "1", "2", "3", "4", "middle"])?.modifiers, 0)
    }

    func testPointerMove() throws {
        try check("pointer-move", limit: 1024) {
            if case let .pointer(input) = $0, case .move = input.action { return true }
            return false
        }
    }

    func testPointerScroll() throws {
        try check("pointer-scroll", limit: 1024) {
            if case let .pointer(input) = $0, case .scroll = input.action { return true }
            return false
        }
    }

    func testKeyboardText() throws {
        try check("keyboard-text", limit: 2048) {
            if case .text = $0 { return true }
            return false
        }
        func text(_ count: Int) throws -> ControlInput? {
            ControlInput.decode(try JSONSerialization.data(withJSONObject:
                ["1", "keyboard.text", "1", "1", String(repeating: "あ", count: count), "last", "0", "0"]))
        }
        XCTAssertNotNil(try text(170))
        XCTAssertNil(try text(171))
    }

    func testPreviewReferencesTheFirstRequestWithoutSendingText() throws {
        try check("keyboard-preview", limit: 256) {
            if case .preview = $0 { return true }
            return false
        }
        XCTAssertThrowsError(try KeyboardPreview(sequence: 0, captureRevision: 2, composition: 1).encode())
    }

    func testKeyboardKeys() throws {
        try check("keyboard-key", limit: 1024) {
            if case .key = $0 { return true }
            return false
        }
        for key in KeyboardKey.Key.allCases {
            let bytes = try JSONSerialization.data(withJSONObject: ["1", "keyboard.key", "1", "2", key.rawValue, "15"])
            XCTAssertEqual(ControlInput.decode(bytes), .key(KeyboardKey(sequence: 1, captureRevision: 2, key: key, modifiers: 15)))
        }
    }

    func testPointerRequiresMatchingRevisionAndVisibleContent() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 4, bounds: CGRect(x: -100, y: 20, width: 200, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 640, height: 640),
                                                        contentRect: CGRect(x: 0, y: 120, width: 640, height: 400)))
        for action in [PointerInput.Action.click(.left), .drag(.begin), .move, .scroll(horizontal: 4, vertical: -2)] {
            func point(_ revision: UInt64, _ y: UInt32) -> CGPoint? {
                PointerInput(sequence: 1, captureRevision: revision, x: 500_000, y: y, action: action)
                    .point(in: geometry, mapping: mapping)
            }
            XCTAssertNil(point(3, 500_000))
            XCTAssertNil(point(4, 100_000))
            XCTAssertEqual(point(4, 500_000), CGPoint(x: 0, y: 70))
        }
    }
}
