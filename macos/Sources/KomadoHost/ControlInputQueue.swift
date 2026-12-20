import Foundation
import KomadoCore

// 処理が追いつかない間に届いた操作を保持する。ポインターの移動は最後の位置だけが意味を持つため、続けて届いたものは置き換える。
final class ControlInputQueue: @unchecked Sendable {
    static let capacity = 256
    private let lock = NSLock()
    private var items: [ControlInput] = []
    private var head = 0
    private var waiter: CheckedContinuation<ControlInput?, Never>?
    private var finished = false

    // 上限を超えた場合は、操作を落とさずに共有を終えられるようfalseを返す。
    func push(_ input: ControlInput) -> Bool {
        enum Outcome { case stored, overflow, deliver(CheckedContinuation<ControlInput?, Never>) }
        let outcome: Outcome = lock.withLock {
            if finished { return .stored }
            if let waiter {
                self.waiter = nil
                return .deliver(waiter)
            }
            if input.isPointerMove, items.count > head, items[items.count - 1].isPointerMove {
                items[items.count - 1] = input
                return .stored
            }
            guard items.count - head < Self.capacity else { return .overflow }
            items.append(input)
            return .stored
        }
        switch outcome {
        case .stored: return true
        case .overflow: return false
        case let .deliver(waiter):
            waiter.resume(returning: input)
            return true
        }
    }

    func next() async -> ControlInput? {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let value: ControlInput?? = lock.withLock {
                    if head < items.count {
                        let input = items[head]
                        head += 1
                        if head > 64, head * 2 > items.count {
                            items.removeFirst(head)
                            head = 0
                        }
                        return .some(input)
                    }
                    if finished { return .some(nil) }
                    waiter = continuation
                    return nil
                }
                if let value { continuation.resume(returning: value) }
            }
        } onCancel: {
            finish()
        }
    }

    func finish() {
        let waiting = lock.withLock {
            finished = true
            items.removeAll()
            head = 0
            let waiting = waiter
            waiter = nil
            return waiting
        }
        waiting?.resume(returning: nil)
    }
}

private extension ControlInput {
    var isPointerMove: Bool { pointer?.action == .move }
}
