import XCTest
@testable import KomadoHost

final class MediaSessionGateTests: XCTestCase {
    func testWaitAcceptsAlreadyConnectedPeer() async throws {
        let gate = MediaSessionGate()
        gate.connected()
        try await gate.waitUntilConnected()
        try await gate.waitUntilConnected()
    }

    func testWaitEndsWhenSessionCloses() async {
        let gate = MediaSessionGate()
        let waiting = Task { try await gate.waitUntilConnected() }
        gate.close()
        do {
            try await waiting.value
            XCTFail("A closed session must not start capture")
        } catch { }
    }

    func testCancelledWaitDoesNotStartCapture() async {
        let gate = MediaSessionGate()
        let waiting = Task { try await gate.waitUntilConnected() }
        waiting.cancel()
        do {
            try await waiting.value
            XCTFail("A cancelled session must not start capture")
        } catch { }
        gate.close()
    }

    func testFramesRequireConnectionAndCloseIsFinal() {
        let gate = MediaSessionGate()
        var frames = 0
        gate.whileConnected { frames += 1 }
        XCTAssertEqual(frames, 0)
        gate.connected()
        gate.whileConnected { frames += 1 }
        XCTAssertEqual(frames, 1)
        gate.close()
        gate.connected()
        gate.whileConnected { frames += 1 }
        XCTAssertEqual(frames, 1)
    }

    func testDeliveryResultDistinguishesRejectedInputFromEndedCapture() {
        let gate = MediaSessionGate()
        XCTAssertNil(gate.whileConnected { true })
        gate.connected()
        XCTAssertEqual(gate.whileConnected { true }, true)
        XCTAssertEqual(gate.whileConnected { false }, false)
        gate.endCapture()
        XCTAssertNil(gate.whileConnected { false })
    }

    func testOnlyTheFirstFailureDuringConnectionOrSharingClosesTheSession() {
        for connected in [false, true] {
            let gate = MediaSessionGate()
            if connected { gate.connected() }
            XCTAssertTrue(gate.failIfActive())
            XCTAssertFalse(gate.failIfActive())
            gate.connected()
            XCTAssertFalse(gate.isAllowed)
        }
    }

    func testEndingCaptureStopsDeliveryWhilePeerWaitsForSwitch() {
        let gate = MediaSessionGate()
        gate.connected()
        gate.endCapture()
        XCTAssertFalse(gate.failIfActive())
        XCTAssertTrue(gate.captureEnded)
        XCTAssertFalse(gate.isAllowed)
        gate.connected()
        gate.whileConnected { XCTFail("Ended capture must not deliver frames or input") }
        gate.close()
        XCTAssertFalse(gate.failIfActive())
        gate.endCapture()
        XCTAssertFalse(gate.captureEnded)
    }
}
