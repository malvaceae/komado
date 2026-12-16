import CryptoKit
import Foundation
import Security
import os

public struct PairedDevice: Codable, Equatable, Sendable {
    public let id: UUID
    public let name: String
    public let publicKeyDER: Data

    public init(id: UUID, name: String, publicKeyDER: Data) {
        self.id = id
        self.name = name
        self.publicKeyDER = publicKeyDER
    }

    var isValid: Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && name.utf8.count <= 256 &&
            !name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) &&
            (1...128).contains(publicKeyDER.count) && (try? P256.Signing.PublicKey(derRepresentation: publicKeyDER)) != nil
    }
}

public final class PairingStore: Sendable {
    public enum StoreError: Error, Equatable {
        case accessRequired
        case keychain(OSStatus)
        case invalidIdentity
        case invalidDevice
        case duplicateDevice
    }

    private struct Record: Codable, Sendable {
        let host: HostCredentials
        var devices: [String: Data] = [:]

        func device(_ account: String) -> PairedDevice? {
            guard let data = devices[account],
                  let device = try? PropertyListDecoder().decode(PairedDevice.self, from: data),
                  device.id.uuidString == account, device.isValid else { return nil }
            return device
        }
    }

    private let service: String
    private let record = OSAllocatedUnfairLock<Record?>(initialState: nil)

    public convenience init() {
        self.init(service: "me.mallows.komado.pairing")
    }

    init(service: String) { self.service = service }

    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: "host"]
    }

    public func open(createIfMissing: Bool, requestAccess: Bool = false) throws -> HostTLSIdentity? {
        let host: HostCredentials? = try record.withLock { saved in
            if let saved { return saved.host }
            var search = query
            search[kSecReturnData as String] = true
            var result: CFTypeRef?
            let status = try keychain(requestAccess: requestAccess) {
                SecItemCopyMatching(search as CFDictionary, &result)
            }
            if status == errSecItemNotFound {
                guard createIfMissing else { return nil }
                return try create(&saved, replacing: false)
            }
            try check(status)
            guard let data = result as? Data,
                  let value = try? PropertyListDecoder().decode(Record.self, from: data) else {
                throw StoreError.invalidIdentity
            }
            saved = value
            return value.host
        }
        return try host?.makeIdentity()
    }

    public func reset() throws -> HostTLSIdentity {
        try record.withLock { try create(&$0, replacing: true) }.makeIdentity()
    }

    private func create(_ saved: inout Record?, replacing: Bool) throws -> HostCredentials {
        let value = Record(host: try HostCredentials())
        let data = try PropertyListEncoder().encode(value)
        var item = query
        item[kSecAttrLabel as String] = "Komadoのペアリング情報"
        item[kSecValueData as String] = data
        let status = try keychain {
            if replacing {
                let update = SecItemUpdate(query as CFDictionary, [kSecValueData: data] as CFDictionary)
                if update != errSecItemNotFound { return update }
            }
            return SecItemAdd(item as CFDictionary, nil)
        }
        try check(status)
        saved = value
        return value.host
    }

    public var devices: [PairedDevice] {
        record.withLock { saved in
            guard let saved else { return [] }
            return saved.devices.keys.sorted().compactMap(saved.device)
        }
    }

    public var hasInvalidDevices: Bool {
        record.withLock { saved in
            guard let saved else { return false }
            return saved.devices.keys.contains { saved.device($0) == nil }
        }
    }

    func find(id: UUID) -> PairedDevice? {
        record.withLock { $0?.device(id.uuidString) }
    }

    func add(_ device: PairedDevice) throws {
        guard device.isValid else { throw StoreError.invalidDevice }
        try update { value in
            guard value.devices[device.id.uuidString] == nil else { throw StoreError.duplicateDevice }
            value.devices[device.id.uuidString] = try PropertyListEncoder().encode(device)
        }
    }

    func remove(id: UUID) throws -> Bool {
        try update { $0.devices.removeValue(forKey: id.uuidString) != nil }
    }

    public func removeInvalidDevices() throws {
        try update { value in
            value.devices = value.devices.filter { value.device($0.key) != nil }
        }
    }

    private func update<T: Sendable>(_ change: @Sendable (inout Record) throws -> T) throws -> T {
        try record.withLock { saved in
            guard var value = saved else { throw StoreError.invalidIdentity }
            let result = try change(&value)
            guard saved?.devices != value.devices else { return result }
            let data = try PropertyListEncoder().encode(value)
            try check(keychain { SecItemUpdate(query as CFDictionary, [kSecValueData: data] as CFDictionary) })
            saved = value
            return result
        }
    }

    private func check(_ status: OSStatus) throws {
        switch status {
        case errSecSuccess: return
        case errSecAuthFailed, errSecInteractionNotAllowed, errSecInteractionRequired: throw StoreError.accessRequired
        default: throw StoreError.keychain(status)
        }
    }

    // ログインキーチェーンの確認設定はプロセス共通のため、同期処理の間だけ切り替える。
    private static let interaction = NSLock()

    private func keychain(requestAccess: Bool = false, _ operation: () -> OSStatus) throws -> OSStatus {
        try Self.interaction.withLock {
            if requestAccess { return operation() }
            var allowed: DarwinBoolean = false
            try check(SecKeychainGetUserInteractionAllowed(&allowed))
            if !allowed.boolValue { return operation() }
            try check(SecKeychainSetUserInteractionAllowed(false))
            defer { SecKeychainSetUserInteractionAllowed(true) }
            return operation()
        }
    }
}
