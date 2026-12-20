import CryptoKit
import Foundation
import Security

public actor PairingTokenStore {
    public enum IssueError: Error, Equatable {
        case randomGenerationFailed
    }

    private struct Pending {
        let authenticator: HMAC<SHA256>.MAC
        let expiresAt: Duration
        var failures: [String: Int] = [:]
    }

    private static let domain = Data("komado.pairing-token.v1\0".utf8)
    private static let lifetime: Duration = .seconds(120)
    private static let maximumFailures = 5
    private let now: @Sendable () -> Duration
    private let makeToken: @Sendable () throws -> Data
    private var pending: Pending?

    public init() {
        let clock = ContinuousClock()
        let start = clock.now
        self.now = { start.duration(to: clock.now) }
        self.makeToken = {
            var bytes = [UInt8](repeating: 0, count: 32)
            guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
                throw IssueError.randomGenerationFailed
            }
            return Data(bytes)
        }
    }

    init(now: @escaping @Sendable () -> Duration, makeToken: @escaping @Sendable () throws -> Data) {
        self.now = now
        self.makeToken = makeToken
    }

    public func issue() throws -> Data {
        pending = nil
        let token = try makeToken()
        guard token.count == 32 else { throw IssueError.randomGenerationFailed }
        let key = SymmetricKey(data: token)
        let authenticator = HMAC<SHA256>.authenticationCode(for: Self.domain, using: key)
        pending = Pending(authenticator: authenticator, expiresAt: now() + Self.lifetime)
        return token
    }

    // 誤りは接続元ごとに数え、他の接続元が試行を重ねても正しい端末の登録を妨げない。
    public func consume(_ candidate: Data, source: String) -> Bool {
        guard var invitation = pending else { return false }
        guard invitation.expiresAt > now() else { pending = nil; return false }
        guard invitation.failures[source, default: 0] < Self.maximumFailures else { return false }
        let valid: Bool
        if candidate.count == 32 {
            valid = HMAC<SHA256>.isValidAuthenticationCode(
                invitation.authenticator, authenticating: Self.domain, using: SymmetricKey(data: candidate)
            )
        } else {
            valid = false
        }
        if valid {
            pending = nil
            return true
        }
        invitation.failures[source, default: 0] += 1
        pending = invitation
        return false
    }

    public func invalidate() {
        pending = nil
    }
}
