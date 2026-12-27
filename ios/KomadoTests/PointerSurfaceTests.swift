import KomadoProtocol
import SwiftUI
import UIKit
import XCTest
@testable import Komado

final class PointerSurfaceTests: XCTestCase {
    @MainActor func testSecondaryAndMiddleClicksOnlyAcceptPointerInput() throws {
        let view = PointerSurfaceView(frame: CGRect(x: 0, y: 0, width: 100, height: 100))
        let taps = try XCTUnwrap(view.gestureRecognizers).compactMap { $0 as? UITapGestureRecognizer }
        for button in [UIEvent.ButtonMask.secondary, .button(3)] {
            let click = try XCTUnwrap(taps.first { $0.buttonMaskRequired == button })
            XCTAssertEqual(click.allowedTouchTypes, [NSNumber(value: UITouch.TouchType.indirectPointer.rawValue)])
        }
        let tap = try XCTUnwrap(taps.first { $0.numberOfTouchesRequired == 1 && $0.buttonMaskRequired == .primary })
        for type in [UITouch.TouchType.direct, .pencil, .indirectPointer] {
            XCTAssertTrue(tap.allowedTouchTypes.contains(NSNumber(value: type.rawValue)))
        }
    }

    private final class MousePan: UIPanGestureRecognizer {
        var phase: UIGestureRecognizer.State = .began
        var buttons: UIEvent.ButtonMask = .primary
        var point = CGPoint(x: 30, y: 40)
        override var state: UIGestureRecognizer.State {
            get { phase }
            set { phase = newValue }
        }
        override var buttonMask: UIEvent.ButtonMask { buttons }
        override func location(in view: UIView?) -> CGPoint { point }
        override func translation(in view: UIView?) -> CGPoint { CGPoint(x: point.x - 20, y: point.y - 30) }
    }

    @MainActor func testTrackpadMovementUsesDisplayedVideoSizeAcrossFold() throws {
        let view = PointerSurfaceView(frame: CGRect(x: 0, y: 0, width: 300, height: 120))
        let display = CGSize(width: 600, height: 300)
        var cursor = CGPoint(x: 0.5, y: 0.5)
        var moved: CGPoint?
        let surface = PointerSurface(
            control: true, trackpad: true, trackpadViewport: display,
            scale: 1, offset: .zero, video: CGSize(width: 1200, height: 600),
            cursor: Binding(get: { cursor }, set: { cursor = $0 }), cursorSpeed: 100, scrollSpeed: 100, modifiers: 0,
            onTap: { _, _, _ in }, onRightClick: { _, _ in }, onMiddleClick: { _, _ in },
            onMove: { moved = $0 }, onDrag: { _, _, _ in }, onScroll: { _, _, _ in },
            onPan: { _ in }, onScale: { _, _, _ in }
        )
        let coordinator = surface.makeCoordinator()
        defer { withExtendedLifetime(coordinator) {} }
        view.coordinator = coordinator
        let gesture = MousePan()
        gesture.point = CGPoint(x: 80, y: 60)
        view.panned(gesture)
        XCTAssertEqual(try XCTUnwrap(moved), CGPoint(x: 0.6, y: 0.6))
        XCTAssertEqual(cursor, moved)
    }

    @MainActor func testMouseDragEndsAtLastPointWhenViewChanges() {
        var events: [(PointerInput.Phase, CGPoint)] = []
        let size = CGSize(width: 100, height: 100)
        let surface = PointerSurface(
            control: true, trackpad: false, scale: 1, offset: .zero, video: size,
            cursor: .constant(.zero), cursorSpeed: 100, scrollSpeed: 100, modifiers: 0,
            onTap: { _, _, _ in }, onRightClick: { _, _ in }, onMiddleClick: { _, _ in },
            onMove: { _ in }, onDrag: { phase, point, _ in events.append((phase, point)) },
            onScroll: { _, _, _ in }, onPan: { _ in }, onScale: { _, _, _ in }
        )
        let view = PointerSurfaceView(frame: CGRect(origin: .zero, size: size))
        let coordinator = surface.makeCoordinator()
        defer { withExtendedLifetime(coordinator) {} }
        view.coordinator = coordinator
        view.setNeedsLayout()
        view.layoutIfNeeded()
        let mouse = MousePan()
        view.mouseDragged(mouse)
        mouse.phase = .changed
        mouse.point = CGPoint(x: 60, y: 80)
        view.mouseDragged(mouse)
        view.bounds.size = CGSize(width: 200, height: 100)
        view.layoutIfNeeded()
        mouse.phase = .cancelled
        view.mouseDragged(mouse)
        XCTAssertEqual(events.map(\.0), [.begin, .move, .move, .end])
        XCTAssertEqual(events.first?.1, CGPoint(x: 0.2, y: 0.3))
        XCTAssertEqual(events.last?.1, CGPoint(x: 0.6, y: 0.8))

        view.bounds.size = size
        view.layoutIfNeeded()
        mouse.phase = .began
        mouse.point = CGPoint(x: 35, y: 48)
        view.mouseDragged(mouse)
        PointerSurface.dismantleUIView(view, coordinator: coordinator)
        XCTAssertEqual(Array(events.suffix(3)).map(\.0), [.begin, .move, .end])
        XCTAssertEqual(events.last?.1, events.dropLast().last?.1)
        view.coordinator = coordinator

        events.removeAll()
        mouse.phase = .began
        mouse.buttons = .secondary
        view.mouseDragged(mouse)
        mouse.phase = .changed
        mouse.point = CGPoint(x: 100, y: 50)
        view.mouseDragged(mouse)
        mouse.phase = .ended
        view.mouseDragged(mouse)
        XCTAssertTrue(events.isEmpty)
    }
}
