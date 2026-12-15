import Foundation
import KomadoCore

extension ControlInput {
    var pointer: PointerInput? {
        if case let .pointer(input) = self { return input }
        return nil
    }

    var isKey: Bool {
        if case .key = self { return true }
        return false
    }

    var needsTextField: Bool {
        switch self {
        case .text, .preview: true
        default: false
        }
    }
}

final class ControlInputGate: @unchecked Sendable {
    private let lock = NSLock()
    private var revision: UInt64?
    private var sequence: UInt64 = 0
    private var closed = false

    func enable(revision: UInt64) -> Bool {
        lock.withLock {
            guard !closed, self.revision == nil, (1...ControlInput.maximumSequence).contains(revision) else { return false }
            self.revision = revision
            return true
        }
    }

    func accept(_ data: Data, binary: Bool) -> ControlInput? {
        guard !binary, let input = ControlInput.decode(data) else { return nil }
        return lock.withLock {
            guard !closed, revision == input.captureRevision, input.sequence > sequence else { return nil }
            sequence = input.sequence
            return input
        }
    }

    func close() { lock.withLock { closed = true } }
}
