import Foundation

public struct PointerScroll: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let x: UInt32
    public let y: UInt32
    public let horizontal: Int32
    public let vertical: Int32

    public init(sequence: UInt64, captureRevision: UInt64, x: UInt32, y: UInt32, horizontal: Int32, vertical: Int32) {
        self.sequence = sequence; self.captureRevision = captureRevision; self.x = x; self.y = y
        self.horizontal = horizontal; self.vertical = vertical
    }

    public static func decode(_ data: Data) throws -> PointerScroll {
        guard let fields = ControlFields.decode(data, type: "pointer.scroll", count: 8...8, limit: 1024),
              let sequence = ControlFields.sequence(fields[2]), let revision = ControlFields.sequence(fields[3]),
              let x = ControlFields.integer(fields[4], max: 1_000_000), let y = ControlFields.integer(fields[5], max: 1_000_000),
              let horizontal = delta(fields[6]), let vertical = delta(fields[7]), horizontal != 0 || vertical != 0 else { throw MessageError.invalid }
        return PointerScroll(sequence: sequence, captureRevision: revision, x: UInt32(x), y: UInt32(y), horizontal: horizontal, vertical: vertical)
    }

    public func encode() throws -> Data {
        let data = try JSONSerialization.data(withJSONObject: ["1", "pointer.scroll", String(sequence), String(captureRevision), String(x), String(y), String(horizontal), String(vertical)])
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }

    private static func delta(_ text: String) -> Int32? {
        guard text.utf8.count <= 4,
              let number = Int32(text), (-120...120).contains(number), String(number) == text else { return nil }
        return number
    }
}
