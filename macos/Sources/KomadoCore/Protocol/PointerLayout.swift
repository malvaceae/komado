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
}
