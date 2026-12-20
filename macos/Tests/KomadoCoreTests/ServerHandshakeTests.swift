import CryptoKit
import Foundation
import XCTest
@testable import KomadoCore

final class ServerHandshakeTests: XCTestCase {
    private func sign(_ key: P256.Signing.PrivateKey, _ challenge: Data) throws -> Data {
        try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
    }

    func testPairAndReconnectUsingRegisteredKey() async throws {
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let key = P256.Signing.PrivateKey(), token = try await pairing.issueInvitation()
        let first = ServerHandshake(sessionID: UUID(), source: "192.0.2.1", pairing: pairing, authentication: auth)
        let initial = await first.receive(.pair(name: "Android", invitation: token, publicKeyDER: key.publicKey.derRepresentation))
        guard case let .pairingChallenge(_, challenge) = initial else { return XCTFail("Expected challenge") }
        XCTAssertTrue(registry.devices.isEmpty)
        let result = await first.receive(.proof(try sign(key, challenge)))
        guard case let .accepted(id) = result else { return XCTFail("Expected acceptance") }
        XCTAssertEqual(initial, .pairingChallenge(deviceID: id, challenge))
        let registered = try XCTUnwrap(registry.find(id: id))
        XCTAssertEqual(registered.publicKeyDER, key.publicKey.derRepresentation)
        let paired = await first.authenticatedSession()
        XCTAssertEqual(paired?.device, registered)
        XCTAssertNil(paired?.sharingID)
        await first.disconnect()

        let second = ServerHandshake(sessionID: UUID(), source: "192.0.2.1", pairing: pairing, authentication: auth)
        let sharingID = UUID()
        let reconnect = await second.receive(.authenticate(deviceID: id, sharingID: sharingID))
        guard case let .challenge(secondChallenge) = reconnect else { return XCTFail("Expected challenge") }
        let response = await second.receive(.proof(try sign(key, secondChallenge)))
        XCTAssertEqual(response, .accepted(deviceID: id))
        let authenticated = await second.authenticatedSession()
        XCTAssertEqual(authenticated?.device, registered)
        XCTAssertEqual(authenticated?.sharingID, sharingID)
        await second.disconnect()
    }

    func testUnexpectedMessagesAndWrongProofCloseSession() async throws {
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let key = P256.Signing.PrivateKey(), token = try await pairing.issueInvitation()
        let session = ServerHandshake(sessionID: UUID(), source: "192.0.2.1", pairing: pairing, authentication: auth)
        let result = await session.receive(.proof(Data([1])))
        XCTAssertEqual(result, .rejected)
        let closed = await session.receive(.pair(name: "Android", invitation: token, publicKeyDER: key.publicKey.derRepresentation))
        XCTAssertNil(closed)
        XCTAssertEqual(registry.devices, [])

        let second = ServerHandshake(sessionID: UUID(), source: "192.0.2.1", pairing: pairing, authentication: auth)
        let begin = await second.receive(.pair(name: "Android", invitation: token, publicKeyDER: key.publicKey.derRepresentation))
        guard case let .pairingChallenge(_, challenge) = begin else { return XCTFail("Expected challenge") }
        let bad = await second.receive(.proof(try sign(P256.Signing.PrivateKey(), challenge)))
        XCTAssertEqual(bad, .rejected)
        let retry = await second.receive(.proof(try sign(key, challenge)))
        XCTAssertNil(retry)
        let authenticated = await second.authenticatedSession()
        XCTAssertNil(authenticated)
        XCTAssertEqual(registry.devices, [])
    }

    func testDisconnectInvalidatesPendingProof() async throws {
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let key = P256.Signing.PrivateKey(), token = try await pairing.issueInvitation()
        let session = ServerHandshake(sessionID: UUID(), source: "192.0.2.1", pairing: pairing, authentication: auth)
        let initial = await session.receive(.pair(name: "Android", invitation: token, publicKeyDER: key.publicKey.derRepresentation))
        guard case let .pairingChallenge(_, challenge) = initial else { return XCTFail("Expected challenge") }
        await session.disconnect()
        let result = await session.receive(.proof(try sign(key, challenge)))
        XCTAssertNil(result)
        XCTAssertEqual(registry.devices, [])
    }
}
