import Foundation
import Network
import CryptoKit
import Security
import XCTest
@testable import KomadoCore
@testable import KomadoHost

final class HostModelTests: XCTestCase {
    @MainActor
    func testListenerFailureCanRecoverWithoutRestartingTheServer() {
        let endpoint = PairingEndpoint(interfaceName: "en0", address: "192.0.2.1", port: 48365)
        var state = HostModel.ListenerState.ready([endpoint])
        state.update(endpoints: [], failed: true)
        XCTAssertEqual(state, .failed)
        state.update(endpoints: [], failed: false)
        XCTAssertEqual(state, .starting)
        state.update(endpoints: [endpoint], failed: false)
        XCTAssertEqual(state, .ready([endpoint]))
        state = .waitingForNetwork
        state.update(endpoints: [], failed: true)
        XCTAssertEqual(state, .waitingForNetwork)
        for inactive in [HostModel.ListenerState.stopped, .keychainUnavailable, .identityInvalid, .accessRequired] {
            state = inactive
            state.update(endpoints: [endpoint], failed: false)
            XCTAssertEqual(state, inactive)
        }
    }

    @MainActor
    func testEnablingListeningBeforeTheNetworkAppearsCanBeCanceled() async throws {
        let service = "me.mallows.komado.test.offline.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let registry = PairingStore(service: service)
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings,
                              accessibilityStatus: { false }, accessibilityPrompt: {})
        XCTAssertFalse(model.networkReady)
        await model.start()
        XCTAssertNil(model.error)
        XCTAssertTrue(model.restoreListening)
        XCTAssertTrue(model.waitingForNetwork)
        XCTAssertTrue(settings.bool(forKey: "restoreListening"))
        XCTAssertFalse(model.ready)

        model.requestAccessibilityPermission()
        XCTAssertNil(model.error)
        XCTAssertTrue(model.waitingForNetwork)

        await model.stop()
        XCTAssertNil(model.error)
        XCTAssertFalse(model.restoreListening)
        XCTAssertFalse(model.waitingForNetwork)
        XCTAssertFalse(settings.bool(forKey: "restoreListening"))
        try await waitFor { model.networkReady }
        XCTAssertFalse(model.running)
    }

    @MainActor
    func testQuittingPreservesListeningAndTurningItOffClearsTheSetting() async throws {
        let service = "me.mallows.komado.test.restore.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let registry = PairingStore(service: service)
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let deviceID = UUID()
        settings.set(deviceID.uuidString, forKey: "resumeDeviceID")
        settings.set(true, forKey: "restoreListening")
        let restored = HostModel(port: .any, registry: registry, pairing: pairing, authentication: auth, settings: settings)
        try await waitFor { restored.ready || restored.waitingForNetwork || restored.error != nil }
        if restored.waitingForNetwork { throw XCTSkip("No active local interface") }
        XCTAssertNil(restored.error)
        XCTAssertTrue(restored.running)
        XCTAssertEqual(settings.string(forKey: "resumeDeviceID"), deviceID.uuidString)
        let port = try XCTUnwrap(restored.pairingEndpoints.first?.port)
        XCTAssertNotEqual(port, 0)
        await restored.shutdown()
        XCTAssertFalse(restored.running)
        XCTAssertFalse(restored.ready)
        XCTAssertTrue(settings.bool(forKey: "restoreListening"))
        XCTAssertNil(settings.string(forKey: "resumeDeviceID"))

        let reopened = HostModel(port: try XCTUnwrap(NWEndpoint.Port(rawValue: port)),
                                 registry: registry, pairing: pairing, authentication: auth, settings: settings)
        try await waitFor { reopened.ready || reopened.error != nil }
        XCTAssertTrue(reopened.ready)
        XCTAssertEqual(Set(reopened.pairingEndpoints.map(\.port)), [port])
        XCTAssertNil(reopened.error)
        await reopened.stop()
        XCTAssertFalse(settings.bool(forKey: "restoreListening"))
        let stopped = HostModel(port: .any, registry: registry, pairing: pairing, authentication: auth, settings: settings)
        try await waitFor { stopped.networkReady }
        XCTAssertFalse(stopped.running)
        XCTAssertFalse(stopped.restoreListening)
    }

    @MainActor
    func testListenerAndDeviceListDoNotRequestKeychainInteraction() async throws {
        let service = "me.mallows.komado.test.access.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let registry = PairingStore(service: service)
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let original = try XCTUnwrap(registry.open(createIfMissing: true))
        for _ in 0..<2 {
            try registry.add(PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation))
        }
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        try await waitFor { model.networkReady }
        XCTAssertEqual(model.devices.count, 2)
        XCTAssertEqual(SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary), errSecSuccess)
        for _ in 0..<2 {
            await model.start()
            try await waitFor { model.ready }
            XCTAssertEqual(model.devices.count, 2)
            XCTAssertEqual(try registry.open(createIfMissing: false)?.fingerprintSHA256, original.fingerprintSHA256)
            await model.stop()
        }
        XCTAssertNil(try PairingStore(service: service).open(createIfMissing: false))
    }

    @MainActor
    func testRestorationWithCorruptPairingRequiresExplicitReset() async throws {
        let service = "me.mallows.komado.test.restore.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let registry = PairingStore(service: service)
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let damaged: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                      kSecAttrAccount as String: "host", kSecValueData as String: Data([0])]
        XCTAssertEqual(SecItemAdd(damaged as CFDictionary, nil), errSecSuccess)
        settings.set(true, forKey: "restoreListening")
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        try await waitFor { model.networkReady && !model.busy }
        XCTAssertEqual(model.listenerState, .identityInvalid)
        XCTAssertTrue(model.restoreListening)
        XCTAssertFalse(model.canRetryListening)
        XCTAssertThrowsError(try registry.open(createIfMissing: false))
        await model.stop()
        XCTAssertEqual(model.listenerState, .identityInvalid)
        await model.resetPairing()
        XCTAssertEqual(model.listenerState, .stopped)
        await model.start()
        XCTAssertNil(model.error)
        XCTAssertNotNil(model.fingerprint)
        XCTAssertTrue(model.restoreListening)
        await model.stop()
    }

    @MainActor
    func testRemovingDeviceRevokesOnlyItsPendingResume() async throws {
        let service = "me.mallows.komado.test.resume.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let registry = PairingStore(service: service)
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let first = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        let second = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        _ = try registry.open(createIfMissing: true)
        try registry.add(first)
        try registry.add(second)
        settings.set(first.id.uuidString, forKey: "resumeDeviceID")
        let date = Date(timeIntervalSince1970: 1_800_000_000)
        settings.set([first.id.uuidString: date, second.id.uuidString: date], forKey: "lastConnections")
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        XCTAssertNotEqual(model.displayName(for: first), model.displayName(for: second))
        XCTAssertTrue(model.displayName(for: second).contains(second.id.uuidString.prefix(8)))
        await model.remove(second)
        XCTAssertEqual(model.lastConnections, [first.id: date])
        XCTAssertEqual(settings.dictionary(forKey: "lastConnections") as? [String: Date], [first.id.uuidString: date])
        XCTAssertEqual(model.displayName(for: first), first.name)
        XCTAssertEqual(settings.string(forKey: "resumeDeviceID"), first.id.uuidString)
        XCTAssertNotNil(registry.find(id: first.id))
        await model.remove(first)
        XCTAssertNil(settings.string(forKey: "resumeDeviceID"))
        XCTAssertNil(registry.find(id: second.id))
    }

    @MainActor
    func testDevicePreferencesPersistUntilTheDeviceIsRemoved() async throws {
        let service = "me.mallows.komado.test.preferences.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let registry = PairingStore(service: service)
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        func makeModel() -> HostModel {
            HostModel(port: .any, registry: registry,
                      pairing: PairingCoordinator(registry: registry, now: { .zero }),
                      authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        }
        let first = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        let second = PairedDevice(id: UUID(), name: "Tablet", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        _ = try registry.open(createIfMissing: true)
        try registry.add(first)
        try registry.add(second)
        let model = makeModel()
        XCTAssertEqual(model.sharingPreferences(for: first.id), .init())
        model.setSharingPreferences(.init(audio: true, clipboard: false, clipboardAutomatic: true), for: first.id)
        model.setSharingPreferences(.init(audio: false, clipboard: true, clipboardAutomatic: true), for: second.id)
        XCTAssertFalse(model.allowAudioSharing)
        XCTAssertFalse(model.allowClipboardSharing)

        let reopened = makeModel()
        XCTAssertEqual(reopened.sharingPreferences(for: first.id), .init(audio: true, clipboard: false, clipboardAutomatic: false))
        XCTAssertEqual(reopened.sharingPreferences(for: second.id), .init(audio: false, clipboard: true, clipboardAutomatic: true))
        await reopened.remove(first)
        XCTAssertEqual(reopened.sharingPreferences(for: first.id), .init())
        XCTAssertEqual(makeModel().sharingPreferences, [second.id: .init(audio: false, clipboard: true, clipboardAutomatic: true)])
        await reopened.resetPairing()
        XCTAssertTrue(makeModel().sharingPreferences.isEmpty)
    }

    @MainActor
    func testResetPairingReplacesTheIdentityAndRevokesPriorDevices() async throws {
        let service = "me.mallows.komado.test.reset.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let registry = PairingStore(service: service)
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let previous = try XCTUnwrap(registry.open(createIfMissing: true))
        let key = P256.Signing.PrivateKey()
        let device = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: key.publicKey.derRepresentation)
        try registry.add(device)
        settings.set(device.id.uuidString, forKey: "resumeDeviceID")
        let connected = Date(timeIntervalSince1970: 1_800_000_000)
        settings.set([device.id.uuidString: connected, "invalid": connected], forKey: "lastConnections")
        let token = try await pairing.issueInvitation()
        let session = UUID()
        let pending = try await auth.issue(sessionID: session, deviceID: device.id)
        let challenge = try XCTUnwrap(pending)
        let model = HostModel(port: .any, registry: registry, pairing: pairing, authentication: auth, settings: settings)
        XCTAssertEqual(model.devices, [device])
        XCTAssertEqual(model.lastConnections, [device.id: connected])

        await model.resetPairing()
        XCTAssertTrue(model.devices.isEmpty)
        XCTAssertTrue(model.lastConnections.isEmpty)
        XCTAssertEqual(settings.dictionary(forKey: "lastConnections")?.isEmpty, true)
        XCTAssertNil(model.error)
        XCTAssertNotNil(model.fingerprint)
        XCTAssertFalse(model.running)
        XCTAssertFalse(model.restoreListening)
        XCTAssertNil(settings.string(forKey: "resumeDeviceID"))
        XCTAssertTrue(registry.devices.isEmpty)
        let renewed = try XCTUnwrap(PairingStore(service: service).open(createIfMissing: false))
        XCTAssertNotEqual(previous.fingerprintSHA256, renewed.fingerprintSHA256)
        let proof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge)
        let accepted = try await auth.authenticate(sessionID: session, signatureDER: proof.derRepresentation)
        XCTAssertNil(accepted)
        let expired = try await pairing.begin(sessionID: UUID(), invitation: token, name: "Phone", publicKeyDER: device.publicKeyDER, source: "192.0.2.1")
        XCTAssertNil(expired)

        let next = UUID()
        let nextToken = try await pairing.issueInvitation()
        let fresh = try await pairing.begin(sessionID: next, invitation: nextToken, name: "Phone", publicKeyDER: device.publicKeyDER, source: "192.0.2.1")
        let newProof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + XCTUnwrap(fresh).challenge)
        let newDevice = try await pairing.finish(sessionID: next, signatureDER: newProof.derRepresentation)
        XCTAssertNotNil(newDevice)
        await model.resetPairing()
        XCTAssertTrue(registry.devices.isEmpty)
        XCTAssertNotEqual(try PairingStore(service: service).open(createIfMissing: false)?.fingerprintSHA256, renewed.fingerprintSHA256)
    }

    @MainActor
    func testAccessibilityPermissionRequestAndRefresh() throws {
        let service = "me.mallows.komado.test.permissions.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer { settings.removePersistentDomain(forName: service) }
        let registry = PairingStore(service: service)
        var trusted = false
        var requests = 0
        let model = HostModel(port: .any, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings,
                              accessibilityStatus: { trusted }, accessibilityPrompt: { requests += 1 })
        XCTAssertFalse(model.accessibilityPermission)
        XCTAssertEqual(requests, 0)
        model.requestAccessibilityPermission()
        XCTAssertEqual(requests, 1)
        XCTAssertNil(model.error)
        XCTAssertFalse(model.accessibilityPermission)
        trusted = true
        model.refreshPermissions()
        XCTAssertTrue(model.accessibilityPermission)
        XCTAssertNil(model.error)
        trusted = false
        model.refreshPermissions()
        XCTAssertFalse(model.accessibilityPermission)
    }

    @MainActor
    func testHostStartsIssuesInvitationAndStops() async throws {
        let service = "me.mallows.komado.test.model.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let registry = PairingStore(service: service)
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let model = HostModel(port: .any, registry: registry,
                              pairing: pairing, authentication: auth, settings: settings)
        XCTAssertFalse(model.allowAudioSharing)
        XCTAssertFalse(model.keepAwakeWhileListening)
        XCTAssertEqual(model.captureResolution, .standard)
        XCTAssertEqual(model.captureFrameRate, .standard)
        model.captureFrameRate = .reduced
        model.captureResolution = .reduced
        XCTAssertEqual(settings.string(forKey: "captureResolution"), "reduced")
        let restored = HostModel(port: .any, registry: registry,
                                 pairing: pairing, authentication: auth, settings: settings)
        XCTAssertEqual(restored.captureResolution, .reduced)
        XCTAssertEqual(restored.captureFrameRate, .reduced)
        settings.set(0, forKey: "captureFrameRate")
        settings.set("invalid", forKey: "captureResolution")
        let invalid = HostModel(port: .any, registry: registry,
                                pairing: pairing, authentication: auth, settings: settings)
        XCTAssertEqual(invalid.captureResolution, .standard)
        XCTAssertEqual(invalid.captureFrameRate, .standard)
        settings.set("reduced", forKey: "captureResolution")
        model.keepAwakeWhileListening = true
        XCTAssertTrue(settings.bool(forKey: "keepAwakeWhileListening"))
        XCTAssertFalse(try waitingAssertionExists())
        try await waitFor { model.networkReady }
        XCTAssertNil(model.fingerprint)
        await model.start()
        XCTAssertNotNil(model.fingerprint)
        if model.waitingForNetwork { throw XCTSkip("No active local interface") }
        try await waitFor { model.ready || model.error != nil }
        XCTAssertNil(model.error)
        XCTAssertTrue(model.ready)
        XCTAssertTrue(settings.bool(forKey: "restoreListening"))
        XCTAssertTrue(model.pairingEndpoints.allSatisfy { $0.port != 0 })
        XCTAssertTrue(try waitingAssertionExists())
        model.keepAwakeWhileListening = false
        XCTAssertFalse(try waitingAssertionExists())
        model.keepAwakeWhileListening = true
        XCTAssertTrue(try waitingAssertionExists())

        func currentToken() throws -> Data {
            let hex = try XCTUnwrap(model.invitation)
            return try Data(stride(from: 0, to: hex.count, by: 2).map { offset in
                let start = hex.index(hex.startIndex, offsetBy: offset)
                return try XCTUnwrap(UInt8(hex[start..<hex.index(start, offsetBy: 2)], radix: 16))
            })
        }
        let key = P256.Signing.PrivateKey()
        let publicKey = key.publicKey.derRepresentation
        let issuedAt = Date()
        await model.issueInvitation()
        let unused = try currentToken()
        let expiresAt = try XCTUnwrap(model.invitationExpiresAt)
        XCTAssertEqual(expiresAt.timeIntervalSince(issuedAt), 120, accuracy: 5)
        await model.cancelInvitation()
        XCTAssertNil(model.invitation)
        XCTAssertNil(model.invitationExpiresAt)
        let rejected = try await pairing.begin(sessionID: UUID(), invitation: unused, name: "Phone", publicKeyDER: publicKey, source: "192.0.2.1")
        XCTAssertNil(rejected)
        await model.issueInvitation()
        let session = UUID()
        let attempt = try await pairing.begin(sessionID: session, invitation: currentToken(), name: "Phone", publicKeyDER: publicKey, source: "192.0.2.1")
        XCTAssertEqual(model.pairingSession, session)
        XCTAssertNil(model.invitation)
        XCTAssertNil(model.invitationExpiresAt)
        XCTAssertFalse(model.canIssueInvitation)
        let proof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + XCTUnwrap(attempt).challenge)
        await model.cancelInvitation()
        let canceled = try await pairing.finish(sessionID: session, signatureDER: proof.derRepresentation)
        XCTAssertNil(canceled)
        XCTAssertTrue(registry.devices.isEmpty)
        await model.issueInvitation()
        let beforeReissue = try currentToken()
        await model.issueInvitation()
        let reissued = try currentToken()
        XCTAssertNotEqual(beforeReissue, reissued)
        let previous = try await pairing.begin(sessionID: UUID(), invitation: beforeReissue, name: "Phone", publicKeyDER: publicKey, source: "192.0.2.1")
        XCTAssertNil(previous)
        let fresh = try await pairing.begin(sessionID: UUID(), invitation: reissued, name: "Phone", publicKeyDER: publicKey, source: "192.0.2.1")
        XCTAssertNotNil(fresh)
        model.allowClipboardSharing = true
        model.allowAudioSharing = true
        await model.stop()
        XCTAssertFalse(model.running)
        XCTAssertFalse(settings.bool(forKey: "restoreListening"))
        XCTAssertFalse(model.allowClipboardSharing)
        XCTAssertFalse(model.allowAudioSharing)
        XCTAssertNil(model.invitation)
        XCTAssertFalse(try waitingAssertionExists())
        XCTAssertTrue(settings.bool(forKey: "keepAwakeWhileListening"))
    }

    private func waitingAssertionExists() throws -> Bool {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/pmset")
        process.arguments = ["-g", "assertions"]
        let pipe = Pipe()
        process.standardOutput = pipe
        try process.run()
        let output = String(decoding: pipe.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        process.waitUntilExit()
        guard process.terminationStatus == 0 else { throw NSError(domain: "HostModelTests", code: Int(process.terminationStatus)) }
        return output.split(separator: "\n").contains { $0.contains("pid \(getpid())(") && $0.contains("Komado waiting for connections") }
    }

    @MainActor
    private func waitFor(_ condition: () -> Bool) async throws {
        let clock = ContinuousClock(), deadline = clock.now.advanced(by: .seconds(10))
        while !condition() && clock.now < deadline { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(condition(), "Timed out waiting for host state")
    }
}
