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
    // キーボードと同じく ⌘ 1、⌥ 2、Control 4、Shift 8 のビットで表す。クリックとドラッグだけが持つ。
    public let modifiers: UInt8

    public init(sequence: UInt64, captureRevision: UInt64, x: UInt32, y: UInt32, action: Action, modifiers: UInt8 = 0) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.x = x
        self.y = y
        self.action = action
        self.modifiers = modifiers
    }

    public var dragAcknowledgement: Data? {
        guard action == .drag(.move) else { return nil }
        return Data(#"["1","pointer.drag.ack","\#(sequence)"]"#.utf8)
    }

    public func point(in geometry: CaptureGeometry, mapping: CaptureFrameMapping) -> CGPoint? {
        guard let normalized = mapping.normalizedContentPoint(x: Double(x) / 1_000_000, y: Double(y) / 1_000_000) else { return nil }
        return geometry.point(x: normalized.x, y: normalized.y, captureRevision: captureRevision)
    }

    static func action(_ fields: [String]) -> (Action, modifiers: UInt8)? {
        switch (fields[1], fields.count) {
        case ("pointer.click", 7...9):
            guard let button = Button(rawValue: fields[6]) else { return nil }
            let count: UInt8 = fields.count == 7 ? 1 : fields[7] == "2" ? 2 : fields[7] == "1" && fields.count == 9 ? 1 : 0
            guard count > 0, count == 1 || button == .left,
                  let modifiers = fields.count == 9 ? modifiers(fields[8]) : 0 else { return nil }
            return (.click(button, count: count), modifiers)
        case ("pointer.scroll", 8):
            guard let horizontal = delta(fields[6]), let vertical = delta(fields[7]),
                  horizontal != 0 || vertical != 0 else { return nil }
            return (.scroll(horizontal: horizontal, vertical: vertical), 0)
        case ("pointer.drag", 7...8):
            guard let phase = Phase(rawValue: fields[6]),
                  let modifiers = fields.count == 8 ? modifiers(fields[7]) : 0 else { return nil }
            return (.drag(phase), modifiers)
        case ("pointer.move", 6): return (.move, 0)
        default: return nil
        }
    }

    // 押していない場合は項目自体を省くため、0は受け付けない。
    private static func modifiers(_ text: String) -> UInt8? {
        guard let value = ControlFields.integer(text, max: 15), value > 0 else { return nil }
        return UInt8(value)
    }

    private static func delta(_ text: String) -> Int32? {
        guard text.utf8.count <= 4, let number = Int32(text),
              (-120...120).contains(number), String(number) == text else { return nil }
        return number
    }
}
