import CryptoKit
import Foundation
import Security
import X509

public struct HostTLSIdentity {
    public let identity: SecIdentity
    public let certificateDER: Data
    public let fingerprintSHA256: Data
}

public struct HostTLSIdentityStore {
    public enum StoreError: Error, Equatable {
        case alreadyExists
        case incompleteOrInvalid
        case keychain(OSStatus)
        case keyGenerationFailed
    }

    private let service: String
    private let keyTag: Data
    private let account = "certificate-v1"

    public init() {
        self.init(service: "me.mallows.komado.host-tls")
    }

    init(service: String) {
        self.service = service
        self.keyTag = Data("\(service).private-key".utf8)
    }

    // 作成に失敗しても予約を残し、次回起動時に登録済みの証明書が別のものに置き換わるのを防ぐ。
    public func create() throws -> HostTLSIdentity {
        var reservation = certificateQuery()
        reservation[kSecValueData as String] = Data([0])
        let status = SecItemAdd(reservation as CFDictionary, nil)
        guard status != errSecDuplicateItem else { throw StoreError.alreadyExists }
        guard status == errSecSuccess else { throw StoreError.keychain(status) }

        let previousKeyStatus = SecItemCopyMatching(keyQuery() as CFDictionary, nil)
        guard previousKeyStatus != errSecSuccess else { throw StoreError.incompleteOrInvalid }
        guard previousKeyStatus == errSecItemNotFound else { throw StoreError.keychain(previousKeyStatus) }

        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256,
            kSecPrivateKeyAttrs as String: [
                kSecAttrIsPermanent as String: true,
                kSecAttrApplicationTag as String: keyTag,
            ],
        ]
        var error: Unmanaged<CFError>?
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, &error) else {
            throw StoreError.keyGenerationFailed
        }
        let signingKey = try Certificate.PrivateKey(key)
        let name = try DistinguishedName { CommonName("Komado host") }
        let now = Date()
        let certificate = try Certificate(
            version: .v3,
            serialNumber: .init(),
            publicKey: signingKey.publicKey,
            notValidBefore: now.addingTimeInterval(-300),
            notValidAfter: now.addingTimeInterval(365 * 5 * 24 * 60 * 60),
            issuer: name,
            subject: name,
            signatureAlgorithm: .ecdsaWithSHA256,
            extensions: Certificate.Extensions {
                Critical(BasicConstraints.notCertificateAuthority)
                Critical(KeyUsage(digitalSignature: true))
                try ExtendedKeyUsage([.serverAuth])
            },
            issuerPrivateKey: signingKey
        )
        let secCertificate = try SecCertificate.makeWithCertificate(certificate)
        let der = SecCertificateCopyData(secCertificate) as Data
        let result = try assemble(certificateDER: der, expectedKey: key)
        let update = [kSecValueData as String: der]
        let updateStatus = SecItemUpdate(certificateQuery() as CFDictionary, update as CFDictionary)
        guard updateStatus == errSecSuccess else { throw StoreError.keychain(updateStatus) }
        return result
    }

    // ログインキーチェーンの確認表示はプロセス単位で切り替わる。接続受付前の同期処理に限る。
    @MainActor
    public func loadForRestoration() throws -> HostTLSIdentity? {
        var allowed: DarwinBoolean = false
        let status = SecKeychainGetUserInteractionAllowed(&allowed)
        guard status == errSecSuccess else { throw StoreError.keychain(status) }
        guard allowed.boolValue else { return try load() }
        let disabled = SecKeychainSetUserInteractionAllowed(false)
        guard disabled == errSecSuccess else { throw StoreError.keychain(disabled) }
        defer { SecKeychainSetUserInteractionAllowed(true) }
        return try load()
    }

    public func load() throws -> HostTLSIdentity? {
        var query = certificateQuery()
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            let keyStatus = SecItemCopyMatching(keyQuery() as CFDictionary, nil)
            if keyStatus == errSecItemNotFound { return nil }
            if keyStatus == errSecSuccess { throw StoreError.incompleteOrInvalid }
            throw StoreError.keychain(keyStatus)
        }
        guard status == errSecSuccess else { throw StoreError.keychain(status) }
        guard let der = result as? Data, der.count > 1 else { throw StoreError.incompleteOrInvalid }
        var queryForKey = keyQuery()
        queryForKey[kSecReturnRef as String] = true
        var keyResult: CFTypeRef?
        let keyStatus = SecItemCopyMatching(queryForKey as CFDictionary, &keyResult)
        guard keyStatus != errSecItemNotFound else { throw StoreError.incompleteOrInvalid }
        guard keyStatus == errSecSuccess else { throw StoreError.keychain(keyStatus) }
        guard let keyResult, CFGetTypeID(keyResult) == SecKeyGetTypeID() else { throw StoreError.incompleteOrInvalid }
        let key = keyResult as! SecKey
        return try assemble(certificateDER: der, expectedKey: key)
    }

    // 証明書を交換する前に接続の受付を止め、以前の証明書で登録した端末を解除する。
    public func replace() throws -> HostTLSIdentity {
        for query in [keyQuery(), certificateQuery()] {
            let status = SecItemDelete(query as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw StoreError.keychain(status) }
        }
        return try create()
    }

    private func assemble(certificateDER: Data, expectedKey: SecKey) throws -> HostTLSIdentity {
        guard let secCertificate = SecCertificateCreateWithData(nil, certificateDER as CFData),
              let certificate = try? Certificate(secCertificate),
              certificate.notValidBefore <= Date(), certificate.notValidAfter > Date(),
              certificate.issuer == certificate.subject,
              certificate.publicKey.isValidSignature(certificate.signature, for: certificate) else {
            throw StoreError.incompleteOrInvalid
        }
        var identity: SecIdentity?
        let identityStatus = SecIdentityCreateWithCertificate(nil, secCertificate, &identity)
        guard identityStatus == errSecSuccess else { throw StoreError.keychain(identityStatus) }
        guard let identity else { throw StoreError.incompleteOrInvalid }
        var identityKey: SecKey?
        let keyStatus = SecIdentityCopyPrivateKey(identity, &identityKey)
        guard keyStatus == errSecSuccess else { throw StoreError.keychain(keyStatus) }
        guard let identityKey,
              let actualPublic = SecKeyCopyPublicKey(identityKey),
              let expectedPublic = SecKeyCopyPublicKey(expectedKey),
              let actualData = SecKeyCopyExternalRepresentation(actualPublic, nil) as Data?,
              let expectedData = SecKeyCopyExternalRepresentation(expectedPublic, nil) as Data?,
              actualData == expectedData else { throw StoreError.incompleteOrInvalid }
        return HostTLSIdentity(identity: identity, certificateDER: certificateDER,
                               fingerprintSHA256: Data(SHA256.hash(data: certificateDER)))
    }

    private func certificateQuery() -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }

    private func keyQuery() -> [String: Any] {
        [kSecClass as String: kSecClassKey,
         kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
         kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
         kSecAttrApplicationTag as String: keyTag]
    }
}
