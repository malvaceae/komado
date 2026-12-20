import CoreGraphics
import Foundation

public struct PointerInput: Equatable, Sendable {
    public enum Button: String, Sendable { case left, right, middle }
    public enum Phase: String, Sendable { case begin, move, end }
    public enum Action: Equatable, Sendable {
        case click(Button, count: UInt8 = 1)
        case scroll(horizontal: Int32, vertical: Int32)
        case drag(Phase)
        case move
    }

    public let sequence: UInt64
    public let captureRevision: UInt64
    // 座標は収録画像の左上を原点とし、縦横の長さをそれぞれ100万として表す。
    public let x: UInt32
    public let y: UInt32
    public let action: Action

    public var dragAcknowledgement: Data? {
        guard action == .drag(.move) else { return nil }
        return Data(#"["1","pointer.drag.ack","\#(sequence)"]"#.utf8)
    }

    public func point(in geometry: CaptureGeometry, mapping: CaptureFrameMapping) -> CGPoint? {
        guard let normalized = mapping.normalizedContentPoint(x: Double(x) / 1_000_000, y: Double(y) / 1_000_000) else { return nil }
        return geometry.point(x: normalized.x, y: normalized.y, captureRevision: captureRevision)
    }

    static func action(_ fields: [String]) -> Action? {
        switch (fields[1], fields.count) {
        case ("pointer.click", 7):
            guard let button = Button(rawValue: fields[6]) else { return nil }
            return .click(button)
        case ("pointer.click", 8) where fields[6] == "left" && fields[7] == "2":
            return .click(.left, count: 2)
        case ("pointer.scroll", 8):
            guard let horizontal = delta(fields[6]), let vertical = delta(fields[7]),
                  horizontal != 0 || vertical != 0 else { return nil }
            return .scroll(horizontal: horizontal, vertical: vertical)
        case ("pointer.drag", 7):
            guard let phase = Phase(rawValue: fields[6]) else { return nil }
            return .drag(phase)
        case ("pointer.move", 6): return .move
        default: return nil
        }
    }

    private static func delta(_ text: String) -> Int32? {
        guard text.utf8.count <= 4, let number = Int32(text),
              (-120...120).contains(number), String(number) == text else { return nil }
        return number
    }
}
