import CoreGraphics
import XCTest
@testable import KomadoCore

final class CaptureFrameMappingTests: XCTestCase {
    func testLetterboxingMapsContentAndRejectsMargins() throws {
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 640, height: 640),
                                                        contentRect: CGRect(x: 0, y: 120, width: 640, height: 400)))
        XCTAssertNil(mapping.normalizedContentPoint(x: 0.5, y: 0.1))
        XCTAssertNil(mapping.normalizedContentPoint(x: 0.5, y: 0.9))
        XCTAssertEqual(mapping.normalizedContentPoint(x: 0.5, y: 0.5), CGPoint(x: 0.5, y: 0.5))
        XCTAssertEqual(mapping.normalizedContentPoint(x: 0, y: 0.1875), CGPoint(x: 0, y: 0))
        XCTAssertEqual(mapping.normalizedContentPoint(x: 1, y: 0.8125), CGPoint(x: 1, y: 1))
        XCTAssertNil(mapping.normalizedContentPoint(x: .nan, y: 0.5))
    }

    func testRejectsInvalidContentRectangles() {
        for rect in [CGRect(x: -1, y: 0, width: 10, height: 10), CGRect(x: 0, y: 0, width: 0, height: 10),
                     CGRect(x: 0, y: 0, width: 101, height: 10), CGRect(x: 0, y: 0, width: CGFloat.infinity, height: 10)] {
            XCTAssertNil(CaptureFrameMapping(frameSize: CGSize(width: 100, height: 100), contentRect: rect))
        }
    }

    func testScaledWindowCaptureMapsToItsOriginalSize() throws {
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 1520, height: 960),
                                                        contentRect: CGRect(x: 0, y: 0, width: 1353, height: 960),
                                                        pixelsPerSourcePoint: 2 * 0.8775))
        let size = try XCTUnwrap(mapping.sourceSize)
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(origin: CGPoint(x: 60, y: 80), size: size)))
        let normalized = try XCTUnwrap(mapping.normalizedContentPoint(x: 0.706982, y: 0.526374))
        let point = try XCTUnwrap(geometry.point(x: normalized.x, y: normalized.y, captureRevision: 1))
        XCTAssertEqual(point.x, 672.3, accuracy: 0.2)
        XCTAssertEqual(point.y, 367.9, accuracy: 0.2)
        XCTAssertNil(mapping.normalizedContentPoint(x: 0.95, y: 0.5))
    }

    func testCaptureWithMenuMatchesExpandedBoundsWithinPixelRounding() throws {
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 1000, height: 750),
                                                        contentRect: CGRect(x: 0, y: 0, width: 738.21, height: 750),
                                                        pixelsPerSourcePoint: 2 * 0.73674))
        XCTAssertTrue(mapping.sourceSizeMatches(CGSize(width: 500, height: 509)))
        XCTAssertFalse(mapping.sourceSizeMatches(CGSize(width: 500, height: 375)))
        XCTAssertFalse(mapping.sourceSizeMatches(CGSize(width: 505, height: 509)))
    }
}
