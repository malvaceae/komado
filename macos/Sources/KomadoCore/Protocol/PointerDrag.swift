import Foundation

public struct PointerDrag: Equatable, Sendable {
    public enum Phase: String, Sendable { case begin, move, end }
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let x: UInt32
    public let y: UInt32
    public let phase: Phase

    public init(sequence: UInt64, captureRevision: UInt64, x: UInt32, y: UInt32, phase: Phase) {
        self.sequence = sequence; self.captureRevision = captureRevision; self.x = x; self.y = y; self.phase = phase
    }

    public static func decode(_ data: Data) throws -> PointerDrag {
        guard let fields = ControlFields.decode(data, type: "pointer.drag", count: 7...7, limit: 1024),
              let sequence = ControlFields.sequence(fields[2]), let revision = ControlFields.sequence(fields[3]),
              let x = ControlFields.integer(fields[4], max: 1_000_000), let y = ControlFields.integer(fields[5], max: 1_000_000),
              let phase = Phase(rawValue: fields[6]) else { throw MessageError.invalid }
        return PointerDrag(sequence: sequence, captureRevision: revision, x: UInt32(x), y: UInt32(y), phase: phase)
    }

    public func encode() throws -> Data {
        let data = try JSONSerialization.data(withJSONObject: ["1", "pointer.drag", String(sequence), String(captureRevision), String(x), String(y), phase.rawValue])
        guard try Self.decode(data) == self else { throw MessageError.invalid }
        return data
    }
}
