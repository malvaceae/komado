import Foundation

public struct KeyboardTextResult: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    // 送出結果から対象アプリが文字を受け取ったかは分からない。
    public enum Status: String, Sendable { case posted, rejected }
    public let sequence: UInt64
    public let status: Status

    public init(sequence: UInt64, status: Status) {
        self.sequence = sequence
        self.status = status
    }

    public static func decode(_ data: Data) throws -> KeyboardTextResult {
        guard let fields = ControlFields.decode(data, type: "keyboard.text.result", count: 4...4, limit: 256),
              let sequence = ControlFields.sequence(fields[2]), let status = Status(rawValue: fields[3]) else { throw MessageError.invalid }
        return KeyboardTextResult(sequence: sequence, status: status)
    }

    public func encode() throws -> Data {
        guard (1...PointerClick.maximumSequence).contains(sequence) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "keyboard.text.result", String(sequence), status.rawValue])
    }
}
