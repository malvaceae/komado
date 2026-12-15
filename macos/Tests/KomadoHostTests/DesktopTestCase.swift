import CoreGraphics
import XCTest

class DesktopTestCase: XCTestCase {
    override func setUpWithError() throws {
        try super.setUpWithError()
        try XCTSkipUnless(ProcessInfo.processInfo.environment["KOMADO_GUI_TESTS"] == "1", "Requires an interactive desktop")
    }
}

struct DesktopInput {
    private static let anyInput = CGEventType(rawValue: UInt32.max)!
    private static var count: UInt32 { CGEventSource.counterForEventType(.hidSystemState, eventType: anyInput) }
    private var lastInput = Self.count

    init() throws {
        try XCTSkipUnless(CGEventSource.secondsSinceLastEventType(.hidSystemState, eventType: Self.anyInput) >= 20,
                          "The user is interacting with the desktop")
    }

    var isIdle: Bool { Self.count == lastInput }

    func check() throws {
        try XCTSkipUnless(isIdle, "The user resumed interaction")
    }

    mutating func didClick() {
        lastInput = Self.count
    }
}
