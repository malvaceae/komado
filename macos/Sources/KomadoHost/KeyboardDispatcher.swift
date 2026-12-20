import ApplicationServices
import Carbon.HIToolbox
import CoreGraphics
import KomadoCore

@MainActor
final class KeyboardDispatcher {
    private let trusted: () -> Bool
    private let post: (CGEvent) -> Void
    private var sequence: UInt64 = 0
    private var closed = false

    init(trusted: @escaping () -> Bool = { AXIsProcessTrusted() },
         post: @escaping (CGEvent) -> Void = { $0.post(tap: .cghidEventTap) }) {
        self.trusted = trusted
        self.post = post
    }

    @discardableResult
    func send(_ input: KeyboardKey, captureRevision: UInt64, post: ((CGEvent) -> Void)? = nil) -> Bool {
        guard input.captureRevision == captureRevision else { return false }
        // macOSのシステムショートカットは矢印キー固有のフラグも照合する。
        var flags: CGEventFlags = switch input.key {
        case .left, .right, .up, .down: [.maskNumericPad, .maskSecondaryFn]
        case .keypadenter: [.maskNumericPad]
        default: []
        }
        flags.formUnion(CGEventFlags(modifiers: input.modifiers))
        return sendPair(sequence: input.sequence, code: Self.keyCode(input.key), flags: flags, post: post ?? self.post)
    }

    @discardableResult
    func send(_ input: KeyboardText, captureRevision: UInt64) -> Bool {
        guard input.captureRevision == captureRevision else { return false }
        return sendPair(sequence: input.sequence, code: 0, flags: [], text: input.text, post: post)
    }

    private func sendPair(sequence: UInt64, code: CGKeyCode, flags: CGEventFlags,
                          text: String? = nil, post: (CGEvent) -> Void) -> Bool {
        guard !closed, sequence > self.sequence, let source = CGEventSource(stateID: .hidSystemState),
              let down = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: true),
              let up = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: false) else { return false }
        if let text {
            Array(text.utf16).withUnsafeBufferPointer { buffer in
                down.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress)
                up.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress)
            }
        }
        down.flags = flags
        // HIDへ送ると、キーを離した時点の修飾キーが次のマウス操作にも引き継がれる。
        up.flags = flags.intersection([.maskNumericPad, .maskSecondaryFn])
        guard trusted(), !closed else { return false }
        self.sequence = sequence
        post(down)
        post(up)
        return true
    }

    func close() { closed = true }

    private static func keyCode(_ key: KeyboardKey.Key) -> CGKeyCode {
        let code: Int = switch key {
        case .backspace: kVK_Delete
        case .delete: kVK_ForwardDelete
        case .enter: kVK_Return
        case .keypadenter: kVK_ANSI_KeypadEnter
        case .tab: kVK_Tab
        case .escape: kVK_Escape
        case .left: kVK_LeftArrow
        case .right: kVK_RightArrow
        case .up: kVK_UpArrow
        case .down: kVK_DownArrow
        case .home: kVK_Home
        case .end: kVK_End
        case .pageup: kVK_PageUp
        case .pagedown: kVK_PageDown
        case .comma: kVK_ANSI_Comma
        case .period: kVK_ANSI_Period
        case .slash: kVK_ANSI_Slash
        case .space: kVK_Space
        case .minus: kVK_ANSI_Minus
        case .equal: kVK_ANSI_Equal
        case .leftbracket: kVK_ANSI_LeftBracket
        case .rightbracket: kVK_ANSI_RightBracket
        case .backslash: kVK_ANSI_Backslash
        case .semicolon: kVK_ANSI_Semicolon
        case .apostrophe: kVK_ANSI_Quote
        case .grave: kVK_ANSI_Grave
        case .a: kVK_ANSI_A
        case .b: kVK_ANSI_B
        case .c: kVK_ANSI_C
        case .d: kVK_ANSI_D
        case .e: kVK_ANSI_E
        case .f: kVK_ANSI_F
        case .g: kVK_ANSI_G
        case .h: kVK_ANSI_H
        case .i: kVK_ANSI_I
        case .j: kVK_ANSI_J
        case .k: kVK_ANSI_K
        case .l: kVK_ANSI_L
        case .m: kVK_ANSI_M
        case .n: kVK_ANSI_N
        case .o: kVK_ANSI_O
        case .p: kVK_ANSI_P
        case .q: kVK_ANSI_Q
        case .r: kVK_ANSI_R
        case .s: kVK_ANSI_S
        case .t: kVK_ANSI_T
        case .u: kVK_ANSI_U
        case .v: kVK_ANSI_V
        case .w: kVK_ANSI_W
        case .x: kVK_ANSI_X
        case .y: kVK_ANSI_Y
        case .z: kVK_ANSI_Z
        case .digit0: kVK_ANSI_0
        case .digit1: kVK_ANSI_1
        case .digit2: kVK_ANSI_2
        case .digit3: kVK_ANSI_3
        case .digit4: kVK_ANSI_4
        case .digit5: kVK_ANSI_5
        case .digit6: kVK_ANSI_6
        case .digit7: kVK_ANSI_7
        case .digit8: kVK_ANSI_8
        case .digit9: kVK_ANSI_9
        case .f1: kVK_F1
        case .f2: kVK_F2
        case .f3: kVK_F3
        case .f4: kVK_F4
        case .f5: kVK_F5
        case .f6: kVK_F6
        case .f7: kVK_F7
        case .f8: kVK_F8
        case .f9: kVK_F9
        case .f10: kVK_F10
        case .f11: kVK_F11
        case .f12: kVK_F12
        }
        return CGKeyCode(code)
    }
}

struct ConfirmedKeyboardFocus {
    let sequence: UInt64
    let field: ControlSurface.Field

    func matches(_ reference: UInt64, window: AXUIElement, element: AXUIElement?) -> Bool {
        sequence == reference && field.window == window && field.element == element
    }
}

enum KeyboardTextBatch {
    case idle
    case composing(UInt64, window: AXUIElement, field: AXUIElement)
    case sending(UInt64?, window: AXUIElement, field: AXUIElement)
    case discarding

    mutating func track(_ preview: KeyboardPreview, window: AXUIElement, field: AXUIElement) -> Bool {
        switch self {
        case .sending, .discarding: return false
        case .idle, .composing: break
        }
        if preview.sequence == preview.composition {
            self = .composing(preview.composition, window: window, field: field)
            return true
        }
        guard case let .composing(start, originalWindow, originalField) = self, start == preview.composition else { return false }
        guard CFEqual(window, originalWindow), CFEqual(field, originalField) else {
            self = .idle
            return false
        }
        return true
    }

    mutating func reject(_ input: KeyboardText) {
        if case let .composing(start, _, _) = self, let previous = input.composition, previous < start { return }
        self = input.isLastChunk ? .idle : .discarding
    }

    mutating func accepts(_ input: KeyboardText, window: AXUIElement, field: AXUIElement?) -> Bool {
        let allowed: Bool
        switch self {
        case .idle:
            allowed = input.composition == nil && (input.isLastChunk || field != nil)
        case let .composing(start, originalWindow, originalField):
            // 変換を取り消した直後の直接入力には、直前の変換先を引き継がない。
            if let composition = input.composition {
                guard composition >= start else { return false }
                allowed = composition == start && CFEqual(window, originalWindow) && field == originalField
            } else {
                allowed = input.isLastChunk || field != nil
            }
        case let .sending(composition, originalWindow, originalField):
            allowed = input.composition == composition && CFEqual(window, originalWindow) && field == originalField
        case .discarding:
            allowed = false
        }
        if input.isLastChunk { self = .idle }
        else if allowed, let field { self = .sending(input.composition, window: window, field: field) }
        else { self = .discarding }
        return allowed
    }
}

extension CGEventFlags {
    init(modifiers: UInt8) {
        self = []
        if modifiers & 1 != 0 { insert(.maskCommand) }
        if modifiers & 2 != 0 { insert(.maskAlternate) }
        if modifiers & 4 != 0 { insert(.maskControl) }
        if modifiers & 8 != 0 { insert(.maskShift) }
    }
}
