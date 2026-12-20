import Foundation
import KomadoCore

extension ControlInput {
    var pointer: PointerInput? {
        if case let .pointer(input) = self { return input }
        return nil
    }

    var requestsKeyboardFocus: Bool {
        switch self {
        case let .pointer(pointer):
            if case .click(.left, _) = pointer.action { return true }
            return false
        case let .key(key): return key.key == .tab && (key.modifiers == 0 || key.modifiers == 8)
        default: return false
        }
    }
}

final class ControlInputGate: @unchecked Sendable {
    private let lock = NSLock()
    private var revision: UInt64?
    private var pointerRevision: UInt64 = 0
    private var sequence: UInt64 = 0
    private var closed = false

    func enable(revision: UInt64) -> Bool {
        lock.withLock {
            guard !closed, self.revision == nil, (1...ControlInput.maximumSequence).contains(revision) else { return false }
            self.revision = revision
            pointerRevision = revision
            return true
        }
    }

    func advancePointer(to next: UInt64) -> Bool {
        lock.withLock {
            guard !closed, revision != nil, next > pointerRevision, next <= ControlInput.maximumSequence else { return false }
            pointerRevision = next
            return true
        }
    }

    func accept(_ data: Data, binary: Bool) -> ControlInput? {
        guard !binary, let input = ControlInput.decode(data) else { return nil }
        return lock.withLock {
            guard !closed, let revision, input.sequence > sequence else { return nil }
            // 更新通知と行き違った操作は通信エラーにせず、配送直前に収録中の座標と照合する。
            let latest = input.pointer == nil ? revision : pointerRevision
            guard (revision...latest).contains(input.captureRevision) else { return nil }
            sequence = input.sequence
            return input
        }
    }

    func close() { lock.withLock { closed = true } }
}
