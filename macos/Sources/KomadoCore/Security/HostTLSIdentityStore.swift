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
    public enum Item: Sendable { case certificate, privateKey }

    public enum StoreError: Error, Equatable {
        case alreadyExists
        case incompleteOrInvalid
        case accessRequired(Item)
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
        reservation[kSecAttrLabel as String] = "Komadoの接続用証明書"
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
                kSecAttrLabel as String: "Komadoの接続用秘密鍵",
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

    public func load() throws -> HostTLSIdentity? {
        guard let der = try certificateData() else {
            let status = SecItemCopyMatching(keyQuery() as CFDictionary, nil)
            if status == errSecItemNotFound { return nil }
            if status == errSecSuccess { throw StoreError.incompleteOrInvalid }
            throw StoreError.keychain(status)
        }
        let key = try signingKey()
        return try assemble(certificateDER: der, expectedKey: key)
    }

    public func requestAccess(to item: Item) throws {
        switch item {
        case .certificate: _ = try certificateData()
        case .privateKey: _ = try signingKey()
        }
    }

    private func certificateData() throws -> Data? {
        var query = certificateQuery()
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw accessError(status, for: .certificate) }
        guard let der = result as? Data, der.count > 1 else { throw StoreError.incompleteOrInvalid }
        return der
    }

    private func signingKey() throws -> SecKey {
        var query = keyQuery()
        query[kSecReturnRef as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status != errSecItemNotFound else { throw StoreError.incompleteOrInvalid }
        guard status == errSecSuccess else { throw accessError(status, for: .privateKey) }
        guard let result, CFGetTypeID(result) == SecKeyGetTypeID() else { throw StoreError.incompleteOrInvalid }
        let key = result as! SecKey
        // 鍵の参照だけでは署名の許可を確認できない。TLSの接続を受け付ける前に確かめる。
        var error: Unmanaged<CFError>?
        let message = Data("komado.host-tls.key-check.v1".utf8)
        guard SecKeyCreateSignature(key, .ecdsaSignatureMessageX962SHA256, message as CFData, &error) != nil else {
            let code = error.map { OSStatus(CFErrorGetCode($0.takeRetainedValue())) } ?? errSecInternalError
            throw accessError(code, for: .privateKey)
        }
        return key
    }

    private func accessError(_ status: OSStatus, for item: Item) -> StoreError {
        switch status {
        case errSecAuthFailed, errSecInteractionNotAllowed, errSecInteractionRequired: .accessRequired(item)
        default: .keychain(status)
        }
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
        guard let identity = SecIdentityCreate(nil, secCertificate, expectedKey) else {
            throw StoreError.incompleteOrInvalid
        }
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
