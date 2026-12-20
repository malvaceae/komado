import ApplicationServices
import CoreGraphics
import KomadoCore
import XCTest
@testable import KomadoHost

final class WindowControlSafetyTests: XCTestCase {
    @MainActor func testKeysWithoutAFocusedWindowRequireTheWholeDesktop() {
        XCTAssertTrue(ControlSurface.desktop.allowsKeyWithoutWindow(displayCount: 1))
        XCTAssertFalse(ControlSurface.desktop.allowsKeyWithoutWindow(displayCount: 0))
        XCTAssertFalse(ControlSurface.desktop.allowsKeyWithoutWindow(displayCount: 2))
        let application = ControlSurface.application(ApplicationControlSafety(processID: 10))
        XCTAssertFalse(application.allowsKeyWithoutWindow(displayCount: 1))
        let target = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 0, y: 0, width: 1600, height: 900))
        let window = ControlSurface.window(WindowControlSafety(target: target), target, [target])
        XCTAssertFalse(window.allowsKeyWithoutWindow(displayCount: 1))
    }

    @MainActor func testKeyboardFieldDistinguishesPasswordsFromOrdinaryAndUnknownFields() {
        let text = kAXTextFieldRole as String
        XCTAssertEqual(FocusedWindow.keyboardField(role: kAXTextAreaRole as String, subrole: nil), .text)
        XCTAssertEqual(FocusedWindow.keyboardField(role: text, subrole: nil), .text)
        XCTAssertEqual(FocusedWindow.keyboardField(role: text, subrole: kAXSearchFieldSubrole as String), .text)
        XCTAssertEqual(FocusedWindow.keyboardField(role: text, subrole: kAXSecureTextFieldSubrole as String), .password)
        XCTAssertNil(FocusedWindow.keyboardField(role: kAXTextAreaRole as String, subrole: "AXUnknown"))
        XCTAssertNil(FocusedWindow.keyboardField(role: kAXGroupRole as String, subrole: nil))
    }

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

    @MainActor func testCandidateBelowTheWindowExpandsOnlyItsOwnersCapture() throws {
        let parent = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 100, y: 100, width: 620, height: 360))
        let list = ControlWindowSnapshot(id: 2, processID: 10, bounds: CGRect(x: 80, y: 466, width: 180, height: 140))
        let area = parent.bounds.union(list.bounds)
        let panel = FocusedWindow.Panel(window: list, bounds: list.bounds, captureBounds: area)
        let safety = WindowControlSafety(target: parent)
        for scale in [CGFloat(1), nil] {
            let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: area.size, contentRect: CGRect(origin: .zero, size: area.size),
                                                           pixelsPerSourcePoint: scale))
            XCTAssertEqual(safety.captureBounds(for: parent, mapping: mapping, windows: [parent, list], attachedPanel: panel), area)
            XCTAssertNil(safety.captureBounds(for: parent, mapping: mapping, windows: [parent], attachedPanel: panel))
            let moved = ControlWindowSnapshot(id: parent.id, processID: parent.processID, bounds: parent.bounds.offsetBy(dx: 20, dy: 0))
            XCTAssertNil(safety.captureBounds(for: moved, mapping: mapping, windows: [moved, list], attachedPanel: panel))
        }
    }

    @MainActor func testDialogOutsideWindowUsesItsContentBoundsWithoutTheShadow() throws {
        let parent = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 15, y: 80, width: 550, height: 600))
        let dialog = CGRect(x: 590, y: 178, width: 260, height: 219)
        let visible = ControlWindowSnapshot(id: 2, processID: 10, bounds: dialog.insetBy(dx: -75, dy: -75))
        let area = parent.bounds.union(dialog)
        let panel = FocusedWindow.Panel(window: visible, bounds: dialog, captureBounds: area)
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: area.size, contentRect: CGRect(origin: .zero, size: area.size),
                                                        pixelsPerSourcePoint: 1))
        let safety = WindowControlSafety(target: parent)
        XCTAssertEqual(safety.captureBounds(for: parent, mapping: mapping, windows: [parent, visible], attachedPanel: panel), area)
        XCTAssertNil(safety.captureBounds(for: parent, mapping: mapping, windows: [parent], attachedPanel: panel))
    }

    func testApplicationFollowsTheChosenWindowAndMovesWhenTheDisplayEmpties() {
        let left = CaptureDisplay(id: 1, bounds: CGRect(x: -1200, y: 0, width: 1200, height: 800),
                                  pixels: CGSize(width: 2400, height: 1600), rotation: 0, mirrored: false)
        let right = CaptureDisplay(id: 2, bounds: CGRect(x: 0, y: 0, width: 1600, height: 900),
                                   pixels: CGSize(width: 1600, height: 900), rotation: 0, mirrored: false)
        let displays = [right, left]
        let safety = ApplicationControlSafety(processID: 10)
        let first = ControlWindowSnapshot(id: 1, processID: 10, bounds: CGRect(x: 80, y: 40, width: 640, height: 480))
        let chosen = ControlWindowSnapshot(id: 2, processID: 10, bounds: CGRect(x: -800, y: 40, width: 640, height: 480))
        let moved = ControlWindowSnapshot(id: 2, processID: 10, bounds: CGRect(x: 400, y: 40, width: 640, height: 480))
        let other = ControlWindowSnapshot(id: 3, processID: 20, bounds: chosen.bounds)
        XCTAssertEqual(safety.display(for: [first, chosen], among: displays, preferring: chosen), left)
        XCTAssertEqual(safety.display(for: [chosen, first], among: displays, preferring: chosen, keeping: right), right)
        XCTAssertEqual(safety.display(for: [other, moved], among: displays, preferring: chosen, keeping: left), right)
        XCTAssertNil(safety.display(for: [other], among: displays, preferring: chosen, keeping: left))
        let partlyVisible = ControlWindowSnapshot(id: 4, processID: 10, bounds: CGRect(x: 1500, y: 0, width: 640, height: 480))
        XCTAssertEqual(safety.display(for: [partlyVisible], among: displays, preferring: nil), right)
        XCTAssertNil(safety.display(for: [partlyVisible], among: [left], preferring: nil))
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
