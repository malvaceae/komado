import Foundation

// 座標は収録画像の左上を原点とし、縦横の長さをそれぞれ100万として表す。
public struct PointerClick: Equatable, Sendable {
    public enum Button: String, Sendable { case left, right, middle }
    public enum MessageError: Error { case invalid }
    public static let maximumSequence: UInt64 = 9_007_199_254_740_991
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let x: UInt32
    public let y: UInt32
    public let button: Button
    public let count: UInt8

    public init(sequence: UInt64, captureRevision: UInt64, x: UInt32, y: UInt32, button: Button, count: UInt8 = 1) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.x = x
        self.y = y
        self.button = button
        self.count = count
    }

    public static func decode(_ data: Data) throws -> PointerClick {
        guard let fields = ControlFields.decode(data, type: "pointer.click", count: 7...8, limit: 1024),
              let sequence = ControlFields.sequence(fields[2]), let revision = ControlFields.sequence(fields[3]),
              let x = ControlFields.integer(fields[4], max: 1_000_000), let y = ControlFields.integer(fields[5], max: 1_000_000),
              let button = Button(rawValue: fields[6]) else { throw MessageError.invalid }
        if fields.count == 8 && (fields[7] != "2" || button != .left) { throw MessageError.invalid }
        return PointerClick(sequence: sequence, captureRevision: revision, x: UInt32(x), y: UInt32(y), button: button,
                            count: fields.count == 8 ? 2 : 1)
    }

    public func encode() throws -> Data {
        guard (1...Self.maximumSequence).contains(sequence), (1...Self.maximumSequence).contains(captureRevision),
              x <= 1_000_000, y <= 1_000_000, count == 1 || (count == 2 && button == .left) else { throw MessageError.invalid }
        var fields = ["1", "pointer.click", String(sequence), String(captureRevision), String(x), String(y), button.rawValue]
        if count == 2 { fields.append("2") }
        let data = try JSONSerialization.data(withJSONObject: fields)
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }
}
