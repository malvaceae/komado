import CryptoKit
import Foundation
import Security
import X509

public struct HostTLSIdentity {
    public let identity: SecIdentity
    public let certificateDER: Data
    public let fingerprintSHA256: Data
}

struct HostCredentials: Codable, Sendable {
    private let privateKey: Data
    private let certificateDER: Data

    init() throws {
        let key = P256.Signing.PrivateKey()
        privateKey = key.rawRepresentation
        let signingKey = Certificate.PrivateKey(key)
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
        certificateDER = SecCertificateCopyData(secCertificate) as Data
    }

    func makeIdentity() throws -> HostTLSIdentity {
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
        ]
        guard let key = try? P256.Signing.PrivateKey(rawRepresentation: privateKey),
              let signingKey = SecKeyCreateWithData(key.x963Representation as CFData, attributes as CFDictionary, nil),
              let secCertificate = SecCertificateCreateWithData(nil, certificateDER as CFData),
              let certificate = try? Certificate(secCertificate),
              certificate.notValidBefore <= Date(), certificate.notValidAfter > Date(),
              certificate.issuer == certificate.subject,
              certificate.publicKey == Certificate.PublicKey(key.publicKey),
              certificate.publicKey.isValidSignature(certificate.signature, for: certificate),
              let identity = SecIdentityCreate(nil, secCertificate, signingKey) else {
            throw PairingStore.StoreError.invalidIdentity
        }
        return HostTLSIdentity(identity: identity, certificateDER: certificateDER,
                               fingerprintSHA256: Data(SHA256.hash(data: certificateDER)))
    }
}
