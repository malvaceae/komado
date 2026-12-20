import CoreMedia
import XCTest
@testable import KomadoHost

final class CaptureResolutionTests: XCTestCase {
    func testNegotiatedCodecOnlyLimitsResolutionAboveH264Level31() {
        let standard = CaptureLimits()
        XCTAssertTrue(standard.exceedsH264Level31)
        XCTAssertEqual(standard.frameRate.minimumInterval.seconds, 1.0 / 30, accuracy: 1e-9)
        for codec in ["AV1", "VP9", "VP8"] {
            XCTAssertEqual(standard.negotiated(codec: codec).maximumMacroblocks, 8160)
        }
        XCTAssertEqual(standard.negotiated(codec: "H264").maximumMacroblocks, 3600)
        XCTAssertEqual(standard.negotiated(codec: nil).maximumMacroblocks, 3600)
        XCTAssertEqual(standard.maximumMacroblocks, 8160)
        let reduced = CaptureLimits(resolution: .reduced, frameRate: .reduced)
        XCTAssertFalse(reduced.exceedsH264Level31)
        for codec in ["AV1", "VP9", "VP8", "H264"] {
            XCTAssertEqual(reduced.negotiated(codec: codec).maximumMacroblocks, 1620)
            XCTAssertEqual(reduced.negotiated(codec: codec).frameRate.minimumInterval.seconds, 1.0 / 15, accuracy: 1e-9)
        }
    }

    @MainActor
    func testDimensionsPreserveAspectAndDoNotUpscale() throws {
        let wide = try DisplayCapture.dimensions(width: 3840, height: 2160)
        XCTAssertEqual(wide.width, 1920)
        XCTAssertEqual(wide.height, 1080)
        let tall = try DisplayCapture.dimensions(width: 800, height: 1000)
        XCTAssertEqual(tall.width, 800)
        XCTAssertEqual(tall.height, 1000)
        let portrait = try DisplayCapture.dimensions(width: 2160, height: 3840)
        XCTAssertEqual(portrait.width, 1080)
        XCTAssertEqual(portrait.height, 1920)
        let small = try DisplayCapture.dimensions(width: 640, height: 480)
        XCTAssertEqual(small.width, 640)
        XCTAssertEqual(small.height, 480)
        let retina = try DisplayCapture.dimensions(width: 640, height: 360, scale: 2)
        XCTAssertEqual(retina.width, 1280)
        XCTAssertEqual(retina.height, 720)
        let lowerLimit = CaptureResolution.reduced.maximumMacroblocks
        let reduced = try DisplayCapture.dimensions(width: 3840, height: 2160, maximumMacroblocks: lowerLimit)
        XCTAssertEqual(reduced.width, 856)
        XCTAssertEqual(reduced.height, 480)
        let reducedPortrait = try DisplayCapture.dimensions(width: 800, height: 1000, maximumMacroblocks: lowerLimit)
        XCTAssertEqual(reducedPortrait.width, 576)
        XCTAssertEqual(reducedPortrait.height, 720)
        let reducedTall = try DisplayCapture.dimensions(width: 2160, height: 3840, maximumMacroblocks: lowerLimit)
        XCTAssertEqual(reducedTall.width, 480)
        XCTAssertEqual(reducedTall.height, 856)
        let reducedSmall = try DisplayCapture.dimensions(width: 300, height: 200, maximumMacroblocks: lowerLimit)
        XCTAssertEqual(reducedSmall.width, 300)
        XCTAssertEqual(reducedSmall.height, 200)
        XCTAssertThrowsError(try DisplayCapture.dimensions(width: 0, height: 480))
    }

    @MainActor
    func testDimensionsRespectMacroblockLimitsForDifferentAspectRatios() throws {
        for (limit, maxSide) in [(8160, 255), (3600, 169)] {
            for (width, height) in [(1280, 800), (4096, 4096), (4096, 1024), (1024, 4096), (1024, 768)] {
                let result = try DisplayCapture.dimensions(width: width, height: height, maximumMacroblocks: limit)
                let blocksWide = (result.width + 15) / 16, blocksHigh = (result.height + 15) / 16
                XCTAssertLessThanOrEqual(blocksWide * blocksHigh, limit)
                XCTAssertLessThanOrEqual(max(blocksWide, blocksHigh), maxSide)
                XCTAssertLessThanOrEqual(result.width, width)
                XCTAssertLessThanOrEqual(result.height, height)
                XCTAssertEqual(result.width % 2, 0)
                XCTAssertEqual(result.height % 2, 0)
                XCTAssertEqual(Double(result.width) / Double(result.height), Double(width) / Double(height), accuracy: 0.01)
            }
        }
        let fourThree = try DisplayCapture.dimensions(width: 1024, height: 768)
        XCTAssertEqual(fourThree.width, 1024)
        XCTAssertEqual(fourThree.height, 768)
        let macDisplay = try DisplayCapture.dimensions(width: 1280, height: 800, maximumMacroblocks: CaptureResolution.h264Level31Macroblocks)
        XCTAssertGreaterThan(macDisplay.width, 1152)
        XCTAssertGreaterThan(macDisplay.height, 720)
        let lowerLimit = CaptureResolution.reduced.maximumMacroblocks
        let reduced = try DisplayCapture.dimensions(width: 1280, height: 800, maximumMacroblocks: lowerLimit)
        XCTAssertLessThanOrEqual(((reduced.width + 15) / 16) * ((reduced.height + 15) / 16), 1620)
        XCTAssertGreaterThan(reduced.width, 768)
        XCTAssertGreaterThan(reduced.height, 480)
        let narrow = try DisplayCapture.dimensions(width: 2560, height: 32, maximumMacroblocks: lowerLimit)
        XCTAssertEqual(narrow.width, 2560)
        XCTAssertEqual(narrow.height, 32)
    }
}
