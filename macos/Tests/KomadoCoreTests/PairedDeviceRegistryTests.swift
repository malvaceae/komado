import CryptoKit
import Foundation
import Security
import XCTest
@testable import KomadoCore

final class PairedDeviceRegistryTests: XCTestCase {
    func testAddFindListAndRemoveUsingIsolatedKeychainEntries() throws {
        let registry = PairedDeviceRegistry(service: "me.mallows.komado.test.\(UUID().uuidString)")
        let device = PairedDevice(id: UUID(), name: "Android test", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        let second = PairedDevice(id: UUID(), name: "Another Android", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        defer { _ = try? registry.remove(id: device.id); _ = try? registry.remove(id: second.id) }
        XCTAssertNil(try registry.find(id: device.id))
        XCTAssertTrue(try registry.isEmpty())
        XCTAssertEqual(try registry.load().devices, [])
        try registry.add(device)
        XCTAssertEqual(try registry.find(id: device.id), device)
        XCTAssertFalse(try registry.isEmpty())
        XCTAssertEqual(try registry.load().devices, [device])
        try registry.add(second)
        XCTAssertEqual(Set(try registry.load().devices.map(\.id)), Set([device.id, second.id]))
        XCTAssertThrowsError(try registry.add(device)) { XCTAssertEqual($0 as? PairedDeviceRegistry.RegistryError, .duplicateDevice) }
        XCTAssertTrue(try registry.remove(id: device.id))
        XCTAssertEqual(try registry.load().devices, [second])
        XCTAssertFalse(try registry.remove(id: device.id))
        XCTAssertNil(try registry.find(id: device.id))
    }

    func testResetRemovesEveryDeviceOnlyFromThisRegistry() throws {
        let service = "me.mallows.komado.test.\(UUID().uuidString)"
        let registry = PairedDeviceRegistry(service: service)
        let other = PairedDeviceRegistry(service: "\(service).other")
        let devices = (1...3).map { number in
            PairedDevice(id: UUID(), name: "Phone \(number)", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        }
        defer {
            for device in devices { _ = try? registry.remove(id: device.id) }
            _ = try? other.remove(id: devices[0].id)
        }
        try devices.forEach(registry.add)
        try other.add(devices[0])
        try registry.removeAll()
        XCTAssertTrue(try registry.isEmpty())
        XCTAssertEqual(try other.find(id: devices[0].id), devices[0])
        XCTAssertNoThrow(try registry.removeAll())
    }

    func testRejectsInvalidPublicKeysAndNames() {
        let registry = PairedDeviceRegistry(service: "me.mallows.komado.test.\(UUID().uuidString)")
        let validKey = P256.Signing.PrivateKey().publicKey.derRepresentation
        for device in [
            PairedDevice(id: UUID(), name: " ", publicKeyDER: validKey),
            PairedDevice(id: UUID(), name: "Invalid\nName", publicKeyDER: validKey),
            PairedDevice(id: UUID(), name: "Android", publicKeyDER: Data()),
        ] {
            XCTAssertThrowsError(try registry.add(device)) { XCTAssertEqual($0 as? PairedDeviceRegistry.RegistryError, .invalidDevice) }
        }
    }

    func testCorruptKeychainDataIsNotTreatedAsARegisteredDevice() throws {
        let service = "me.mallows.komado.test.\(UUID().uuidString)"
        let registry = PairedDeviceRegistry(service: service), id = UUID()
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                    kSecAttrService as String: service,
                                    kSecAttrAccount as String: id.uuidString,
                                    kSecValueData as String: Data("invalid".utf8)]
        XCTAssertEqual(SecItemAdd(query as CFDictionary, nil), errSecSuccess)
        defer { _ = try? registry.remove(id: id) }
        XCTAssertFalse(try registry.isEmpty())
        XCTAssertThrowsError(try registry.find(id: id)) { XCTAssertEqual($0 as? PairedDeviceRegistry.RegistryError, .corruptRecord) }
        let valid = PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
        try registry.add(valid)
        defer { _ = try? registry.remove(id: valid.id) }
        let mixed = try registry.load()
        XCTAssertEqual(mixed.devices, [valid])
        XCTAssertTrue(mixed.hasInvalidDevices)
        try registry.removeInvalidDevices()
        XCTAssertEqual(try registry.find(id: valid.id), valid)
        XCTAssertFalse(try registry.load().hasInvalidDevices)
        XCTAssertNil(try registry.find(id: id))
    }
}
