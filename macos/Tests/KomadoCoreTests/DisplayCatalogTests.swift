import AppKit
import CoreGraphics
import XCTest
@testable import KomadoCore

final class DisplayCatalogTests: XCTestCase {
    @MainActor
    func testActiveDisplayUsesSystemName() throws {
        _ = NSApplication.shared
        let displays = try DisplayCatalog.active()
        if CGDisplayIsActive(CGMainDisplayID()) == 0 {
            XCTAssertFalse(displays.contains { $0.id == CGMainDisplayID() })
            return
        }
        let screen = try XCTUnwrap(NSScreen.screens.first { screen in
            (screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?.uint32Value == CGMainDisplayID()
        })
        let display = try XCTUnwrap(displays.first { $0.id == CGMainDisplayID() })
        XCTAssertEqual(display.name, catalogLabel(screen.localizedName, fallback: "ディスプレイ"))
    }
}
