import Foundation

public struct PointerLayout: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let revision: UInt64
    public let width: Int
    public let height: Int

    public init(revision: UInt64, width: Int, height: Int) {
        self.revision = revision
        self.width = width
        self.height = height
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(revision),
              (1...65_535).contains(width), (1...65_535).contains(height) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "pointer.layout", String(revision), String(width), String(height)])
    }

    public static func decode(_ data: Data) throws -> PointerLayout {
        guard let fields = ControlFields.decode(data, type: "pointer.layout", count: 5...5, limit: 256),
              let revision = ControlFields.sequence(fields[2]),
              let width = ControlFields.integer(fields[3], max: 65_535), width > 0,
              let height = ControlFields.integer(fields[4], max: 65_535), height > 0 else { throw MessageError.invalid }
        return PointerLayout(revision: revision, width: Int(width), height: Int(height))
    }
}
