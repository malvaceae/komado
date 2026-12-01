import AppKit
import ApplicationServices
import CoreGraphics
import XCTest
@testable import KomadoCore

final class ApplicationCatalogTests: XCTestCase {
    @MainActor
    func testDetailedIconFitsTheSignalingFrame() throws {
        let size = 96
        let bitmap = try XCTUnwrap(NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: size, pixelsHigh: size,
                                                     bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                                                     colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0))
        let bytes = try XCTUnwrap(bitmap.bitmapData)
        var value: UInt32 = 1
        for index in 0..<(size * size * 4) {
            value = value &* 1_664_525 &+ 1_013_904_223
            bytes[index] = index % 4 == 3 ? 255 : UInt8(truncatingIfNeeded: value >> 24)
        }
        let image = NSImage(size: NSSize(width: size, height: size))
        image.addRepresentation(bitmap)
        let data = catalogIcon(image)
        XCTAssertFalse(data.isEmpty)
        XCTAssertLessThanOrEqual(data.count, 8192)
        let result = try XCTUnwrap(NSBitmapImageRep(data: data))
        XCTAssertLessThan(result.pixelsWide, size)
    }

    @MainActor
    func testListsApplicationsAndReturnsSmallIcon() async throws {
        guard CGPreflightScreenCaptureAccess() else { throw XCTSkip("Screen capture permission is required") }
        let applications = try await ApplicationCatalog.all()
        XCTAssertEqual(Set(applications.map(\.info.id)).count, applications.count)
        XCTAssertTrue(applications.allSatisfy { NSRunningApplication(processIdentifier: Int32($0.info.id))?.activationPolicy != .prohibited })
        if AXIsProcessTrusted() {
            for application in applications where NSRunningApplication(processIdentifier: Int32(application.info.id))?.activationPolicy == .accessory {
                var value: CFTypeRef?
                let result = AXUIElementCopyAttributeValue(AXUIElementCreateApplication(Int32(application.info.id)), kAXWindowsAttribute as CFString, &value)
                if result == .success, let windows = value as? [AXUIElement] { XCTAssertFalse(windows.isEmpty) }
            }
        }
        guard let application = applications.first(where: {
            NSRunningApplication(processIdentifier: Int32($0.info.id))?.icon != nil
        }) else { throw XCTSkip("No available application icon") }
        let isCurrent = try await ApplicationCatalog.matches(application)
        XCTAssertTrue(isCurrent)
        let data = ApplicationCatalog.icon(processID: Int32(application.info.id), bundleIdentifier: application.bundleIdentifier)
        XCTAssertFalse(data.isEmpty)
        let bitmap = try XCTUnwrap(NSBitmapImageRep(data: data))
        XCTAssertTrue([32, 64, 96].contains(bitmap.pixelsWide))
        XCTAssertEqual(bitmap.pixelsHigh, bitmap.pixelsWide)
        XCTAssertLessThanOrEqual(data.count, 8192)
    }
}
