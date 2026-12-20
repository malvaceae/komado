import Network
import KomadoCore
import LiveKitWebRTC
import XCTest
@testable import KomadoHost

private final class InputCount: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    func increment() { lock.withLock { count += 1 } }
    var value: Int { lock.withLock { count } }
}

final class HostMediaSessionTests: XCTestCase {
    func testControlInputRequiresConnectedPeer() throws {
        for allowed in [false, true] {
            let route = MediaSessionGate()
            if allowed { route.connected() }
            let inputs = InputCount(), failures = InputCount()
            let delegate = HostPeerDelegate(route: route, onControl: { _ in inputs.increment(); return true }) { reason in
                XCTAssertEqual(reason, .media)
                failures.increment()
            }
            let factory = MediaFactory.create()
            let peer = try XCTUnwrap(factory.peerConnection(with: LKRTCConfiguration(),
                constraints: LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: delegate))
            let channel = try XCTUnwrap(peer.dataChannel(forLabel: "control", configuration: LKRTCDataChannelConfiguration()))
            defer { peer.close(); delegate.close() }
            XCTAssertTrue(delegate.enableControl(revision: 1))
            let data = Data("[\"1\",\"pointer.click\",\"1\",\"1\",\"500000\",\"500000\",\"left\"]".utf8)
            delegate.dataChannel(channel, didReceiveMessageWith: LKRTCDataBuffer(data: data, isBinary: false))
            XCTAssertEqual(inputs.value, allowed ? 1 : 0)
            XCTAssertEqual(failures.value, allowed ? 0 : 1)
            if allowed {
                let clipboard = Data(#"["1","clipboard.get","2","1"]"#.utf8)
                delegate.dataChannel(channel, didReceiveMessageWith: LKRTCDataBuffer(data: clipboard, isBinary: false))
                XCTAssertEqual(inputs.value, 2)
                let later = LKRTCDataBuffer(data: Data("[\"1\",\"pointer.click\",\"3\",\"1\",\"500000\",\"500000\",\"left\"]".utf8), isBinary: false)
                route.endCapture()
                delegate.dataChannel(channel, didReceiveMessageWith: later)
                delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.failed)
                XCTAssertTrue(route.captureEnded)
                route.close()
                delegate.dataChannel(channel, didReceiveMessageWith: later)
                XCTAssertEqual(inputs.value, 2)
                XCTAssertEqual(failures.value, 0)
            }
        }
    }

    func testConnectionFailureClosesRouteAndNotifiesOnce() throws {
        let route = MediaSessionGate()
        let notified = expectation(description: "Connection failure")
        notified.assertForOverFulfill = true
        let delegate = HostPeerDelegate(route: route, onControl: nil) { reason in
            XCTAssertEqual(reason, .connection)
            notified.fulfill()
        }
        XCTAssertTrue(delegate.responds(to: NSSelectorFromString("peerConnection:didChangeConnectionState:")))
        let factory = MediaFactory.create()
        let peer = try XCTUnwrap(factory.peerConnection(with: LKRTCConfiguration(),
            constraints: LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: delegate))
        defer { peer.close(); delegate.close() }
        XCTAssertFalse(route.isAllowed)
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.connected)
        XCTAssertTrue(route.isAllowed)
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.failed)
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.failed)
        wait(for: [notified], timeout: 1)
        var forwarded = false
        route.whileConnected { forwarded = true }
        XCTAssertFalse(forwarded)
    }

    func testTemporaryDisconnectionRecoversWithoutFailure() throws {
        let route = MediaSessionGate()
        let failures = InputCount()
        let delegate = HostPeerDelegate(route: route, onControl: nil) { _ in failures.increment() }
        let factory = MediaFactory.create()
        let peer = try XCTUnwrap(factory.peerConnection(with: LKRTCConfiguration(),
            constraints: LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: delegate))
        defer { peer.close(); delegate.close() }
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.connected)
        delegate.peerConnection(peer, didChange: LKRTCIceConnectionState.disconnected)
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.disconnected)
        delegate.peerConnection(peer, didChange: LKRTCPeerConnectionState.connected)
        Thread.sleep(forTimeInterval: 6)
        XCTAssertEqual(failures.value, 0)
        XCTAssertTrue(route.isAllowed)

        let failed = expectation(description: "Disconnection outlasting the grace period")
        let waiting = HostPeerDelegate(route: MediaSessionGate(), onControl: nil) { reason in
            XCTAssertEqual(reason, .connection)
            failed.fulfill()
        }
        defer { waiting.close() }
        waiting.peerConnection(peer, didChange: LKRTCPeerConnectionState.connected)
        let started = Date()
        waiting.peerConnection(peer, didChange: LKRTCPeerConnectionState.disconnected)
        wait(for: [failed], timeout: 10)
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(started), 4.5)
    }

    func testControlChannelClosureStopsSessionOnce() throws {
        let route = MediaSessionGate()
        route.connected()
        let failures = InputCount()
        let delegate = HostPeerDelegate(route: route, onControl: nil) { reason in
            XCTAssertEqual(reason, .connection)
            failures.increment()
        }
        let factory = MediaFactory.create()
        let peer = try XCTUnwrap(factory.peerConnection(with: LKRTCConfiguration(),
            constraints: LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: delegate))
        let channel = try XCTUnwrap(peer.dataChannel(forLabel: "control", configuration: LKRTCDataChannelConfiguration()))
        defer { delegate.close(); peer.close() }
        channel.close()
        XCTAssertTrue(channel.readyState == .closing || channel.readyState == .closed)
        delegate.dataChannelDidChangeState(channel)
        delegate.dataChannelDidChangeState(channel)
        XCTAssertEqual(failures.value, 1)
        XCTAssertFalse(route.isAllowed)

        let localFailures = InputCount()
        let localDelegate = HostPeerDelegate(route: route, onControl: nil, onFailure: { _ in localFailures.increment() })
        localDelegate.close()
        localDelegate.dataChannelDidChangeState(channel)
        XCTAssertEqual(localFailures.value, 0)
    }

    @MainActor
    func testCancellationEndsWaitBeforeLateCompletion() async throws {
        let requested = expectation(description: "WebRTC callback registered")
        let finished = expectation(description: "Cancelled wait finished")
        var complete: (@Sendable (Result<Void, Error>) -> Void)?
        let waiting = Task {
            defer { finished.fulfill() }
            let _: Void = try await HostMediaSession.awaitCompletion { callback in
                complete = callback
                requested.fulfill()
            }
        }

        await fulfillment(of: [requested], timeout: 2)
        waiting.cancel()
        await fulfillment(of: [finished], timeout: 2)
        try XCTUnwrap(complete)(.success(()))

        do {
            try await waiting.value
            XCTFail("A late completion must not succeed after cancellation")
        } catch is CancellationError { }
    }

    @MainActor
    func testOfferAndSessionLifecycle() async throws {
        let route = MediaSessionGate()
        let session = try HostMediaSession(route: route, onFailure: { _ in })
        XCTAssertThrowsError(try session.announceCapture(revision: 1))
        XCTAssertFalse(session.sendClipboardResponse(ClipboardResponse(sequence: 1, result: .unavailable)))
        XCTAssertFalse(session.sendTextResult(.init(sequence: 1, status: .posted)))
        let offer = try await session.makeOffer()
        XCTAssertTrue(offer.hasPrefix("v=0\r\n"))
        XCTAssertTrue(offer.contains("m=video "))
        XCTAssertTrue(offer.contains("m=audio "))
        XCTAssertTrue(offer.contains("m=application "))
        XCTAssertTrue(offer.contains("http://www.webrtc.org/experiments/rtp-hdrext/playout-delay"))
        let lines = offer.split(whereSeparator: \.isNewline)
        let streams = lines
            .filter { $0.hasPrefix("a=msid:") }
            .compactMap { $0.split(separator: " ").first }
        XCTAssertEqual(Set(streams).count, 2)
        let video = try XCTUnwrap(lines.first { $0.hasPrefix("m=video ") })
        let firstCodec = try XCTUnwrap(video.split(separator: " ").dropFirst(3).first)
        XCTAssertTrue(offer.contains("a=rtpmap:\(firstCodec) AV1/90000"))
        XCTAssertTrue(offer.contains(" VP9/90000"))
        XCTAssertTrue(offer.contains(" VP8/90000"))
        XCTAssertTrue(offer.contains(" H264/90000"))
        do {
            _ = try await session.makeOffer()
            XCTFail("A second offer must be rejected")
        } catch { }
        session.close()
        XCTAssertFalse(session.sendTextResult(.init(sequence: 1, status: .posted)))
        session.close()
        do {
            try await session.applyAnswer("v=0\r\n")
            XCTFail("A closed session must reject an answer")
        } catch { }
    }
}
