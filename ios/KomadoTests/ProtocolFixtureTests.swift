import CoreImage
import CoreImage.CIFilterBuiltins
import Foundation
import KomadoProtocol
import UIKit
import XCTest
@testable import Komado

final class ProtocolFixtureTests: XCTestCase {
    private func loadFixture(_ name: String) throws -> [String: [String]] {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let data = try Data(contentsOf: root.appendingPathComponent("protocol/fixtures/\(name).json"))
        return try JSONDecoder().decode([String: [String]].self, from: data)
    }

    func testPairingInvitations() throws {
        let fixture = try loadFixture("pairing-invitations")
        for value in try XCTUnwrap(fixture["valid"]) {
            let invitation = try PairingInvitation.decode(Data(value.utf8))
            XCTAssertEqual(try PairingInvitation.decode(invitation.encode()), invitation)
        }
        for value in try XCTUnwrap(fixture["invalid"]) {
            XCTAssertThrowsError(try PairingInvitation.decode(Data(value.utf8)))
        }
    }

    func testPointerMessagesMatchSharedFixtures() throws {
        for name in ["pointer-click", "pointer-drag", "pointer-move", "pointer-scroll"] {
            let fixture = try loadFixture(name)
            for value in try XCTUnwrap(fixture["valid"]) {
                let data = Data(value.utf8)
                guard case let .pointer(input) = ControlInput.decode(data) else {
                    XCTFail(name)
                    continue
                }
                XCTAssertEqual(try input.encode(), data, name)
            }
            for value in try XCTUnwrap(fixture["invalid"]) {
                XCTAssertNil(ControlInput.decode(Data(value.utf8)), name)
            }
        }
    }

    func testHexRoundTrip() {
        let data = Data((0..<32).map { UInt8($0) })
        XCTAssertEqual(Hex.data(Hex.string(data)), data)
    }

    func testBonjourMatchesMacAdvertisementIgnoringCase() {
        let fingerprint = String(repeating: "ABCD0123", count: 8)
        let name = "Komado-" + String(repeating: "abcd0123", count: 5)
        XCTAssertTrue(HostBrowser.matches(name, fingerprint: fingerprint))
        XCTAssertTrue(HostBrowser.matches(name.uppercased(), fingerprint: fingerprint.lowercased()))
        XCTAssertFalse(HostBrowser.matches(name.dropLast() + "4", fingerprint: fingerprint))
        XCTAssertFalse(HostBrowser.matches(name + " (2)", fingerprint: fingerprint))
    }

    func testMediaAnswerSentOnlyOnceAfterBothCompletions() {
        var descriptionFirst = MediaAnswerState.preparing
        XCTAssertFalse(descriptionFirst.shouldSend(localDescriptionSet: true, gatheringComplete: false))
        XCTAssertTrue(descriptionFirst.shouldSend(localDescriptionSet: false, gatheringComplete: true))
        XCTAssertFalse(descriptionFirst.shouldSend(localDescriptionSet: false, gatheringComplete: true))

        var candidatesFirst = MediaAnswerState.preparing
        XCTAssertFalse(candidatesFirst.shouldSend(localDescriptionSet: false, gatheringComplete: true))
        XCTAssertTrue(candidatesFirst.shouldSend(localDescriptionSet: true, gatheringComplete: true))
        XCTAssertFalse(candidatesFirst.shouldSend(localDescriptionSet: true, gatheringComplete: true))
        XCTAssertFalse(candidatesFirst.shouldSend(localDescriptionSet: false, gatheringComplete: true))
    }

    func testMediaCanStopBeforeSendingAnswer() throws {
        var state = HostConnection.MediaState.expectingOffer
        XCTAssertEqual(try state.receiveOffer(.offer("sdp")), "sdp")
        XCTAssertThrowsError(try state.stopRequest(refresh: true))
        XCTAssertEqual(state, .offerReceived)
        XCTAssertEqual(try state.stopRequest(refresh: false), .stopMedia)
        XCTAssertEqual(state, .stopping)
        XCTAssertThrowsError(try state.stopRequest(refresh: false))
    }

    func testCancellingOfferWaitsForStopAfterLateReply() throws {
        for reply in [SignalMessage.offer("sdp"), .targetUnavailable, .catalogUnavailable, .captureFailed] {
            var state = HostConnection.MediaState.cancellingOffer
            XCTAssertNil(try state.receiveOffer(reply))
            XCTAssertEqual(state, .cancellingOffer)
            XCTAssertThrowsError(try state.receiveOffer(.mediaStopped)) { error in
                guard case HostConnectionError.offerCancelled = error else { return XCTFail("停止の応答を処理できませんでした。") }
            }
            XCTAssertEqual(state, .idle)
        }
    }

    func testDiagnosticsOmitDetailsOfNestedErrors() {
        let error = NSError(domain: "example.invalid", code: 42,
                            userInfo: [NSLocalizedDescriptionKey: "非公開の詳細"])
        let description = Diagnostics.describe(HostConnectionError.pairingConnectionUnavailable(error))
        XCTAssertEqual(description, "HostConnectionError.pairingConnectionUnavailable < NSError(42)")
        XCTAssertEqual(Diagnostics.describe(HostConnectionError.unexpectedMessage), "HostConnectionError.unexpectedMessage")
    }

    func testPhotoQRDecoderReadsPairingInvitation() throws {
        let invitation = try PairingInvitation(name: "Mac", host: "127.0.0.1", port: 48365,
                                               fingerprint: String(repeating: "A", count: 64),
                                               token: String(repeating: "B", count: 64)).encode()
        let filter = CIFilter.qrCodeGenerator()
        filter.message = invitation
        filter.correctionLevel = "M"
        let scaled = try XCTUnwrap(filter.outputImage).transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        let padded = scaled.transformed(by: CGAffineTransform(translationX: 32, y: 32))
        let bounds = padded.extent.insetBy(dx: -32, dy: -32)
        let image = padded.composited(over: CIImage(color: .white).cropped(to: bounds))
        let cgImage = try XCTUnwrap(CIContext().createCGImage(image, from: bounds))
        XCTAssertEqual(PairingQRDecoder.payload(from: UIImage(cgImage: cgImage)), invitation)
    }

    func testVideoPointerMappingIgnoresLetterbox() {
        let view = CGSize(width: 400, height: 800)
        let video = CGSize(width: 1600, height: 1000)
        XCTAssertNil(VideoPointerMapping.normalize(CGPoint(x: 200, y: 20), view: view, video: video, scale: 1, offset: .zero))
        let center = VideoPointerMapping.normalize(CGPoint(x: 200, y: 400), view: view, video: video, scale: 1, offset: .zero)
        XCTAssertEqual(center?.x ?? -1, 0.5, accuracy: 0.001)
        XCTAssertEqual(center?.y ?? -1, 0.5, accuracy: 0.001)
        let projected = VideoPointerMapping.project(CGPoint(x: 0.5, y: 0.5), view: view, video: video, scale: 1, offset: .zero)
        XCTAssertEqual(projected?.x ?? -1, 200, accuracy: 0.001)
        XCTAssertEqual(projected?.y ?? -1, 400, accuracy: 0.001)
        let clamped = VideoPointerMapping.clamp(CGSize(width: 800, height: -400), view: view, video: video, scale: 4)
        XCTAssertEqual(clamped.width, 600, accuracy: 0.001)
        XCTAssertEqual(clamped.height, -100, accuracy: 0.001)
    }

    func testHostStoreKeepsValidRecordsWhenOneEntryIsDamaged() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let store = HostStore(directory: directory)
        let host = HostRecord(id: UUID(), name: "Mac", endpoint: HostEndpoint(address: "127.0.0.1", port: 48365),
                              deviceID: UUID(), fingerprint: String(repeating: "A", count: 64),
                              keyAlias: "me.mallows.komado.test", lastConnectedAt: nil, lastConnectedEndpoint: nil, pending: false)
        XCTAssertTrue(store.save(HostRecords(hosts: [host], pending: nil, damaged: false)))
        let url = directory.appendingPathComponent("hosts.json")
        var array = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [Any])
        array.append(["name": "broken"])
        try JSONSerialization.data(withJSONObject: array).write(to: url)
        let loaded = store.snapshot()
        XCTAssertEqual(loaded.hosts.map(\.id), [host.id])
        XCTAssertFalse(loaded.damaged)
        XCTAssertEqual(loaded.invalid.count, 1)
        store.recordConnection(host, endpoint: HostEndpoint(address: "10.0.0.2", port: 48365), at: Date(timeIntervalSince1970: 1_700_000_000))
        let connected = try XCTUnwrap(store.snapshot().hosts.first)
        XCTAssertEqual(connected.lastConnectedEndpoint, HostEndpoint(address: "10.0.0.2", port: 48365))
        XCTAssertEqual(connected.lastConnectedAt, Date(timeIntervalSince1970: 1_700_000_000))
    }

    func testClipboardContentRejectsConcealedTypes() {
        let pasteboard = UIPasteboard.withUniqueName()
        pasteboard.string = "secret"
        XCTAssertTrue(ClipboardContent.automaticAllowed(pasteboard))
        pasteboard.items = [["public.utf8-plain-text": "secret", "org.nspasteboard.ConcealedType": "1"]]
        XCTAssertFalse(ClipboardContent.automaticAllowed(pasteboard))
    }

    func testManualClipboardKeepsTextCopiedOnThisDevice() {
        XCTAssertEqual(ManualClipboard.step(after: .receive, result: .text("Mac"), localUnchanged: true), .write("Mac"))
        XCTAssertEqual(ManualClipboard.step(after: .receive, result: .text("Mac"), localUnchanged: false),
                       .fail(ManualClipboard.localChangedMessage))
        XCTAssertEqual(ManualClipboard.step(after: .send, result: .ready, localUnchanged: true), .sendText)
        XCTAssertEqual(ManualClipboard.step(after: .send, result: .ready, localUnchanged: false),
                       .fail(ManualClipboard.localChangedMessage))
        XCTAssertEqual(ManualClipboard.step(after: .send, result: .ok, localUnchanged: false), .finish("Macにコピーしました"))
    }

    func testManualClipboardReportsMacRefusal() {
        for action in [ManualClipboard.Action.send, .receive] {
            XCTAssertEqual(ManualClipboard.step(after: action, result: .unavailable, localUnchanged: true),
                           .fail(ManualClipboard.unavailableMessage))
            XCTAssertEqual(ManualClipboard.step(after: action, result: .concealed, localUnchanged: true),
                           .fail("Macでパスワードなどの機密として扱われている内容のため、コピーしませんでした。"))
            XCTAssertEqual(ManualClipboard.step(after: action, result: .changed, localUnchanged: true),
                           .fail("Macで新しくコピーされた内容は上書きしませんでした。"))
            XCTAssertEqual(ManualClipboard.step(after: action, result: .busy, localUnchanged: true),
                           .fail("操作中です。もう一度お試しください。"))
        }
        XCTAssertNil(ManualClipboard.step(after: .receive, result: .ok, localUnchanged: true))
        XCTAssertNil(ManualClipboard.step(after: .send, result: .text("Mac"), localUnchanged: true))
    }

    func testCommittedTextSplitsLongInput() {
        var sequence: UInt64 = 0
        let text = String(repeating: "あ", count: 200)
        let messages = CommittedText.messages(text, captureRevision: 1, composition: nil, focus: nil) {
            sequence += 1
            return sequence
        }
        XCTAssertEqual(messages?.count, 2)
        XCTAssertEqual(messages?.first?.isLastChunk, false)
        XCTAssertEqual(messages?.last?.isLastChunk, true)
    }

    @MainActor func testHardwareShortcutUsesUnmodifiedKey() {
        XCTAssertEqual(HardwareKeyMapper.key(forCommand: "3"), .digit3)
        XCTAssertEqual(HardwareKeyMapper.key(forCommand: "c"), .c)
        XCTAssertEqual(HardwareKeyMapper.key(forCommand: "/"), .slash)
        XCTAssertEqual(HardwareKeyMapper.key(forCommand: "\t"), .tab)
        XCTAssertEqual(HardwareKeyMapper.key(forCommand: UIKeyCommand.inputEscape), .escape)
    }
}
