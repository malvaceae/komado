import ApplicationServices
import CoreGraphics
import KomadoCore
import XCTest
@testable import KomadoHost

final class WindowControlSafetyTests: XCTestCase {
    @MainActor func testFullscreenCaptureCanIncludeTheToolbarAboveTheWindow() throws {
        let display = CGDisplayBounds(CGMainDisplayID())
        let toolbarHeight = min(88, display.height / 4)
        let bounds = CGRect(x: display.minX, y: display.minY + toolbarHeight,
                            width: display.width, height: display.height - toolbarHeight)
        let target = ControlWindowSnapshot(id: 1, processID: Int32.max, bounds: bounds)
        let safety = WindowControlSafety(target: target)
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: display.size, contentRect: CGRect(origin: .zero, size: display.size),
                                                        pixelsPerSourcePoint: 1))
        XCTAssertEqual(safety.captureBounds(for: target, mapping: mapping, windows: [target]), display)
        let moved = ControlWindowSnapshot(id: 1, processID: target.processID, bounds: bounds.offsetBy(dx: 10, dy: 0))
        XCTAssertNil(safety.captureBounds(for: moved, mapping: mapping, windows: [moved]))
    }

    func testApplicationControlRequiresSelectedProcess() {
        let bounds = CGRect(x: 100, y: 100, width: 200, height: 200)
        let safety = ApplicationControlSafety(processID: 10)
        XCTAssertTrue(safety.permits(hitProcessID: 10))
        XCTAssertFalse(safety.permits(hitProcessID: 20))
        XCTAssertTrue(safety.permitsKeyboard(focusedProcessID: 10, focusedBounds: bounds, displayBounds: bounds))
        XCTAssertFalse(safety.permitsKeyboard(focusedProcessID: 20, focusedBounds: bounds, displayBounds: bounds))
        XCTAssertFalse(safety.permitsKeyboard(focusedProcessID: 10, focusedBounds: bounds.offsetBy(dx: 500, dy: 0), displayBounds: bounds))
    }

    func testApplicationOverlapRequiresAWindowOfTheSharedAppAtTheClick() {
        let target = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 100, y: 100, width: 120, height: 100))
        let cover = ControlWindowSnapshot(id: 2, processID: 20, bounds: CGRect(x: 180, y: 140, width: 100, height: 100))
        let overlap = CGPoint(x: 200, y: 160)
        let safety = ApplicationControlSafety(processID: target.processID)
        XCTAssertTrue(safety.isCovered(at: overlap, by: cover, windows: [cover, target]))
        XCTAssertFalse(safety.isCovered(at: CGPoint(x: 250, y: 160), by: cover, windows: [cover, target]))
        XCTAssertFalse(safety.isCovered(at: CGPoint(x: 150, y: 160), by: cover, windows: [cover, target]))
        XCTAssertFalse(safety.isCovered(at: overlap, by: target, windows: [cover, target]))
        XCTAssertFalse(safety.isCovered(at: overlap, by: cover, windows: [cover]))
    }

    func testTargetChangeIsDetectedWithoutConfusingOtherWindows() {
        let target = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 100, y: 100, width: 200, height: 200))
        let other = ControlWindowSnapshot(id: 2, processID: 20, bounds: target.bounds)
        let guardrail = WindowControlSafety(target: target)
        XCTAssertEqual(guardrail.currentTarget(in: [other, target]), target)
        XCTAssertNil(guardrail.currentTarget(in: []))
        let moved = ControlWindowSnapshot(id: 1, processID: 10, bounds: target.bounds.offsetBy(dx: 1, dy: 0))
        let resized = ControlWindowSnapshot(id: 1, processID: 10, bounds: target.bounds.insetBy(dx: 0, dy: 1))
        XCTAssertEqual(guardrail.currentTarget(in: [moved]), moved)
        XCTAssertEqual(guardrail.currentTarget(in: [resized]), resized)
        XCTAssertNil(guardrail.currentTarget(in: [.init(id: 1, processID: 11, bounds: target.bounds)]))
        XCTAssertNil(guardrail.currentTarget(in: [target, target]))
    }

    func testPointerRequiresUnchangedVisibleTopmostTarget() {
        let target = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 100, y: 100, width: 200, height: 200))
        let other = ControlWindowSnapshot(id: 2, processID: 20, bounds: CGRect(x: 150, y: 150, width: 50, height: 50))
        let guardrail = WindowControlSafety(target: target)
        XCTAssertTrue(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: target, windows: [other, target]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 160, y: 160), hit: other, windows: [other, target]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 301, y: 120), hit: target, windows: [target]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: target, windows: []))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: target, windows: [.init(id: 1, processID: 11, bounds: target.bounds)]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: target, windows: [.init(id: 1, processID: 10, bounds: target.bounds.offsetBy(dx: 1, dy: 0))]))
        let moved = ControlWindowSnapshot(id: 1, processID: 10, bounds: target.bounds.offsetBy(dx: 10, dy: 20))
        XCTAssertTrue(guardrail.permits(point: CGPoint(x: 130, y: 140), hit: moved, windows: [moved]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: CGFloat.nan, y: 120), hit: target, windows: [target]))
        let twin = ControlWindowSnapshot(id: 3, processID: 10, bounds: target.bounds)
        XCTAssertTrue(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: target, windows: [target, twin]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: twin, windows: [twin, target]))
        XCTAssertFalse(guardrail.permits(point: CGPoint(x: 120, y: 120), hit: nil, windows: [target]))
    }

    func testKeyboardRequiresUnambiguousFocusedWindow() {
        let target = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 100, y: 100, width: 200, height: 200))
        let guardrail = WindowControlSafety(target: target)
        XCTAssertTrue(guardrail.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds, windows: [target]))
        XCTAssertFalse(guardrail.matchesFocusedWindow(focusedProcessID: 11, focusedBounds: target.bounds, windows: [target]))
        XCTAssertFalse(guardrail.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds.offsetBy(dx: 1, dy: 0), windows: [target]))
        XCTAssertFalse(guardrail.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds, windows: []))
        let moved = ControlWindowSnapshot(id: 1, processID: 10, bounds: target.bounds.offsetBy(dx: 10, dy: 20))
        XCTAssertTrue(guardrail.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: moved.bounds, windows: [moved]))
        let duplicate = ControlWindowSnapshot(id: 2, processID: 10, bounds: target.bounds)
        XCTAssertFalse(guardrail.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds, windows: [target, duplicate]))

        let element = AXUIElementCreateApplication(10)
        let identified = WindowControlSafety(target: target, accessibilityElement: element)
        XCTAssertTrue(identified.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds,
                                                      focusedElement: AXUIElementCreateApplication(10), windows: [target]))
        XCTAssertFalse(identified.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds,
                                                       focusedElement: AXUIElementCreateApplication(11), windows: [target]))
        XCTAssertTrue(identified.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds,
                                                      focusedElement: AXUIElementCreateApplication(10), windows: [target, duplicate]))
        XCTAssertFalse(identified.matchesFocusedWindow(focusedProcessID: 10, focusedBounds: target.bounds,
                                                       focusedElement: AXUIElementCreateApplication(11), windows: [target, duplicate]))
    }
}
