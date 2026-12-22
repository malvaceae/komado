import Foundation

public enum KeyboardField: String, CaseIterable, Sendable {
    case text, password

    public var message: Data { Data(#"["1","keyboard.field","\#(rawValue)"]"#.utf8) }
}

public struct KeyboardFocus: Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let field: KeyboardField?

    public init(sequence: UInt64, field: KeyboardField?) {
        self.sequence = sequence
        self.field = field
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence) else { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "keyboard.focus", String(sequence), field?.rawValue ?? "rejected"])
    }
}

public struct KeyboardKey: Equatable, Sendable {
    public enum Key: String, CaseIterable, Sendable {
        case backspace, delete, enter, keypadenter, tab, escape, left, right, up, down, home, end, pageup, pagedown, comma, period, slash
        case space, minus, equal, leftbracket, rightbracket, backslash, semicolon, apostrophe, grave
        case a, b, c, d, e, f, g, h, i, j, k, l, m, n, o, p, q, r, s, t, u, v, w, x, y, z
        case digit0, digit1, digit2, digit3, digit4, digit5, digit6, digit7, digit8, digit9
        case f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12
    }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let key: Key
    // 修飾キーのビットは両端でCommand、Option、Control、Shiftの順に割り当てる。
    public let modifiers: UInt8

    public init(sequence: UInt64, captureRevision: UInt64, key: Key, modifiers: UInt8) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.key = key
        self.modifiers = modifiers
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence),
              (1...ControlInput.maximumSequence).contains(captureRevision),
              modifiers <= 15 else { throw ControlInput.MessageError.invalid }
        let data = try JSONSerialization.data(withJSONObject: ["1", "keyboard.key", String(sequence), String(captureRevision),
                                                              key.rawValue, String(modifiers)],
                                              options: [.withoutEscapingSlashes])
        guard ControlInput.decode(data) == .key(self) else { throw ControlInput.MessageError.invalid }
        return data
    }
}

public struct KeyboardText: Equatable, Sendable {
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let text: String
    public let isLastChunk: Bool
    public let composition: UInt64?
    public let focus: UInt64?

    public init(sequence: UInt64, captureRevision: UInt64, text: String, isLastChunk: Bool = true, composition: UInt64? = nil,
                focus: UInt64? = nil) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.text = text
        self.isLastChunk = isLastChunk
        self.composition = composition
        self.focus = focus
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence),
              (1...ControlInput.maximumSequence).contains(captureRevision),
              Self.validText(text) else { throw ControlInput.MessageError.invalid }
        if let composition, composition == 0 || composition >= sequence { throw ControlInput.MessageError.invalid }
        if let focus, focus == 0 || focus >= (composition ?? sequence) { throw ControlInput.MessageError.invalid }
        let data = try JSONSerialization.data(withJSONObject: ["1", "keyboard.text", String(sequence), String(captureRevision),
                                                              text, isLastChunk ? "last" : "more",
                                                              String(composition ?? 0), String(focus ?? 0)],
                                              options: [.withoutEscapingSlashes])
        guard ControlInput.decode(data) == .text(self) else { throw ControlInput.MessageError.invalid }
        return data
    }

    static func validText(_ value: String) -> Bool {
        (1...512).contains(value.utf8.count) && !value.unicodeScalars.contains {
            ($0.value < 32 && $0.value != 9 && $0.value != 10) || (0x7f...0x9f).contains($0.value)
        }
    }
}

public struct KeyboardPreview: Equatable, Sendable {
    public enum MessageError: Error { case invalid }
    public let sequence: UInt64
    public let captureRevision: UInt64
    public let composition: UInt64
    public let focus: UInt64?

    public init(sequence: UInt64, captureRevision: UInt64, composition: UInt64, focus: UInt64? = nil) {
        self.sequence = sequence
        self.captureRevision = captureRevision
        self.composition = composition
        self.focus = focus
    }

    public func encode() throws -> Data {
        guard (1...ControlInput.maximumSequence).contains(sequence), composition > 0, composition <= sequence,
              (1...ControlInput.maximumSequence).contains(captureRevision) else { throw MessageError.invalid }
        if let focus, focus == 0 || focus >= composition { throw MessageError.invalid }
        return try JSONSerialization.data(withJSONObject: ["1", "keyboard.preview", String(sequence), String(captureRevision),
                                                          String(composition), String(focus ?? 0)])
    }
}
