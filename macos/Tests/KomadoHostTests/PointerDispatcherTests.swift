import AppKit
import CoreGraphics
import XCTest
@testable import KomadoCore
@testable import KomadoHost

extension PointerDispatcher {
    func dispatch(_ input: PointerInput, geometry: CaptureGeometry, mapping: CaptureFrameMapping) -> Bool {
        guard let event = resolve(input, geometry: geometry, mapping: mapping) else { return false }
        return send(event)
    }
}

final class PointerDispatcherTests: XCTestCase {
    @MainActor func testUsesTheAuthorizedPointAndRejectsStaleEventsAcrossActions() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: -50, y: 100, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: geometry.bounds.size,
                                                        contentRect: CGRect(origin: .zero, size: geometry.bounds.size)))
        var events: [CGEvent] = []
        var allowed = true
        let dispatcher = PointerDispatcher(trusted: { allowed }, post: { events.append($0) })
        func resolve(_ sequence: UInt64, _ action: PointerInput.Action) -> PointerDispatcher.Event? {
            let input = PointerInput(sequence: sequence, captureRevision: 1, x: 250_000, y: 500_000, action: action)
            return dispatcher.resolve(input, geometry: geometry, mapping: mapping)
        }
        let stale = try XCTUnwrap(resolve(1, .click(.left)))
        let begin = try XCTUnwrap(resolve(2, .drag(.begin)))
        let overlapping = try XCTUnwrap(resolve(3, .move))
        XCTAssertTrue(dispatcher.send(begin))
        XCTAssertFalse(dispatcher.send(stale))
        XCTAssertFalse(dispatcher.send(overlapping))
        XCTAssertNil(resolve(3, .click(.right)))
        XCTAssertNil(resolve(3, .scroll(horizontal: 1, vertical: 10)))
        dispatcher.cancel()
        XCTAssertNil(resolve(2, .move))
        let click = try XCTUnwrap(resolve(3, .click(.right)))
        allowed = false
        XCTAssertFalse(dispatcher.send(click))
        allowed = true
        XCTAssertTrue(dispatcher.send(click))
        XCTAssertEqual(events.map(\.type), [.leftMouseDown, .leftMouseUp, .rightMouseDown, .rightMouseUp])
        XCTAssertEqual(events.map(\.location), [begin.point, begin.point, click.point, click.point])
        XCTAssertTrue(events.allSatisfy { $0.flags.intersection([.maskCommand, .maskAlternate, .maskControl, .maskShift]).isEmpty })
    }

    @MainActor func testClicksAndDragsCarryTheHeldModifiers() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: geometry.bounds.size,
                                                        contentRect: CGRect(origin: .zero, size: geometry.bounds.size)))
        var events: [CGEvent] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { events.append($0) })
        let keys: CGEventFlags = [.maskCommand, .maskAlternate, .maskControl, .maskShift]
        func send(_ sequence: UInt64, _ action: PointerInput.Action, _ modifiers: UInt8) -> Bool {
            dispatcher.dispatch(PointerInput(sequence: sequence, captureRevision: 1, x: 500_000, y: 500_000,
                                             action: action, modifiers: modifiers), geometry: geometry, mapping: mapping)
        }
        XCTAssertTrue(send(1, .click(.left), 9))
        XCTAssertTrue(send(2, .drag(.begin), 2))
        XCTAssertTrue(send(3, .drag(.move), 2))
        XCTAssertTrue(send(4, .drag(.end), 4))
        XCTAssertTrue(send(5, .click(.right), 0))
        XCTAssertEqual(events.map(\.type), [.leftMouseDown, .leftMouseUp, .leftMouseDown, .leftMouseDragged, .leftMouseUp,
                                            .rightMouseDown, .rightMouseUp])
        XCTAssertEqual(events.map { $0.flags.intersection(keys) },
                       [[.maskCommand, .maskShift], [.maskCommand, .maskShift], .maskAlternate, .maskAlternate, .maskControl, [], []])
    }

    @MainActor
    func testDispatchesCompleteClickAndRejectsReplayOrUnsafeState() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 3, bounds: CGRect(x: 100, y: 200, width: 200, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 640, height: 640), contentRect: CGRect(x: 0, y: 120, width: 640, height: 400)))
        var permitted = false
        var events: [(CGEventType, CGPoint)] = []
        let dispatcher = PointerDispatcher(trusted: { permitted }, post: { events.append(($0.type, $0.location)) })
        let click = PointerInput(sequence: 1, captureRevision: 3, x: 500_000, y: 500_000, action: .click(.left))
        XCTAssertFalse(dispatcher.dispatch(click, geometry: geometry, mapping: mapping))
        permitted = true

        XCTAssertTrue(events.isEmpty)
        XCTAssertTrue(dispatcher.dispatch(click, geometry: geometry, mapping: mapping))
        XCTAssertEqual(events.count, 2)
        XCTAssertEqual(events.map(\.0), [.leftMouseDown, .leftMouseUp])
        XCTAssertEqual(events.map(\.1), [CGPoint(x: 200, y: 250), CGPoint(x: 200, y: 250)])
        XCTAssertFalse(dispatcher.dispatch(click, geometry: geometry, mapping: mapping))
        dispatcher.close()
        let later = PointerInput(sequence: 2, captureRevision: 3, x: 500_000, y: 500_000, action: .click(.right))
        XCTAssertFalse(dispatcher.dispatch(later, geometry: geometry, mapping: mapping))
        XCTAssertEqual(events.count, 2)
    }

    @MainActor
    func testClickUsesGlobalCoordinatesForDisplayWithNegativeOrigin() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: -1200, y: -300, width: 800, height: 600)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 800, height: 600),
                                                        contentRect: CGRect(x: 0, y: 0, width: 800, height: 600)))
        var locations: [CGPoint] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { locations.append($0.location) })
        let click = PointerInput(sequence: 1, captureRevision: 1, x: 500_000, y: 250_000, action: .click(.left))
        XCTAssertTrue(dispatcher.dispatch(click, geometry: geometry, mapping: mapping))
        XCTAssertEqual(locations, [CGPoint(x: -800, y: -150), CGPoint(x: -800, y: -150)])
    }

    @MainActor
    func testRightAndMiddleButtonsProduceMatchingPairs() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 10, height: 10)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 10, height: 10), contentRect: CGRect(x: 0, y: 0, width: 10, height: 10)))
        var events: [CGEventType] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { events.append($0.type) })
        for (index, button) in [PointerInput.Button.right, .middle].enumerated() {
            XCTAssertTrue(dispatcher.dispatch(PointerInput(sequence: UInt64(index + 1), captureRevision: 1, x: 0, y: 0, action: .click(button)),
                                           geometry: geometry, mapping: mapping))
        }
        XCTAssertEqual(events, [.rightMouseDown, .rightMouseUp, .otherMouseDown, .otherMouseUp])
    }

    @MainActor
    func testSecondClickCarriesDoubleClickState() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 10, height: 10)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 10, height: 10), contentRect: CGRect(x: 0, y: 0, width: 10, height: 10)))
        var states: [Int64] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { states.append($0.getIntegerValueField(.mouseEventClickState)) })
        let first = PointerInput(sequence: 1, captureRevision: 1, x: 500_000, y: 500_000, action: .click(.left))
        let second = PointerInput(sequence: 2, captureRevision: 1, x: 500_000, y: 500_000, action: .click(.left, count: 2))
        XCTAssertTrue(dispatcher.dispatch(first, geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(second, geometry: geometry, mapping: mapping))
        XCTAssertEqual(states, [1, 1, 2, 2])
    }

    @MainActor func testDragRequiresOrderedPhasesAndReleasesOnClose() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 100, height: 100), contentRect: CGRect(x: 0, y: 0, width: 100, height: 100)))
        var authorized = false
        var events: [(CGEventType, CGPoint)] = []
        let dispatcher = PointerDispatcher(trusted: { authorized }, post: { events.append(($0.type, $0.location)) })
        func drag(_ sequence: UInt64, _ phase: PointerInput.Phase, _ x: UInt32 = 500_000) -> PointerInput {
            PointerInput(sequence: sequence, captureRevision: 1, x: x, y: 500_000, action: .drag(phase))
        }
        XCTAssertFalse(dispatcher.dispatch(drag(1, .begin), geometry: geometry, mapping: mapping))
        authorized = true
        XCTAssertFalse(dispatcher.dispatch(drag(1, .move), geometry: geometry, mapping: mapping))

        XCTAssertTrue(dispatcher.dispatch(drag(1, .begin), geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.isDragging)
        XCTAssertFalse(dispatcher.dispatch(drag(2, .begin), geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(drag(2, .move, 750_000), geometry: geometry, mapping: mapping))
        authorized = false
        dispatcher.close()
        dispatcher.close()
        XCTAssertEqual(events.map(\.0), [.leftMouseDown, .leftMouseDragged, .leftMouseUp])
        XCTAssertEqual(events.last?.1, CGPoint(x: 75, y: 50))
        XCTAssertFalse(dispatcher.isDragging)
        XCTAssertFalse(dispatcher.dispatch(drag(3, .end), geometry: geometry, mapping: mapping))
    }

    @MainActor func testTerminationReleasesTheDragAtItsLastPositionBeforeReturning() throws {
        let notifications = NotificationCenter()
        var events: [CGEvent] = []
        let dispatcher = PointerDispatcher(notifications: notifications, trusted: { true }, post: { events.append($0) })
        let bounds = CGRect(x: 0, y: 0, width: 100, height: 100)
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: bounds))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: bounds.size, contentRect: bounds))
        let start = PointerInput(sequence: 1, captureRevision: 1, x: 200_000, y: 100_000, action: .drag(.begin))
        let move = PointerInput(sequence: 2, captureRevision: 1, x: 750_000, y: 500_000, action: .drag(.move))
        XCTAssertTrue(dispatcher.dispatch(start, geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(move, geometry: geometry, mapping: mapping))
        notifications.post(name: NSApplication.willTerminateNotification, object: nil)
        XCTAssertFalse(dispatcher.isDragging)
        XCTAssertEqual(events.last?.location, CGPoint(x: 75, y: 50))
        dispatcher.close()
        XCTAssertEqual(events.map(\.type), [.leftMouseDown, .leftMouseDragged, .leftMouseUp])
    }

    @MainActor func testEndReleasesExactlyOnce() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 100, height: 100), contentRect: CGRect(x: 0, y: 0, width: 100, height: 100)))
        var events: [CGEventType] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { events.append($0.type) })
        let first = PointerInput(sequence: 1, captureRevision: 1, x: 0, y: 0, action: .drag(.begin))
        let end = PointerInput(sequence: 2, captureRevision: 1, x: 100_000, y: 100_000, action: .drag(.end))
        XCTAssertTrue(dispatcher.dispatch(first, geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(end, geometry: geometry, mapping: mapping))
        dispatcher.close()
        XCTAssertEqual(events, [.leftMouseDown, .leftMouseUp])
    }

    @MainActor func testCancellingDragReleasesItAndAllowsAnotherDrag() throws {
        let bounds = CGRect(x: 0, y: 0, width: 100, height: 100)
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: bounds))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: bounds.size, contentRect: bounds))
        var events: [(CGEventType, CGPoint)] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { events.append(($0.type, $0.location)) })
        func send(_ sequence: UInt64, _ phase: PointerInput.Phase, _ x: UInt32) -> Bool {
            let drag = PointerInput(sequence: sequence, captureRevision: 1, x: x, y: 500_000, action: .drag(phase))
            return dispatcher.dispatch(drag, geometry: geometry, mapping: mapping)
        }
        XCTAssertTrue(send(1, .begin, 500_000))
        XCTAssertTrue(send(2, .move, 750_000))
        dispatcher.cancel()
        dispatcher.cancel()
        XCTAssertFalse(dispatcher.isDragging)
        XCTAssertEqual(events.last?.1, CGPoint(x: 75, y: 50))
        XCTAssertTrue(send(3, .begin, 250_000))
        XCTAssertTrue(send(4, .end, 250_000))
        dispatcher.close()
        XCTAssertEqual(events.map(\.0), [.leftMouseDown, .leftMouseDragged, .leftMouseUp, .leftMouseDown, .leftMouseUp])
    }

    @MainActor func testMovingWindowUsesDragStartGeometryUntilRelease() throws {
        let initial = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 0, y: 0, width: 100, height: 100)))
        let moved = try XCTUnwrap(CaptureGeometry(revision: 1, bounds: CGRect(x: 20, y: 0, width: 100, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 100, height: 100), contentRect: CGRect(x: 0, y: 0, width: 100, height: 100)))
        var events: [CGPoint] = []
        let dispatcher = PointerDispatcher(trusted: { true }, post: { events.append($0.location) })
        let begin = PointerInput(sequence: 1, captureRevision: 1, x: 500_000, y: 500_000, action: .drag(.begin))
        let move = PointerInput(sequence: 2, captureRevision: 1, x: 750_000, y: 500_000, action: .drag(.move))
        let end = PointerInput(sequence: 3, captureRevision: 1, x: 750_000, y: 500_000, action: .drag(.end))
        XCTAssertTrue(dispatcher.dispatch(begin, geometry: initial, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(move, geometry: moved, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(end, geometry: moved, mapping: mapping))
        XCTAssertEqual(events, [CGPoint(x: 50, y: 50), CGPoint(x: 75, y: 50), CGPoint(x: 75, y: 50)])
        let next = PointerInput(sequence: 4, captureRevision: 1, x: 500_000, y: 500_000, action: .drag(.begin))
        XCTAssertTrue(dispatcher.dispatch(next, geometry: moved, mapping: mapping))
        dispatcher.close()
        XCTAssertEqual(events.suffix(2), [CGPoint(x: 70, y: 50), CGPoint(x: 70, y: 50)])
    }

    @MainActor func testMoveChecksAuthorizationPositionAndSequence() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 3, bounds: CGRect(x: 100, y: 200, width: 200, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 640, height: 640), contentRect: CGRect(x: 0, y: 120, width: 640, height: 400)))
        var authorized = false
        var events: [(CGEventType, CGPoint)] = []
        let dispatcher = PointerDispatcher(trusted: { authorized }, post: { events.append(($0.type, $0.location)) })
        let move = PointerInput(sequence: 1, captureRevision: 3, x: 500_000, y: 500_000, action: .move)
        XCTAssertFalse(dispatcher.dispatch(move, geometry: geometry, mapping: mapping))
        authorized = true

        let margin = PointerInput(sequence: 1, captureRevision: 3, x: 0, y: 0, action: .move)
        XCTAssertFalse(dispatcher.dispatch(margin, geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(move, geometry: geometry, mapping: mapping))
        XCTAssertEqual(events.map(\.0), [.mouseMoved])
        XCTAssertEqual(events.map(\.1), [CGPoint(x: 200, y: 250)])
        XCTAssertFalse(dispatcher.dispatch(move, geometry: geometry, mapping: mapping))
        dispatcher.close()
        let later = PointerInput(sequence: 2, captureRevision: 3, x: 500_000, y: 500_000, action: .move)
        XCTAssertFalse(dispatcher.dispatch(later, geometry: geometry, mapping: mapping))
    }

    @MainActor func testScrollChecksAuthorizationPositionAndSequence() throws {
        let geometry = try XCTUnwrap(CaptureGeometry(revision: 3, bounds: CGRect(x: 100, y: 200, width: 200, height: 100)))
        let mapping = try XCTUnwrap(CaptureFrameMapping(frameSize: CGSize(width: 640, height: 640), contentRect: CGRect(x: 0, y: 120, width: 640, height: 400)))
        var allowed = false
        var events: [CGEvent] = []
        let dispatcher = PointerDispatcher(trusted: { allowed }, post: { events.append($0) })
        let scroll = PointerInput(sequence: 1, captureRevision: 3, x: 500_000, y: 500_000, action: .scroll(horizontal: 12, vertical: -20))
        XCTAssertFalse(dispatcher.dispatch(scroll, geometry: geometry, mapping: mapping))
        allowed = true

        let margin = PointerInput(sequence: 1, captureRevision: 3, x: 0, y: 0, action: .scroll(horizontal: 12, vertical: -20))
        XCTAssertFalse(dispatcher.dispatch(margin, geometry: geometry, mapping: mapping))
        XCTAssertTrue(dispatcher.dispatch(scroll, geometry: geometry, mapping: mapping))
        XCTAssertEqual(events.count, 1)
        XCTAssertEqual(events[0].type, .scrollWheel)
        XCTAssertTrue(events[0].flags.intersection([.maskCommand, .maskAlternate, .maskControl, .maskShift]).isEmpty)
        XCTAssertEqual(events[0].location, CGPoint(x: 200, y: 250))
        XCTAssertEqual(events[0].getIntegerValueField(.scrollWheelEventPointDeltaAxis1), -20)
        XCTAssertEqual(events[0].getIntegerValueField(.scrollWheelEventPointDeltaAxis2), 12)
        XCTAssertFalse(dispatcher.dispatch(scroll, geometry: geometry, mapping: mapping))
        dispatcher.close()
        let later = PointerInput(sequence: 2, captureRevision: 3, x: 500_000, y: 500_000, action: .scroll(horizontal: 0, vertical: 1))
        XCTAssertFalse(dispatcher.dispatch(later, geometry: geometry, mapping: mapping))
        XCTAssertEqual(events.count, 1)
    }
}
