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
