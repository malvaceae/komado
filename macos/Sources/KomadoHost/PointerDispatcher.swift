import AppKit
import ApplicationServices
import Combine
import CoreGraphics
import KomadoCore

@MainActor
final class PointerDispatcher {
    struct Event {
        let point: CGPoint
        fileprivate let input: PointerInput
        fileprivate let geometry: CaptureGeometry
    }

    private let trusted: () -> Bool
    private let post: (CGEvent) -> Void
    private var sequence: UInt64 = 0
    private var drag: (release: CGEvent, geometry: CaptureGeometry)?
    private var termination: AnyCancellable?
    private var closed = false
    var isDragging: Bool { drag != nil }

    init(notifications: NotificationCenter = .default,
         trusted: @escaping () -> Bool = { AXIsProcessTrusted() },
         post: @escaping (CGEvent) -> Void = { $0.post(tap: .cghidEventTap) }) {
        self.trusted = trusted
        self.post = post
        // macOSから終了を求められた場合も、終了通知から戻る前に押下を解除する。
        termination = notifications.publisher(for: NSApplication.willTerminateNotification)
            .sink { [weak self] _ in self?.close() }
    }

    func resolve(_ input: PointerInput, geometry: CaptureGeometry, mapping: CaptureFrameMapping) -> Event? {
        guard accepts(input) else { return nil }
        // ウインドウ自体を動かしてもドラッグ中の基準点は移動させない。
        let initial = drag?.geometry ?? geometry
        guard initial.revision == geometry.revision, let point = input.point(in: initial, mapping: mapping) else { return nil }
        return Event(point: point, input: input, geometry: initial)
    }

    private func accepts(_ input: PointerInput) -> Bool {
        guard !closed, input.sequence > sequence else { return false }
        switch input.action {
        case .drag(.move), .drag(.end): return isDragging
        default: return !isDragging
        }
    }

    @discardableResult
    func send(_ event: Event) -> Bool {
        let input = event.input
        let point = event.point
        guard accepts(input), trusted(), let source = CGEventSource(stateID: .privateState) else { return false }
        let flags = CGEventFlags(modifiers: input.modifiers)
        func mouse(_ type: CGEventType, _ button: CGMouseButton = .left) -> CGEvent? {
            let event = CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: point, mouseButton: button)
            event?.flags = flags
            return event
        }
        switch input.action {
        case let .click(button, count):
            let types: (CGEventType, CGEventType, CGMouseButton) = switch button {
            case .left: (.leftMouseDown, .leftMouseUp, .left)
            case .right: (.rightMouseDown, .rightMouseUp, .right)
            case .middle: (.otherMouseDown, .otherMouseUp, .center)
            }
            guard let down = mouse(types.0, types.2), let up = mouse(types.1, types.2) else { return false }
            down.setIntegerValueField(.mouseEventClickState, value: Int64(count))
            up.setIntegerValueField(.mouseEventClickState, value: Int64(count))
            post(down)
            post(up)
        case let .scroll(horizontal, vertical):
            guard let scroll = CGEvent(scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2,
                                       wheel1: vertical, wheel2: horizontal, wheel3: 0) else { return false }
            scroll.location = point
            post(scroll)
        case .move:
            guard let move = mouse(.mouseMoved) else { return false }
            post(move)
        case .drag(.begin):
            guard let down = mouse(.leftMouseDown), let up = mouse(.leftMouseUp) else { return false }
            down.setIntegerValueField(.mouseEventClickState, value: 1)
            up.setIntegerValueField(.mouseEventClickState, value: 1)
            drag = (up, event.geometry)
            post(down)
        case .drag(.move):
            guard let move = mouse(.leftMouseDragged) else { return false }
            drag?.release.location = point
            drag?.release.flags = flags
            post(move)
        case .drag(.end):
            drag?.release.location = point
            drag?.release.flags = flags
            cancel()
        }
        sequence = input.sequence
        return true
    }

    func cancel() {
        guard let drag else { return }
        self.drag = nil
        post(drag.release)
    }

    func close() {
        closed = true
        cancel()
    }
}
