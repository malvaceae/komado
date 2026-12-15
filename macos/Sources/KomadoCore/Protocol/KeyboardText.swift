import Foundation

public struct KeyboardText: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let text: String
    public let isLastChunk: Bool

    public init(sequence: UInt64, captureRevision: UInt64, text: String, isLastChunk: Bool = true) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.text = text
        self.isLastChunk = isLastChunk
    }

    public static func decode(_ data: Data) throws -> KeyboardText {
        guard let fields = ControlFields.decode(data, type: "keyboard.text", count: 6...6, limit: 2048),
              let sequence = ControlFields.sequence(fields[2]), let revision = ControlFields.sequence(fields[3]),
              validText(fields[4]), fields[5] == "last" || fields[5] == "more" else { throw MessageError.invalid }
        return KeyboardText(sequence: sequence, captureRevision: revision, text: fields[4], isLastChunk: fields[5] == "last")
    }

    public func encode() throws -> Data {
        guard (1...PointerClick.maximumSequence).contains(sequence), (1...PointerClick.maximumSequence).contains(captureRevision),
              Self.validText(text) else { throw MessageError.invalid }
        let data = try JSONSerialization.data(withJSONObject: [
            "1", "keyboard.text", String(sequence), String(captureRevision), text, isLastChunk ? "last" : "more"
        ])
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }

    private static func validText(_ value: String) -> Bool {
        (1...512).contains(value.utf8.count) && !value.unicodeScalars.contains {
            ($0.value < 32 && $0.value != 9 && $0.value != 10) || (0x7f...0x9f).contains($0.value)
        }
    }
}
