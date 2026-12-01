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
        guard (1...256).contains(data.count), !SignalMessage.hasTrailingComma(data),
              let fields = (try? JSONSerialization.jsonObject(with: data)) as? [String],
              fields.count == 4, fields[0] == "1", fields[1] == "keyboard.text.result",
              !fields[2].isEmpty, fields[2].utf8.count <= 16,
              fields[2].utf8.allSatisfy({ (48...57).contains($0) }), !fields[2].hasPrefix("0"),
              let sequence = UInt64(fields[2]), (1...PointerClick.maximumSequence).contains(sequence),
              let status = Status(rawValue: fields[3]) else { throw MessageError.invalid }
        return KeyboardTextResult(sequence: sequence, status: status)
    }

    public func encode() throws -> Data {
        guard (1...PointerClick.maximumSequence).contains(sequence) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "keyboard.text.result", String(sequence), status.rawValue])
    }
}
