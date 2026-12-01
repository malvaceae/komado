import CryptoKit
import Foundation

public enum DeviceSignatureVerifier {
    private static let domain = Data("komado.device-auth.v1\0".utf8)

    // Androidから受け取るP-256公開鍵はX.509のSubjectPublicKeyInfo、署名はASN.1 DER形式。
    public static func verify(publicKeyDER: Data, challenge: Data, signatureDER: Data) -> Bool {
        guard challenge.count == 32, (1...128).contains(publicKeyDER.count),
              (1...72).contains(signatureDER.count),
              let publicKey = try? P256.Signing.PublicKey(derRepresentation: publicKeyDER),
              let signature = try? P256.Signing.ECDSASignature(derRepresentation: signatureDER) else {
            return false
        }
        var message = domain
        message.append(challenge)
        return publicKey.isValidSignature(signature, for: message)
    }
}
