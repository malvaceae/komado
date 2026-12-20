import Foundation
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class ControlInputGateTests: XCTestCase {
    func testOnlyLeftClickAndFieldNavigationRequestKeyboardFocus() {
        func key(_ key: KeyboardKey.Key, _ modifiers: UInt8) -> Bool {
            ControlInput.key(KeyboardKey(sequence: 1, captureRevision: 1, key: key, modifiers: modifiers)).requestsKeyboardFocus
        }
        func pointer(_ action: PointerInput.Action) -> Bool {
            ControlInput.pointer(PointerInput(sequence: 1, captureRevision: 1, x: 1, y: 1, action: action)).requestsKeyboardFocus
        }
        XCTAssertTrue(key(.tab, 0))
        XCTAssertTrue(key(.tab, 8))
        XCTAssertFalse(key(.tab, 4))
        XCTAssertFalse(key(.tab, 9))
        XCTAssertFalse(key(.enter, 0))
        XCTAssertTrue(pointer(.click(.left)))
        XCTAssertFalse(pointer(.click(.right)))
        XCTAssertFalse(pointer(.move))
        XCTAssertFalse(pointer(.drag(.begin)))
    }

    func testOnlyAcceptsCurrentCaptureAndIncreasingSequence() throws {
        let gate = ControlInputGate()
        func message(_ type: String, _ sequence: UInt64, _ fields: [String], revision: UInt64 = 4) throws -> Data {
            try JSONSerialization.data(withJSONObject: ["1", type, String(sequence), String(revision)] + fields)
        }
        let click = try message("pointer.click", 1, ["500000", "500000", "left"])
        XCTAssertNil(gate.accept(click, binary: false))
        XCTAssertTrue(gate.enable(revision: 4))
        XCTAssertFalse(gate.enable(revision: 5))
        XCTAssertNil(gate.accept(click, binary: true))
        XCTAssertNil(gate.accept(try message("pointer.click", 1, ["0", "0", "left"], revision: 3), binary: false))
        XCTAssertEqual(gate.accept(click, binary: false),
                       .pointer(PointerInput(sequence: 1, captureRevision: 4, x: 500_000, y: 500_000, action: .click(.left))))
        XCTAssertNil(gate.accept(click, binary: false))
        XCTAssertEqual(gate.accept(try message("keyboard.text", 2, ["日本語", "last", "0", "0"]), binary: false),
                       .text(KeyboardText(sequence: 2, captureRevision: 4, text: "日本語")))
        XCTAssertNil(gate.accept(click, binary: false))
        XCTAssertEqual(gate.accept(try message("pointer.click", 3, ["1", "2", "right"]), binary: false),
                       .pointer(PointerInput(sequence: 3, captureRevision: 4, x: 1, y: 2, action: .click(.right))))
        let key = try message("keyboard.key", 4, ["escape", "1"])
        XCTAssertEqual(gate.accept(key, binary: false), .key(KeyboardKey(sequence: 4, captureRevision: 4, key: .escape, modifiers: 1)))
        XCTAssertNil(gate.accept(key, binary: false))
        XCTAssertEqual(gate.accept(try message("pointer.scroll", 5, ["1", "2", "-4", "8"]), binary: false),
                       .pointer(PointerInput(sequence: 5, captureRevision: 4, x: 1, y: 2, action: .scroll(horizontal: -4, vertical: 8))))
        XCTAssertNil(gate.accept(key, binary: false))
        XCTAssertEqual(gate.accept(try message("pointer.drag", 6, ["1", "2", "begin"]), binary: false),
                       .pointer(PointerInput(sequence: 6, captureRevision: 4, x: 1, y: 2, action: .drag(.begin))))
        XCTAssertEqual(gate.accept(try message("pointer.move", 7, ["1", "2"]), binary: false),
                       .pointer(PointerInput(sequence: 7, captureRevision: 4, x: 1, y: 2, action: .move)))
        XCTAssertNil(gate.accept(try message("clipboard.get", 8, [], revision: 3), binary: false))
        let clipboard = try message("clipboard.get", 8, [])
        XCTAssertEqual(gate.accept(clipboard, binary: false), .clipboard(ClipboardRequest(sequence: 8, captureRevision: 4, operation: .get)))
        XCTAssertNil(gate.accept(clipboard, binary: false))
        XCTAssertNil(gate.accept(try message("keyboard.preview", 9, [], revision: 3), binary: false))
        let preview = try message("keyboard.preview", 9, ["9", "0"])
        let input = try XCTUnwrap(gate.accept(preview, binary: false))
        XCTAssertEqual(input, .preview(KeyboardPreview(sequence: 9, captureRevision: 4, composition: 9)))
        XCTAssertFalse(input.requestsKeyboardFocus)
        XCTAssertNil(gate.accept(preview, binary: false))
        gate.close()
        XCTAssertNil(gate.accept(try message("pointer.click", 10, ["1", "2", "left"]), binary: false))
        XCTAssertFalse(gate.enable(revision: 4))
    }

    func testPointerLayoutKeepsKeyboardRevisionAndRejectsStaleCoordinates() throws {
        let gate = ControlInputGate()
        XCTAssertFalse(gate.advancePointer(to: 2))
        XCTAssertTrue(gate.enable(revision: 1))
        XCTAssertTrue(gate.advancePointer(to: 2))
        XCTAssertFalse(gate.advancePointer(to: 2))
        XCTAssertFalse(gate.advancePointer(to: 1))
        XCTAssertFalse(gate.advancePointer(to: .max))
        let size = CGSize(width: 620, height: 480)
        let bounds = CGRect(origin: .zero, size: size)
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: size, contentRect: bounds))
        let surface = try XCTUnwrap(CaptureGeometry(revision: 2, bounds: bounds))
        let stale = Data(#"["1","pointer.click","1","1","100000","100000","left"]"#.utf8)
        let old = try XCTUnwrap(gate.accept(stale, binary: false)?.pointer)
        XCTAssertNil(old.point(in: surface, mapping: mapping))
        XCTAssertNil(gate.accept(stale, binary: false))
        XCTAssertNil(gate.accept(Data(#"["1","keyboard.key","2","2","escape","0"]"#.utf8), binary: false))
        XCTAssertNotNil(gate.accept(Data(#"["1","keyboard.key","2","1","escape","0"]"#.utf8), binary: false))
        XCTAssertNil(gate.accept(Data(#"["1","pointer.move","3","3","0","0"]"#.utf8), binary: false))
        let move = Data(#"["1","pointer.move","3","2","100000","100000"]"#.utf8)
        let current = try XCTUnwrap(gate.accept(move, binary: false)?.pointer)
        XCTAssertNotNil(current.point(in: surface, mapping: mapping))
        gate.close()
        XCTAssertFalse(gate.advancePointer(to: 3))
    }

    func testInvalidMessagesDoNotConsumeSequence() throws {
        let gate = ControlInputGate()
        XCTAssertTrue(gate.enable(revision: 1))
        for raw in [#"["1","pointer.click","1","1","0","0","right","2"]"#,
                    #"["1","pointer.scroll","1","1","0","0","121","0"]"#,
                    #"["1","pointer.scroll","1","1","0","0","0","0"]"#,
                    #"["1","keyboard.key","1","1","tab","16"]"#,
                    #"["1","keyboard.text.result","1","1"]"#] {
            XCTAssertNil(gate.accept(Data(raw.utf8), binary: false))
        }
        XCTAssertNotNil(gate.accept(Data(#"["1","pointer.move","1","1","0","0"]"#.utf8), binary: false))
    }
}
