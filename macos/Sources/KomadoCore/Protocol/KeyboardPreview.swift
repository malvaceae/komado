import Foundation

public struct KeyboardPreview: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64

    public init(sequence: UInt64, captureRevision: UInt64) {
        self.sequence = sequence
        self.captureRevision = captureRevision
    }

    public static func decode(_ data: Data) throws -> KeyboardPreview {
        guard let fields = ControlFields.decode(data, type: "keyboard.preview", count: 4...4, limit: 256),
              let sequence = ControlFields.sequence(fields[2]),
              let revision = ControlFields.sequence(fields[3]) else { throw MessageError.invalid }
        return KeyboardPreview(sequence: sequence, captureRevision: revision)
    }

    public func encode() throws -> Data {
        guard (1...PointerClick.maximumSequence).contains(sequence),
              (1...PointerClick.maximumSequence).contains(captureRevision) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "keyboard.preview", String(sequence), String(captureRevision)])
    }
}
