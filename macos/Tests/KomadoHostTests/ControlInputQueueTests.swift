import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class ControlInputQueueTests: XCTestCase {
    private func pointer(_ sequence: UInt64, _ action: PointerInput.Action) -> ControlInput {
        .pointer(PointerInput(sequence: sequence, captureRevision: 1, x: UInt32(sequence), y: 0, action: action))
    }

    func testKeepsOrderAndOnlyTheLatestOfConsecutiveMoves() async {
        let queue = ControlInputQueue()
        let inputs = [pointer(1, .move), pointer(2, .move), pointer(3, .click(.left)), pointer(4, .move),
                      pointer(5, .drag(.begin)), pointer(6, .drag(.move)), pointer(7, .drag(.move)), pointer(8, .move), pointer(9, .move)]
        for input in inputs { XCTAssertTrue(queue.push(input)) }
        var received: [UInt64] = []
        for _ in 0..<7 { if let input = await queue.next() { received.append(input.sequence) } }
        XCTAssertEqual(received, [2, 3, 4, 5, 6, 7, 9])
    }

    func testRefusesInputBeyondTheCapacityInsteadOfDroppingIt() {
        let queue = ControlInputQueue()
        for sequence in 1..<UInt64(ControlInputQueue.capacity) { XCTAssertTrue(queue.push(pointer(sequence, .click(.left)))) }
        XCTAssertTrue(queue.push(pointer(1_000, .move)))
        XCTAssertTrue(queue.push(pointer(1_001, .move)))
        XCTAssertFalse(queue.push(pointer(1_002, .click(.right))))
        XCTAssertFalse(queue.push(pointer(1_003, .drag(.move))))
    }

    func testWaitingConsumerReceivesTheNextInputAndEndsWhenFinished() async {
        let queue = ControlInputQueue()
        let waiting = Task { await queue.next() }
        try? await Task.sleep(for: .milliseconds(50))
        XCTAssertTrue(queue.push(pointer(1, .click(.left))))
        let first = await waiting.value
        XCTAssertEqual(first?.sequence, 1)
        let ending = Task { await queue.next() }
        try? await Task.sleep(for: .milliseconds(50))
        queue.finish()
        let ended = await ending.value
        XCTAssertNil(ended)
        XCTAssertTrue(queue.push(pointer(2, .click(.left))))
        let afterFinish = await queue.next()
        XCTAssertNil(afterFinish)
    }

    func testCancellingTheConsumerEndsTheWait() async {
        let queue = ControlInputQueue()
        let waiting = Task { await queue.next() }
        try? await Task.sleep(for: .milliseconds(50))
        waiting.cancel()
        let value = await waiting.value
        XCTAssertNil(value)
    }
}
