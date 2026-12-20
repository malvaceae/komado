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
        // 端末は証明書を指紋で照合するため、期限で接続を止めない。RFC 5280の期限なしの値を使う。
        let certificate = try Certificate(
            version: .v3,
            serialNumber: .init(),
            publicKey: signingKey.publicKey,
            notValidBefore: Self.unboundedValidity.lowerBound,
            notValidAfter: Self.unboundedValidity.upperBound,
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

    static let unboundedValidity: ClosedRange<Date> = {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC")!
        let start = calendar.date(from: DateComponents(year: 2000, month: 1, day: 1))!
        let end = calendar.date(from: DateComponents(year: 9999, month: 12, day: 31, hour: 23, minute: 59, second: 59))!
        return start...end
    }()

    func makeIdentity() throws -> HostTLSIdentity {
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
        ]
        guard let key = try? P256.Signing.PrivateKey(rawRepresentation: privateKey),
              let signingKey = SecKeyCreateWithData(key.x963Representation as CFData, attributes as CFDictionary, nil),
              let secCertificate = SecCertificateCreateWithData(nil, certificateDER as CFData),
              let certificate = try? Certificate(secCertificate),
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
