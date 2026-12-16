import CryptoKit
import Foundation
import Security

public struct PairedDevice: Codable, Equatable, Sendable {
    public let id: UUID
    public let name: String
    public let publicKeyDER: Data

    public init(id: UUID, name: String, publicKeyDER: Data) {
        self.id = id
        self.name = name
        self.publicKeyDER = publicKeyDER
    }
}

public struct PairedDeviceRegistry: Sendable {
    public enum RegistryError: Error, Equatable {
        case invalidDevice
        case duplicateDevice
        case corruptRecord
        case keychain(OSStatus)
    }

    private let service: String

    public init() {
        self.service = "me.mallows.komado.paired-devices"
    }

    init(service: String) {
        self.service = service
    }

    public func add(_ device: PairedDevice) throws {
        guard isValid(device) else { throw RegistryError.invalidDevice }
        let data = try JSONEncoder().encode(device)
        var query = baseQuery(id: device.id)
        query[kSecAttrLabel as String] = "Komadoの登録端末"
        query[kSecValueData as String] = data
        let status = SecItemAdd(query as CFDictionary, nil)
        guard status != errSecDuplicateItem else { throw RegistryError.duplicateDevice }
        guard status == errSecSuccess else { throw RegistryError.keychain(status) }
    }

    public func find(id: UUID) throws -> PairedDevice? {
        var query = baseQuery(id: id)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw RegistryError.keychain(status) }
        guard let data = result as? Data else { throw RegistryError.corruptRecord }
        return try decode(data, expectedID: id)
    }

    public struct Snapshot: Sendable {
        public fileprivate(set) var devices: [PairedDevice] = []
        public fileprivate(set) var inaccessibleDevices: [UUID] = []
        fileprivate var invalidAccounts: [String] = []
        public var hasInvalidDevices: Bool { !invalidAccounts.isEmpty }
    }

    public func isEmpty() throws -> Bool {
        let status = SecItemCopyMatching(baseQuery() as CFDictionary, nil)
        if status == errSecItemNotFound { return true }
        guard status == errSecSuccess else { throw RegistryError.keychain(status) }
        return false
    }

    public func load() throws -> Snapshot {
        var query = baseQuery()
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        var snapshot = Snapshot()
        if status == errSecItemNotFound { return snapshot }
        guard status == errSecSuccess else { throw RegistryError.keychain(status) }
        guard let rows = result as? [[String: Any]] else { throw RegistryError.corruptRecord }
        for row in rows {
            guard let account = row[kSecAttrAccount as String] as? String else { throw RegistryError.corruptRecord }
            guard let id = UUID(uuidString: account), id.uuidString == account else {
                snapshot.invalidAccounts.append(account)
                continue
            }
            do {
                if let device = try find(id: id) { snapshot.devices.append(device) }
            } catch RegistryError.keychain(let status) where [errSecAuthFailed, errSecInteractionNotAllowed, errSecInteractionRequired].contains(status) {
                snapshot.inaccessibleDevices.append(id)
            } catch RegistryError.corruptRecord {
                snapshot.invalidAccounts.append(account)
            }
        }
        snapshot.devices.sort { $0.id.uuidString < $1.id.uuidString }
        return snapshot
    }

    public func removeInvalidDevices() throws {
        for account in try load().invalidAccounts {
            var query = baseQuery()
            query[kSecAttrAccount as String] = account
            let status = SecItemDelete(query as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw RegistryError.keychain(status) }
        }
    }

    @discardableResult
    public func remove(id: UUID) throws -> Bool {
        let status = SecItemDelete(baseQuery(id: id) as CFDictionary)
        if status == errSecItemNotFound { return false }
        guard status == errSecSuccess else { throw RegistryError.keychain(status) }
        return true
    }

    public func removeAll() throws {
        var query = baseQuery()
        query[kSecMatchLimit as String] = kSecMatchLimitAll
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw RegistryError.keychain(status) }
    }

    private func baseQuery(id: UUID? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
        ]
        if let id { query[kSecAttrAccount as String] = id.uuidString }
        return query
    }

    func isValid(_ device: PairedDevice) -> Bool {
        let name = device.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return !name.isEmpty && device.name.utf8.count <= 256 &&
            !device.name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) &&
            (1...128).contains(device.publicKeyDER.count) &&
            (try? P256.Signing.PublicKey(derRepresentation: device.publicKeyDER)) != nil
    }

    private func decode(_ data: Data, expectedID: UUID) throws -> PairedDevice {
        guard let device = try? JSONDecoder().decode(PairedDevice.self, from: data),
              device.id == expectedID, isValid(device) else {
            throw RegistryError.corruptRecord
        }
        return device
    }
}
