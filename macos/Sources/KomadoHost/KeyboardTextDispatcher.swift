import ApplicationServices
import CoreGraphics
import KomadoCore

@MainActor
final class KeyboardTextDispatcher {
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
    func send(_ input: KeyboardText, captureRevision: UInt64, sessionAllowed: Bool) -> Bool {
        guard !closed, sessionAllowed, trusted(), input.sequence > sequence,
              input.captureRevision == captureRevision, (try? input.encode()) != nil,
              let source = CGEventSource(stateID: .hidSystemState),
              let down = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: true),
              let up = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: false) else { return false }
        let codeUnits = Array(input.text.utf16)
        codeUnits.withUnsafeBufferPointer { buffer in
            down.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress)
            up.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress)
        }
        down.flags = []
        up.flags = []
        guard trusted(), !closed else { return false }
        sequence = input.sequence
        post(down)
        post(up)
        return true
    }

    func close() { closed = true }
}

enum KeyboardTextBatch {
    case idle
    case sending(window: AXUIElement, field: AXUIElement)
    case discarding

    mutating func accepts(_ input: KeyboardText, window: AXUIElement, field: AXUIElement?) -> Bool {
        let allowed: Bool
        switch self {
        case .idle:
            allowed = input.isLastChunk || field != nil
        case let .sending(originalWindow, originalField):
            allowed = CFEqual(window, originalWindow) && field.map { CFEqual($0, originalField) } == true
        case .discarding:
            allowed = false
        }
        if input.isLastChunk { self = .idle }
        else if allowed, let field { self = .sending(window: window, field: field) }
        else { self = .discarding }
        return allowed
    }
}
