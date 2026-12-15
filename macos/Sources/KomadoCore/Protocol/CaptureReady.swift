import Foundation

public struct CaptureReady: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let revision: UInt64
    public init(revision: UInt64) { self.revision = revision }

    public static func decode(_ data: Data) throws -> CaptureReady {
        guard let fields = ControlFields.decode(data, type: "capture.ready", count: 3...3, limit: 256),
              let revision = ControlFields.sequence(fields[2]) else { throw MessageError.invalid }
        return CaptureReady(revision: revision)
    }

    public func encode() throws -> Data {
        guard (1...PointerClick.maximumSequence).contains(revision) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "capture.ready", String(revision)])
    }
}
