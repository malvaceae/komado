import Foundation

public enum ControlInput: Equatable, Sendable {
    public enum MessageError: Error, Equatable { case invalid }
    public static let maximumSequence: UInt64 = 9_007_199_254_740_991

    case pointer(PointerInput)
    case text(KeyboardText)
    case preview(KeyboardPreview)
    case key(KeyboardKey)
    case clipboard(ClipboardRequest)

    public var sequence: UInt64 { identifiers.sequence }
    public var captureRevision: UInt64 { identifiers.captureRevision }

    private var identifiers: (sequence: UInt64, captureRevision: UInt64) {
        switch self {
        case let .pointer(value): (value.sequence, value.captureRevision)
        case let .text(value): (value.sequence, value.captureRevision)
        case let .preview(value): (value.sequence, value.captureRevision)
        case let .key(value): (value.sequence, value.captureRevision)
        case let .clipboard(value): (value.sequence, value.captureRevision)
        }
    }

    public static func decode(_ data: Data) -> ControlInput? {
        guard let fields = ControlFields.decode(data, count: 4...9, limit: ClipboardCodec.maximumMessageBytes),
              let sequence = ControlFields.sequence(fields[2]),
              let revision = ControlFields.sequence(fields[3]) else { return nil }
        switch fields[1] {
        case "keyboard.text":
            guard data.count <= 2048, fields.count == 8, KeyboardText.validText(fields[4]),
                  fields[5] == "last" || fields[5] == "more",
                  let start = ControlFields.integer(fields[6], max: sequence - 1),
                  let focus = ControlFields.integer(fields[7], max: (start == 0 ? sequence : start) - 1) else { return nil }
            return .text(KeyboardText(sequence: sequence, captureRevision: revision, text: fields[4],
                                      isLastChunk: fields[5] == "last", composition: start == 0 ? nil : start,
                                      focus: focus == 0 ? nil : focus))
        case "keyboard.preview":
            guard data.count <= 256, fields.count == 6,
                  let start = ControlFields.sequence(fields[4]), start <= sequence,
                  let focus = ControlFields.integer(fields[5], max: start - 1) else { return nil }
            return .preview(KeyboardPreview(sequence: sequence, captureRevision: revision, composition: start,
                                            focus: focus == 0 ? nil : focus))
        case "keyboard.key":
            guard data.count <= 1024, fields.count == 6, let key = KeyboardKey.Key(rawValue: fields[4]),
                  let modifiers = ControlFields.integer(fields[5], max: 15) else { return nil }
            return .key(KeyboardKey(sequence: sequence, captureRevision: revision, key: key, modifiers: UInt8(modifiers)))
        case "pointer.click", "pointer.scroll", "pointer.drag", "pointer.move":
            guard data.count <= 1024, fields.count >= 6,
                  let x = ControlFields.integer(fields[4], max: 1_000_000),
                  let y = ControlFields.integer(fields[5], max: 1_000_000),
                  let (action, modifiers) = PointerInput.action(fields) else { return nil }
            return .pointer(PointerInput(sequence: sequence, captureRevision: revision, x: UInt32(x), y: UInt32(y),
                                         action: action, modifiers: modifiers))
        default:
            guard let operation = ClipboardRequest.operation(fields) else { return nil }
            return .clipboard(ClipboardRequest(sequence: sequence, captureRevision: revision, operation: operation))
        }
    }

    public func encode() throws -> Data {
        switch self {
        case let .pointer(value): try value.encode()
        case let .text(value): try value.encode()
        case let .preview(value): try value.encode()
        case let .key(value): try value.encode()
        case let .clipboard(value): try value.encode()
        }
    }
}
