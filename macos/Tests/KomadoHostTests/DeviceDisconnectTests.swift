import AppKit
import CryptoKit
import Foundation
import Network
import Security
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class DeviceDisconnectTests: XCTestCase {
    @MainActor func testDisconnectKeepsListeningAndRejectsAutomaticResume() async throws {
        try await checkDisconnect(notice: nil)
    }

    @MainActor func testStopListeningNotifiesAuthenticatedDeviceAndRejectsAutomaticResume() async throws {
        try await checkDisconnect(notice: nil, stopListening: true)
    }

    @MainActor func testScreenRecordingPermissionNoticeAndDeniedResume() async throws {
        try await checkDisconnect(notice: .permissionRequired(.screenRecording))
    }

    @MainActor func testClipboardPermissionResumesOnlyForTheSameSharingSession() async throws {
        try await withHost { host in
            let id = UUID()
            let first = try await host.connect(sharingID: id)
            host.model.allowClipboardSharing = true
            host.model.allowClipboardAutomatic = true
            first.close()
            try await host.waitForDisconnect()

            let resumed = try await host.connect(sharingID: id)
            XCTAssertFalse(host.model.allowClipboardSharing)
            try await resumed.requestResume(.resumeAllowed)
            XCTAssertTrue(host.model.allowClipboardSharing)
            XCTAssertTrue(host.model.allowClipboardAutomatic)
            host.model.allowClipboardAutomatic = false
            resumed.close()
            try await host.waitForDisconnect()

            let manual = try await host.connect(sharingID: id)
            try await manual.requestResume(.resumeAllowed)
            XCTAssertTrue(host.model.allowClipboardSharing)
            XCTAssertFalse(host.model.allowClipboardAutomatic)
            manual.close()
            try await host.waitForDisconnect()

            let fresh = try await host.connect()
            defer { fresh.close() }
            try await fresh.requestResume(.resumeAllowed)
            XCTAssertFalse(host.model.allowClipboardSharing)
            XCTAssertFalse(host.model.allowClipboardAutomatic)
        }
    }

    @MainActor func testLockWhileDisconnectedClearsClipboardPermission() async throws {
        try await withHost { host in
            let id = UUID()
            let first = try await host.connect(sharingID: id)
            host.model.allowClipboardSharing = true
            host.model.allowClipboardAutomatic = true
            first.close()
            try await host.waitForDisconnect()
            NotificationCenter.default.post(name: .NSApplicationProtectedDataWillBecomeUnavailable, object: nil)
            let resumed = try await host.connect(sharingID: id)
            defer { resumed.close() }
            try await resumed.requestResume(.resumeAllowed)
            XCTAssertFalse(host.model.allowClipboardSharing)
            XCTAssertFalse(host.model.allowClipboardAutomatic)
        }
    }

    @MainActor func testDevicePreferencesApplyToEveryConnectionOfThatDevice() async throws {
        try await withHost { host in
            let model = host.model, id = host.device.id
            model.setSharingPreferences(.init(audio: true, clipboard: true, clipboardAutomatic: true), for: id)
            let first = try await host.connect()
            XCTAssertTrue(model.allowAudioSharing)
            XCTAssertTrue(model.allowClipboardSharing)
            XCTAssertTrue(model.allowClipboardAutomatic)

            model.setSharingPreferences(.init(audio: true, clipboard: false, clipboardAutomatic: true), for: id)
            XCTAssertEqual(model.sharingPreferences(for: id), .init(audio: true, clipboard: false, clipboardAutomatic: false))
            XCTAssertTrue(model.allowAudioSharing)
            XCTAssertFalse(model.allowClipboardSharing)
            XCTAssertFalse(model.allowClipboardAutomatic)
            model.setSharingPreferences(.init(audio: false, clipboard: true, clipboardAutomatic: false), for: id)
            XCTAssertFalse(model.allowAudioSharing)
            XCTAssertTrue(model.allowClipboardSharing)
            first.close()
            try await host.waitForDisconnect()

            let second = try await host.connect()
            defer { second.close() }
            XCTAssertFalse(model.allowAudioSharing)
            XCTAssertTrue(model.allowClipboardSharing)
            XCTAssertFalse(model.allowClipboardAutomatic)

            let other = PairedDevice(id: UUID(), name: host.device.name,
                                     publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
            model.setSharingPreferences(.init(audio: true, clipboard: true, clipboardAutomatic: true), for: other.id)
            XCTAssertFalse(model.allowAudioSharing)
            XCTAssertFalse(model.allowClipboardAutomatic)
        }
    }

    @MainActor func testAnotherDeviceCannotUseTheSameSharingID() async throws {
        try await withHost { host in
            let id = UUID()
            let first = try await host.connect(sharingID: id)
            host.model.allowClipboardSharing = true
            host.model.allowClipboardAutomatic = true
            first.close()
            try await host.waitForDisconnect()

            let key = P256.Signing.PrivateKey()
            let device = PairedDevice(id: UUID(), name: host.device.name, publicKeyDER: key.publicKey.derRepresentation)
            try host.registry.add(device)
            let other = Host(model: host.model, registry: host.registry, settings: host.settings, device: device,
                             key: key, fingerprint: host.fingerprint)
            let second = try await other.connect(sharingID: id)
            try await second.requestResume(.resumeDenied)
            XCTAssertFalse(host.model.allowClipboardSharing)
            XCTAssertFalse(host.model.allowClipboardAutomatic)
            second.close()
            try await host.waitForDisconnect()

            let original = try await host.connect(sharingID: id)
            defer { original.close() }
            try await original.requestResume(.resumeAllowed)
            XCTAssertFalse(host.model.allowClipboardSharing)
            XCTAssertFalse(host.model.allowClipboardAutomatic)
        }
    }

    @MainActor private func checkDisconnect(notice: SignalMessage?, stopListening: Bool = false) async throws {
        try await withHost { host in
            let model = host.model, device = host.device
            let first = try await host.connect()
            defer { first.close() }
            let other = PairedDevice(id: UUID(), name: device.name, publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
            try host.registry.add(other)
            await model.remove(other)
            XCTAssertNil(host.registry.find(id: other.id))
            XCTAssertEqual(model.connectedDevice, device)
            try await first.requestResume(.resumeAllowed)
            model.allowClipboardSharing = true
            if stopListening { await model.stop() }
            else if let notice { await model.disconnectDevice(notifying: notice) }
            else { await model.disconnectDevice() }
            let received = try await first.receive()
            XCTAssertEqual(received, notice ?? .sessionEnded(.hostStopped))
            try await host.waitForDisconnect()
            XCTAssertEqual(model.running, !stopListening)
            XCTAssertEqual(model.ready, !stopListening)
            XCTAssertNil(host.settings.string(forKey: "resumeDeviceID"))
            XCTAssertNotNil(host.registry.find(id: device.id))
            if stopListening {
                await model.start()
                for _ in 0..<100 {
                    if model.ready { break }
                    try await Task.sleep(for: .milliseconds(50))
                }
                XCTAssertTrue(model.ready)
            }
            let second = try await host.connect()
            defer { second.close() }
            try await second.requestResume(.resumeDenied)
        }
    }

    @MainActor private struct Host {
        let model: HostModel
        let registry: PairingStore
        let settings: UserDefaults
        let device: PairedDevice
        let key: P256.Signing.PrivateKey
        let fingerprint: Data

        func connect(sharingID: UUID = UUID()) async throws -> DisconnectTestPeer {
            let endpoint = try XCTUnwrap(model.pairingEndpoints.first { !$0.address.contains(":") })
            let peer = DisconnectTestPeer(host: endpoint.address, port: endpoint.port, fingerprint: fingerprint)
            try await peer.authenticate(device.id, key: key, sharingID: sharingID)
            for _ in 0..<100 where model.connectedDevice == nil { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertEqual(model.connectedDevice, device)
            return peer
        }

        func waitForDisconnect() async throws {
            for _ in 0..<100 where model.connectedDevice != nil { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertNil(model.connectedDevice)
            XCTAssertFalse(model.allowClipboardSharing)
            XCTAssertFalse(model.allowClipboardAutomatic)
        }
    }

    @MainActor private func withHost(_ test: (Host) async throws -> Void) async throws {
        let service = "me.mallows.komado.test.disconnect.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let registry = PairingStore(service: service)
        let fingerprint = try XCTUnwrap(registry.open(createIfMissing: true)).fingerprintSHA256
        let key = P256.Signing.PrivateKey()
        let device = PairedDevice(id: UUID(), name: "Test device", publicKeyDER: key.publicKey.derRepresentation)
        try registry.add(device)
        settings.set(device.id.uuidString, forKey: "resumeDeviceID")
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        for _ in 0..<100 {
            if model.networkReady { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        await model.start()
        for _ in 0..<100 {
            if model.ready || model.error != nil { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        guard model.ready, model.pairingEndpoints.contains(where: { !$0.address.contains(":") }) else {
            await model.stop()
            throw XCTSkip("No local IPv4 listener")
        }
        do {
            try await test(Host(model: model, registry: registry, settings: settings, device: device, key: key, fingerprint: fingerprint))
        } catch {
            await model.stop()
            throw error
        }
        await model.stop()
    }
}

private final class DisconnectTestPeer: @unchecked Sendable {
    private let connection: NWConnection
    private let queue = DispatchQueue(label: "me.mallows.komado.test.disconnect")
    private let lock = NSLock()
    private var completed = false
    enum Failure: Error { case closed, timedOut, invalidFrame, unexpectedResponse }

    init(host: String, port: UInt16, fingerprint: Data) {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
            let ref = sec_trust_copy_ref(trust).takeRetainedValue()
            let chain = SecTrustCopyCertificateChain(ref) as? [SecCertificate]
            complete(chain?.first.map { Data(SHA256.hash(data: SecCertificateCopyData($0) as Data)) == fingerprint } ?? false)
        }, queue)
        connection = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!, using: NWParameters(tls: tls, tcp: .init()))
    }

    func authenticate(_ id: UUID, key: P256.Signing.PrivateKey, sharingID: UUID = UUID()) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.stateUpdateHandler = { [self] state in
                let result: Result<Void, Error>?
                switch state {
                case .ready: result = .success(())
                case let .failed(error): result = .failure(error)
                case .cancelled: result = .failure(Failure.closed)
                default: result = nil
                }
                guard let result, lock.withLock({ if completed { return false }; completed = true; return true }) else { return }
                continuation.resume(with: result)
            }
            connection.start(queue: queue)
            Task {
                try? await Task.sleep(for: .seconds(10))
                if lock.withLock({ if completed { return false }; completed = true; return true }) {
                    connection.cancel(); continuation.resume(throwing: Failure.timedOut)
                }
            }
        }
        try await send(.authenticate(deviceID: id, sharingID: sharingID))
        guard case let .challenge(challenge) = try await receive() else { throw Failure.unexpectedResponse }
        let signature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
        try await send(.proof(signature))
        guard case .accepted = try await receive() else { throw Failure.unexpectedResponse }
    }

    func requestResume(_ expected: SignalMessage) async throws {
        try await send(.resumeCheck)
        let response = try await receive()
        XCTAssertEqual(response, expected)
    }

    func send(_ message: SignalMessage) async throws {
        let data = try SignalFrame.encode(message.encode())
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    func receive() async throws -> SignalMessage {
        let header = try await read(4)
        let size = header.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        guard (1...SignalFrame.maximumPayload).contains(Int(size)) else { throw Failure.invalidFrame }
        return try SignalMessage.decode(try await read(Int(size)))
    }

    private func read(_ count: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Data, Error>) in
            connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
                if let error { continuation.resume(throwing: error) }
                else if let data, data.count == count { continuation.resume(returning: data) }
                else { continuation.resume(throwing: Failure.closed) }
            }
        }
    }

    func close() { connection.cancel() }
}
