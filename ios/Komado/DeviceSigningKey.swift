import CryptoKit
import Foundation
import Security

struct DeviceSigningKey: Sendable {
    private static let domain = Data("komado.device-auth.v1\0".utf8)
    let alias: String

    init(alias: String) {
        self.alias = alias
    }

    private static let aliasPrefix = "me.mallows.komado."

    static func makeAlias() -> String {
        aliasPrefix + UUID().uuidString.lowercased()
    }

    static func validAlias(_ value: String) -> Bool {
        guard value.hasPrefix(aliasPrefix) else { return false }
        let suffix = value.dropFirst(aliasPrefix.count)
        return UUID(uuidString: String(suffix))?.uuidString.lowercased() == String(suffix)
    }

    func publicKeyDER() throws -> Data {
        try loadOrCreate().publicKey.derRepresentation
    }

    func sign(challenge: Data) throws -> Data {
        guard challenge.count == 32 else { throw KeyError.invalidChallenge }
        var message = Self.domain
        message.append(challenge)
        return try loadOrCreate().signature(for: message).derRepresentation
    }

    @discardableResult
    func delete() -> Bool {
        let status = SecItemDelete(query() as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }

    private func loadOrCreate() throws -> P256.Signing.PrivateKey {
        if let stored = try load() { return stored }
        let key = P256.Signing.PrivateKey()
        try save(key)
        return key
    }

    private func load() throws -> P256.Signing.PrivateKey? {
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query(returningData: true) as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = item as? Data else { throw KeyError.unavailable }
        return try P256.Signing.PrivateKey(rawRepresentation: data)
    }

    private func save(_ key: P256.Signing.PrivateKey) throws {
        var attributes = query()
        attributes[kSecValueData as String] = key.rawRepresentation
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(attributes as CFDictionary, nil)
        guard status == errSecSuccess else { throw KeyError.unavailable }
    }

    private func query(returningData: Bool = false) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "me.mallows.komado.device-key",
            kSecAttrAccount as String: alias,
        ]
        if returningData {
            query[kSecReturnData as String] = true
            query[kSecMatchLimit as String] = kSecMatchLimitOne
        }
        return query
    }

    enum KeyError: Error { case unavailable, invalidChallenge }
}
