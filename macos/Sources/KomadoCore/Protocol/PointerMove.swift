import Foundation

public struct PointerMove: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let x: UInt32
    public let y: UInt32

    public init(sequence: UInt64, captureRevision: UInt64, x: UInt32, y: UInt32) {
        self.sequence = sequence; self.captureRevision = captureRevision; self.x = x; self.y = y
    }

    public static func decode(_ data: Data) throws -> PointerMove {
        guard let fields = ControlFields.decode(data, type: "pointer.move", count: 6...6, limit: 1024),
              let sequence = ControlFields.sequence(fields[2]), let revision = ControlFields.sequence(fields[3]),
              let x = ControlFields.integer(fields[4], max: 1_000_000), let y = ControlFields.integer(fields[5], max: 1_000_000) else { throw MessageError.invalid }
        return PointerMove(sequence: sequence, captureRevision: revision, x: UInt32(x), y: UInt32(y))
    }

    public func encode() throws -> Data {
        let data = try JSONSerialization.data(withJSONObject: ["1", "pointer.move", String(sequence), String(captureRevision), String(x), String(y)])
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }
}
