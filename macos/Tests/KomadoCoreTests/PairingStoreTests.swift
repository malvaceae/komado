import CryptoKit
import Foundation
import Security
import X509
import XCTest
@testable import KomadoCore

extension XCTestCase {
    func makePairingStore(service: String = "me.mallows.komado.test.\(UUID().uuidString)") throws -> PairingStore {
        addTeardownBlock {
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
        }
        let store = PairingStore(service: service)
        _ = try store.open(createIfMissing: true)
        return store
    }
}

final class PairingStoreTests: XCTestCase {
    private let service = "me.mallows.komado.test.pairing.\(UUID().uuidString)"
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service]
    }

    private func device() -> PairedDevice {
        PairedDevice(id: UUID(), name: "Phone", publicKeyDER: P256.Signing.PrivateKey().publicKey.derRepresentation)
    }

    func testHostAndAllDevicesReopenFromOneItem() throws {
        XCTAssertNil(try PairingStore(service: service).open(createIfMissing: false))
        let store = try makePairingStore(service: service)
        let original = try XCTUnwrap(store.open(createIfMissing: false))
        XCTAssertEqual(original.fingerprintSHA256, Data(SHA256.hash(data: original.certificateDER)))
        let devices = (0..<32).map { _ in device() }
        try devices.forEach(store.add)
        XCTAssertThrowsError(try store.add(devices[0])) { XCTAssertEqual($0 as? PairingStore.StoreError, .duplicateDevice) }

        var search = query
        search[kSecMatchLimit as String] = kSecMatchLimitAll
        search[kSecReturnAttributes as String] = true
        var result: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(search as CFDictionary, &result), errSecSuccess)
        let items = try XCTUnwrap(result as? [[String: Any]])
        XCTAssertEqual(items.count, 1)
        XCTAssertEqual(items.first?[kSecAttrLabel as String] as? String, "Komadoのペアリング情報")

        let restored = PairingStore(service: service)
        XCTAssertEqual(try restored.open(createIfMissing: false)?.certificateDER, original.certificateDER)
        XCTAssertEqual(Set(restored.devices.map(\.id)), Set(devices.map(\.id)))
        for device in devices { XCTAssertEqual(restored.find(id: device.id), device) }
        XCTAssertTrue(try restored.remove(id: devices[0].id))
        XCTAssertFalse(try restored.remove(id: devices[0].id))
        let reopened = PairingStore(service: service)
        XCTAssertEqual(try reopened.open(createIfMissing: false)?.fingerprintSHA256, original.fingerprintSHA256)
        XCTAssertNil(reopened.find(id: devices[0].id))
        XCTAssertEqual(reopened.devices.count, devices.count - 1)
    }

    func testResetReplacesOnlyThisHostAndAllItsDevices() throws {
        let store = try makePairingStore(service: service)
        let other = try makePairingStore()
        let original = try XCTUnwrap(store.open(createIfMissing: false))
        let first = device()
        try other.add(first)
        try [first, device(), device()].forEach(store.add)
        let renewed = try store.reset()
        XCTAssertNotEqual(renewed.fingerprintSHA256, original.fingerprintSHA256)
        let restored = PairingStore(service: service)
        XCTAssertEqual(try restored.open(createIfMissing: false)?.fingerprintSHA256, renewed.fingerprintSHA256)
        XCTAssertTrue(restored.devices.isEmpty)
        XCTAssertTrue(store.devices.isEmpty)
        XCTAssertEqual(other.devices, [first])
    }

    func testReadsUseLoadedRecordAndFailedWritesDoNotChangeIt() throws {
        let store = try makePairingStore(service: service)
        let first = device()
        try store.add(first)
        let fingerprint = try XCTUnwrap(store.open(createIfMissing: false)).fingerprintSHA256
        XCTAssertEqual(SecItemDelete(query as CFDictionary), errSecSuccess)
        XCTAssertThrowsError(try store.add(device()))
        XCTAssertThrowsError(try store.remove(id: first.id))
        XCTAssertEqual(try store.open(createIfMissing: true)?.fingerprintSHA256, fingerprint)
        XCTAssertEqual(store.devices, [first])
        XCTAssertEqual(store.find(id: first.id), first)
        XCTAssertNil(try PairingStore(service: service).open(createIfMissing: false))
    }

    func testRejectsInvalidPublicKeysAndNames() throws {
        let store = try makePairingStore()
        let key = device().publicKeyDER
        for (name, data) in [("Phone", Data()), ("Phone", Data([1])), (" ", key), ("A\nB", key), (String(repeating: "a", count: 257), key)] {
            XCTAssertThrowsError(try store.add(PairedDevice(id: UUID(), name: name, publicKeyDER: data))) {
                XCTAssertEqual($0 as? PairingStore.StoreError, .invalidDevice)
            }
        }
        XCTAssertTrue(store.devices.isEmpty)
    }

    func testHostCertificateDoesNotExpire() throws {
        let identity = try HostCredentials().makeIdentity()
        let certificate = try Certificate(derEncoded: Array(identity.certificateDER))
        XCTAssertEqual(certificate.notValidBefore, HostCredentials.unboundedValidity.lowerBound)
        XCTAssertEqual(certificate.notValidAfter, HostCredentials.unboundedValidity.upperBound)
        XCTAssertEqual(Calendar(identifier: .gregorian).dateComponents(in: TimeZone(identifier: "UTC")!, from: certificate.notValidAfter).year, 9999)
    }

    func testMismatchedCertificateIsNeverReplacedAutomatically() throws {
        _ = try makePairingStore(service: service)
        try modifyItem { item in
            var host = try XCTUnwrap(item["host"] as? [String: Data])
            host["certificateDER"] = try HostCredentials().makeIdentity().certificateDER
            item["host"] = host
        }
        for create in [false, true] {
            XCTAssertThrowsError(try PairingStore(service: service).open(createIfMissing: create)) {
                XCTAssertEqual($0 as? PairingStore.StoreError, .invalidIdentity)
            }
        }
    }

    func testCorruptDevicesCannotAuthenticateOrRemoveValidDevices() throws {
        let store = try makePairingStore(service: service)
        let valid = device(), invalidID = UUID()
        try store.add(valid)
        try modifyItem { item in
            var devices = try XCTUnwrap(item["devices"] as? [String: Data])
            devices[invalidID.uuidString] = devices[valid.id.uuidString]
            devices[UUID().uuidString] = Data([0])
            item["devices"] = devices
        }
        let restored = PairingStore(service: service)
        _ = try restored.open(createIfMissing: false)
        XCTAssertNil(restored.find(id: invalidID))
        XCTAssertEqual(restored.devices, [valid])
        XCTAssertTrue(restored.hasInvalidDevices)
        try restored.removeInvalidDevices()
        let reopened = PairingStore(service: service)
        _ = try reopened.open(createIfMissing: false)
        XCTAssertEqual(reopened.devices, [valid])
        XCTAssertFalse(reopened.hasInvalidDevices)
    }

    private func modifyItem(_ change: (inout [String: Any]) throws -> Void) throws {
        var search = query
        search[kSecReturnData as String] = true
        var result: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(search as CFDictionary, &result), errSecSuccess)
        let data = try XCTUnwrap(result as? Data)
        var item = try XCTUnwrap(PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any])
        try change(&item)
        let updated = try PropertyListSerialization.data(fromPropertyList: item, format: .binary, options: 0)
        XCTAssertEqual(SecItemUpdate(query as CFDictionary, [kSecValueData: updated] as CFDictionary), errSecSuccess)
    }
}
