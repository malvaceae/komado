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
        for inactive in [HostModel.ListenerState.stopped, .keychainUnavailable, .identityInvalid,
                         .accessRequired(.privateKey), .accessRequired(.certificate)] {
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
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
                           kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
                           kSecAttrApplicationTag: Data("\(service).private-key".utf8)] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                           kSecAttrAccount: "certificate-v1"] as CFDictionary)
        }
        let identity = HostTLSIdentityStore(service: service)
        _ = try identity.create()
        let registry = PairedDeviceRegistry(service: "\(service).devices")
        let model = HostModel(port: .any, identityStore: identity, registry: registry,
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
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
                           kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
                           kSecAttrApplicationTag: Data("\(service).private-key".utf8)] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                           kSecAttrAccount: "certificate-v1"] as CFDictionary)
        }
        let identity = HostTLSIdentityStore(service: service)
        _ = try identity.create()
        let registry = PairedDeviceRegistry(service: "\(service).devices")
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let deviceID = UUID()
        settings.set(deviceID.uuidString, forKey: "resumeDeviceID")
        settings.set(true, forKey: "restoreListening")
        let restored = HostModel(port: .any, identityStore: identity, registry: registry, pairing: pairing, authentication: auth, settings: settings)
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

        let reopened = HostModel(port: try XCTUnwrap(NWEndpoint.Port(rawValue: port)), identityStore: identity,
                                 registry: registry, pairing: pairing, authentication: auth, settings: settings)
        try await waitFor { reopened.ready || reopened.error != nil }
        XCTAssertTrue(reopened.ready)
        XCTAssertEqual(Set(reopened.pairingEndpoints.map(\.port)), [port])
        XCTAssertNil(reopened.error)
        await reopened.stop()
        XCTAssertFalse(settings.bool(forKey: "restoreListening"))
        let stopped = HostModel(port: .any, identityStore: identity, registry: registry, pairing: pairing, authentication: auth, settings: settings)
        try await waitFor { stopped.networkReady }
        XCTAssertFalse(stopped.running)
        XCTAssertFalse(stopped.restoreListening)
    }

    @MainActor
    func testListenerAndDeviceListDoNotRequestKeychainInteraction() async throws {
        let service = "me.mallows.komado.test.access.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let identity = HostTLSIdentityStore(service: service)
        let registry = PairedDeviceRegistry(service: "\(service).devices")
        defer {
            settings.removePersistentDomain(forName: service)
            try? registry.removeAll()
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
                           kSecAttrApplicationTag: Data("\(service).private-key".utf8)] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let original = try identity.create()
        for _ in 0..<2 {
            try registry.add(PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation))
        }
        let model = HostModel(port: .any, identityStore: identity, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        try await waitFor { model.networkReady }
        for automatic in [false, true] {
            await model.start(automatically: automatic)
            try await waitFor { model.ready }
            for _ in 0..<2 {
                model.refreshDevices()
                XCTAssertEqual(model.devices.count, 2)
                XCTAssertTrue(model.inaccessibleDevices.isEmpty)
                XCTAssertFalse(model.devicesError)
                var allowed: DarwinBoolean = true
                XCTAssertEqual(SecKeychainGetUserInteractionAllowed(&allowed), errSecSuccess)
                XCTAssertFalse(allowed.boolValue)
            }
            XCTAssertEqual(try identity.load()?.fingerprintSHA256, original.fingerprintSHA256)
            await model.stop()
        }
    }

    @MainActor
    func testRestorationWithoutAnIdentityStopsUntilTheUserEnablesListening() async throws {
        let service = "me.mallows.komado.test.restore.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let identity = HostTLSIdentityStore(service: service)
        let registry = PairedDeviceRegistry(service: "\(service).devices")
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
                           kSecAttrApplicationTag: Data("\(service).private-key".utf8)] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        settings.set(true, forKey: "restoreListening")
        let model = HostModel(port: .any, identityStore: identity, registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        try await waitFor { model.networkReady && !model.busy }
        XCTAssertEqual(model.listenerState, .identityInvalid)
        XCTAssertTrue(model.restoreListening)
        XCTAssertFalse(model.canRetryListening)
        XCTAssertNil(try identity.load())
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
        let registry = PairedDeviceRegistry(service: service)
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let first = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        let second = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        try registry.add(first)
        try registry.add(second)
        settings.set(first.id.uuidString, forKey: "resumeDeviceID")
        let model = HostModel(port: .any, identityStore: HostTLSIdentityStore(service: service), registry: registry,
                              pairing: PairingCoordinator(registry: registry, now: { .zero }),
                              authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }), settings: settings)
        await model.start()
        XCTAssertEqual(model.listenerState, .identityInvalid)
        XCTAssertFalse(model.restoreListening)
        XCTAssertTrue(model.devices.isEmpty)
        model.refreshDevices()
        XCTAssertNotEqual(model.displayName(for: first), model.displayName(for: second))
        XCTAssertTrue(model.displayName(for: second).contains(second.id.uuidString.prefix(8)))
        await model.remove(second)
        XCTAssertEqual(model.displayName(for: first), first.name)
        XCTAssertEqual(settings.string(forKey: "resumeDeviceID"), first.id.uuidString)
        XCTAssertNotNil(try registry.find(id: first.id))
        await model.remove(first)
        XCTAssertNil(settings.string(forKey: "resumeDeviceID"))
        XCTAssertNil(try registry.find(id: second.id))
    }

    @MainActor
    func testResetPairingReplacesTheIdentityAndRevokesPriorDevices() async throws {
        let service = "me.mallows.komado.test.reset.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        let identity = HostTLSIdentityStore(service: service)
        let registry = PairedDeviceRegistry(service: "\(service).devices")
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let keyQuery: [String: Any] = [kSecClass as String: kSecClassKey,
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrApplicationTag as String: Data("\(service).private-key".utf8)]
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete(keyQuery as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
            try? registry.removeAll()
        }
        let previous = try identity.create()
        let key = P256.Signing.PrivateKey()
        let device = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: key.publicKey.derRepresentation)
        try registry.add(device)
        settings.set(device.id.uuidString, forKey: "resumeDeviceID")
        let token = try await pairing.issueInvitation()
        let session = UUID()
        let pending = try await auth.issue(sessionID: session, deviceID: device.id)
        let challenge = try XCTUnwrap(pending)
        XCTAssertEqual(SecItemDelete(keyQuery as CFDictionary), errSecSuccess)
        let model = HostModel(port: .any, identityStore: identity, registry: registry, pairing: pairing, authentication: auth, settings: settings)
        await model.start()
        XCTAssertEqual(model.listenerState, .identityInvalid)
        XCTAssertFalse(model.restoreListening)
        XCTAssertTrue(model.devices.isEmpty)
        model.refreshDevices()
        XCTAssertEqual(model.devices, [device])

        await model.resetPairing()
        XCTAssertTrue(model.devices.isEmpty)
        XCTAssertNil(model.error)
        XCTAssertNotNil(model.fingerprint)
        XCTAssertFalse(model.running)
        XCTAssertFalse(model.restoreListening)
        XCTAssertNil(settings.string(forKey: "resumeDeviceID"))
        XCTAssertTrue(try registry.load().devices.isEmpty)
        let renewed = try XCTUnwrap(identity.load())
        XCTAssertNotEqual(previous.fingerprintSHA256, renewed.fingerprintSHA256)
        let proof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge)
        let accepted = try await auth.authenticate(sessionID: session, signatureDER: proof.derRepresentation)
        XCTAssertNil(accepted)
        let expired = try await pairing.begin(sessionID: UUID(), invitation: token, name: "Phone", publicKeyDER: device.publicKeyDER)
        XCTAssertNil(expired)

        let next = UUID()
        let nextToken = try await pairing.issueInvitation()
        let fresh = try await pairing.begin(sessionID: next, invitation: nextToken, name: "Phone", publicKeyDER: device.publicKeyDER)
        let newProof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + XCTUnwrap(fresh).challenge)
        let newDevice = try await pairing.finish(sessionID: next, signatureDER: newProof.derRepresentation)
        XCTAssertNotNil(newDevice)
        await model.resetPairing()
        XCTAssertTrue(try registry.load().devices.isEmpty)
        XCTAssertNotEqual(try identity.load()?.fingerprintSHA256, renewed.fingerprintSHA256)
    }

    @MainActor
    func testAccessibilityPermissionRequestAndRefresh() throws {
        let service = "me.mallows.komado.test.permissions.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer { settings.removePersistentDomain(forName: service) }
        let registry = PairedDeviceRegistry(service: service)
        var trusted = false
        var requests = 0
        let model = HostModel(port: .any, identityStore: HostTLSIdentityStore(service: service), registry: registry,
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
        let service = "me.mallows.komado.test.model.\(UUID().uuidString)", registryService = "\(service).devices"
        let settings = try XCTUnwrap(UserDefaults(suiteName: service))
        defer {
            settings.removePersistentDomain(forName: service)
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
                           kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
                           kSecAttrApplicationTag: Data("\(service).private-key".utf8)] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                           kSecAttrAccount: "certificate-v1"] as CFDictionary)
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: registryService] as CFDictionary)
        }
        let registry = PairedDeviceRegistry(service: registryService)
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let model = HostModel(port: .any, identityStore: HostTLSIdentityStore(service: service), registry: registry,
                              pairing: pairing, authentication: auth, settings: settings)
        XCTAssertFalse(model.allowAudioSharing)
        XCTAssertFalse(model.keepAwakeWhileListening)
        XCTAssertEqual(model.captureResolution, .standard)
        XCTAssertEqual(model.captureFrameRate, .standard)
        model.captureFrameRate = .reduced
        model.captureResolution = .reduced
        XCTAssertEqual(settings.string(forKey: "captureResolution"), "reduced")
        let restored = HostModel(port: .any, identityStore: HostTLSIdentityStore(service: service), registry: registry,
                                 pairing: pairing, authentication: auth, settings: settings)
        XCTAssertEqual(restored.captureResolution, .reduced)
        XCTAssertEqual(restored.captureFrameRate, .reduced)
        settings.set(0, forKey: "captureFrameRate")
        settings.set("invalid", forKey: "captureResolution")
        let invalid = HostModel(port: .any, identityStore: HostTLSIdentityStore(service: service), registry: registry,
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
        await model.issueInvitation()
        let unused = try currentToken()
        await model.cancelInvitation()
        XCTAssertNil(model.invitation)
        let rejected = try await pairing.begin(sessionID: UUID(), invitation: unused, name: "Phone", publicKeyDER: publicKey)
        XCTAssertNil(rejected)
        await model.issueInvitation()
        let session = UUID()
        let attempt = try await pairing.begin(sessionID: session, invitation: currentToken(), name: "Phone", publicKeyDER: publicKey)
        XCTAssertEqual(model.pairingSession, session)
        XCTAssertNil(model.invitation)
        XCTAssertFalse(model.canIssueInvitation)
        let proof = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + XCTUnwrap(attempt).challenge)
        await model.cancelInvitation()
        let canceled = try await pairing.finish(sessionID: session, signatureDER: proof.derRepresentation)
        XCTAssertNil(canceled)
        XCTAssertTrue(try registry.load().devices.isEmpty)
        await model.issueInvitation()
        let beforeReissue = try currentToken()
        await model.issueInvitation()
        let reissued = try currentToken()
        XCTAssertNotEqual(beforeReissue, reissued)
        let previous = try await pairing.begin(sessionID: UUID(), invitation: beforeReissue, name: "Phone", publicKeyDER: publicKey)
        XCTAssertNil(previous)
        let fresh = try await pairing.begin(sessionID: UUID(), invitation: reissued, name: "Phone", publicKeyDER: publicKey)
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
