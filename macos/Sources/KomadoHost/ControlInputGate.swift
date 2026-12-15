import Foundation
import KomadoCore

enum ControlInput: Equatable, Sendable {
    case click(PointerClick)
    case text(KeyboardText)
    case preview(KeyboardPreview)
    case key(KeyboardKey)
    case scroll(PointerScroll)
    case drag(PointerDrag)
    case move(PointerMove)
    case clipboard(ClipboardRequest)

    var pointerCoordinate: (x: UInt32, y: UInt32)? {
        switch self {
        case let .click(value): (value.x, value.y)
        case let .scroll(value): (value.x, value.y)
        case let .drag(value): (value.x, value.y)
        case let .move(value): (value.x, value.y)
        case .text, .preview, .key, .clipboard: nil
        }
    }

    var sequence: UInt64 { identifiers.sequence }
    var captureRevision: UInt64 { identifiers.captureRevision }

    private var identifiers: (sequence: UInt64, captureRevision: UInt64) {
        switch self {
        case let .click(value): (value.sequence, value.captureRevision)
        case let .text(value): (value.sequence, value.captureRevision)
        case let .preview(value): (value.sequence, value.captureRevision)
        case let .key(value): (value.sequence, value.captureRevision)
        case let .scroll(value): (value.sequence, value.captureRevision)
        case let .drag(value): (value.sequence, value.captureRevision)
        case let .move(value): (value.sequence, value.captureRevision)
        case let .clipboard(value): (value.sequence, value.captureRevision)
        }
    }

    var isKey: Bool {
        if case .key = self { return true }
        return false
    }

    var needsTextField: Bool {
        switch self {
        case .text, .preview: true
        default: false
        }
    }

    static func decode(_ data: Data) -> ControlInput? {
        guard (1...ClipboardCodec.maximumMessageBytes).contains(data.count),
              let fields = (try? JSONSerialization.jsonObject(with: data)) as? [String],
              fields.count >= 2 else { return nil }
        switch fields[1] {
        case "pointer.click": return try? .click(PointerClick.decode(data))
        case "keyboard.text": return try? .text(KeyboardText.decode(data))
        case "keyboard.preview": return try? .preview(KeyboardPreview.decode(data))
        case "keyboard.key": return try? .key(KeyboardKey.decode(data))
        case "pointer.scroll": return try? .scroll(PointerScroll.decode(data))
        case "pointer.drag": return try? .drag(PointerDrag.decode(data))
        case "pointer.move": return try? .move(PointerMove.decode(data))
        case let type where type.hasPrefix("clipboard."): return try? .clipboard(ClipboardRequest.decode(data))
        default: return nil
        }
    }
}

final class ControlInputGate: @unchecked Sendable {
    private let lock = NSLock()
    private var revision: UInt64?
    private var sequence: UInt64 = 0
    private var closed = false

    func enable(revision: UInt64) -> Bool {
        lock.withLock {
            guard !closed, self.revision == nil, (1...PointerClick.maximumSequence).contains(revision) else { return false }
            self.revision = revision
            return true
        }
    }

    func accept(_ data: Data, binary: Bool) -> ControlInput? {
        guard !binary, let input = ControlInput.decode(data) else { return nil }
        return lock.withLock {
            guard !closed, revision == input.captureRevision, input.sequence > sequence else { return nil }
            sequence = input.sequence
            return input
        }
    }

    func close() { lock.withLock { closed = true } }
}
