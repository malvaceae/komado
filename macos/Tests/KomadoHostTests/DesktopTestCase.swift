import ApplicationServices
import CoreGraphics
import KomadoCore
import XCTest

class DesktopTestCase: XCTestCase {
    override func setUpWithError() throws {
        try super.setUpWithError()
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_GUI_TESTS"] == "1", "Requires an interactive desktop")
        XCTAssertEqual(AXUIElementSetMessagingTimeout(AXUIElementCreateSystemWide(), windowAccessibilityTimeout), .success)
    }
}

struct DesktopInput {
    private static let anyInput = CGEventType(rawValue: UInt32.max)!
    private static func count(_ type: CGEventType) -> UInt32 {
        CGEventSource.counterForEventType(.hidSystemState, eventType: type)
    }

    private let start = Self.count(anyInput) &- Self.count(.null)
    private let downs = Self.count(.leftMouseDown)
    private let ups = Self.count(.leftMouseUp)
    private var clicks: UInt32 = 0

    init() throws {
        try XCTSkipUnless(CGEventSource.secondsSinceLastEventType(.hidSystemState, eventType: Self.anyInput) >= 20,
                          "The user is interacting with the desktop")
    }

    var isIdle: Bool {
        let down = Self.count(.leftMouseDown) &- downs
        let up = Self.count(.leftMouseUp) &- ups
        return down <= clicks && up <= clicks && Self.count(Self.anyInput) &- Self.count(.null) &- start == down + up
    }

    func check() throws {
        try XCTSkipUnless(isIdle, "The user resumed interaction")
    }

    mutating func didClick() {
        // postの後に非同期で届く押下と解放だけを許容する。
        clicks += 1
    }
}
