import XCTest
@testable import Komado

final class SessionLayoutTests: XCTestCase {
    func testFlatDisplayUsesEntireAvailableArea() {
        for size in [CGSize(width: 340, height: 600), CGSize(width: 960, height: 670)] {
            let bounds = CGRect(origin: .zero, size: size)
            let layout = SessionLayout(size: size, fold: nil)
            XCTAssertEqual(layout.display, bounds)
            XCTAssertNil(layout.controls)
            XCTAssertEqual(SessionLayout(size: size, fold: bounds.offsetBy(dx: size.width + 1, dy: 0)), layout)
        }
    }

    func testFoldSeparatesVideoAndControlsUsingTheActualMargins() {
        let size = CGSize(width: 690, height: 800)
        let horizontal = CGRect(x: -30, y: 340, width: 760, height: 38)
        let upright = SessionLayout(size: size, fold: horizontal)
        XCTAssertEqual(upright.display, CGRect(x: 0, y: 0, width: 690, height: 340))
        XCTAssertEqual(upright.controls, CGRect(x: 0, y: 378, width: 690, height: 422))

        let vertical = CGRect(x: 362, y: -50, width: 36, height: 900)
        let sideways = SessionLayout(size: size, fold: vertical)
        XCTAssertEqual(sideways.display, CGRect(x: 0, y: 0, width: 362, height: 800))
        XCTAssertEqual(sideways.controls, CGRect(x: 398, y: 0, width: 292, height: 800))
    }

    func testKeyboardOrSplitViewLeavesVideoAndControlsTogetherAwayFromFold() {
        let size = CGSize(width: 600, height: 430)
        let keyboard = SessionLayout(size: size, fold: CGRect(x: 0, y: 360, width: 600, height: 40))
        XCTAssertEqual(keyboard.display, CGRect(x: 0, y: 0, width: 600, height: 360))
        XCTAssertNil(keyboard.controls)
        let narrow = SessionLayout(size: size, fold: CGRect(x: -10, y: 0, width: 40, height: 430))
        XCTAssertEqual(narrow.display, CGRect(x: 30, y: 0, width: 570, height: 430))
        XCTAssertNil(narrow.controls)
    }

    @MainActor func testSessionFollowsMacSelection() throws {
        let model = AppModel()
        var host = HostRecord(id: UUID(), name: "テスト用Mac", endpoint: HostEndpoint(address: "127.0.0.1", port: 1),
                              deviceID: UUID(), fingerprint: String(repeating: "0", count: 64), keyAlias: UUID().uuidString,
                              lastConnectedAt: nil, lastConnectedEndpoint: nil, pending: false)
        model.selected = host
        let first = try XCTUnwrap(model.session)
        first.activeTarget = .desktop
        host.lastConnectedAt = Date()
        model.selected = host
        XCTAssertTrue(model.session === first)
        XCTAssertEqual(first.activeTarget, .desktop)
        host.id = UUID()
        model.selected = host
        let second = try XCTUnwrap(model.session)
        XCTAssertFalse(second === first)
        XCTAssertNil(first.activeTarget)
        second.activeTarget = .desktop
        model.selected = nil
        XCTAssertNil(second.activeTarget)
        XCTAssertNil(model.session)
    }
}
