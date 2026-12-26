import Foundation
import KomadoProtocol
import UIKit

final class HostConnector: @unchecked Sendable {
    private let store: HostStore
    private let lock = NSLock()
    private var preferred: (id: UUID, endpoint: HostEndpoint)?

    init(store: HostStore = HostStore()) {
        self.store = store
    }

    static func pair(invitation: PairingInvitation, token: Data, key: DeviceSigningKey,
                     save: @escaping @Sendable (UUID, HostEndpoint) async throws -> Void) async throws -> HostConnection {
        guard let fingerprint = Hex.data(invitation.fingerprint) else { throw HostConnectionError.invalidEndpoint }
        let name = await deviceName()
        let initial = HostEndpoint(address: invitation.host, port: invitation.port)
        func attempt(_ endpoint: HostEndpoint) async throws -> HostConnection {
            try await HostConnection.pair(endpoint: endpoint, fingerprint: fingerprint, name: name, invitation: token, key: key) {
                try await save($0, endpoint)
            }
        }
        let failure: Error
        do {
            return try await attempt(initial)
        } catch let HostConnectionError.pairingConnectionUnavailable(error) {
            failure = HostConnectionError.pairingConnectionUnavailable(error)
        }
        for endpoint in await HostBrowser.discover(fingerprint: invitation.fingerprint) where endpoint != initial {
            try Task.checkCancellation()
            do {
                return try await attempt(endpoint)
            } catch HostConnectionError.pairingConnectionUnavailable {
            } catch HostConnectionError.certificateRejected {
            }
        }
        throw failure
    }

    func connect(_ registered: HostRecord, sharingID: UUID) async throws -> HostConnection {
        let host = try current(registered)
        guard let fingerprint = Hex.data(host.fingerprint) else { throw HostConnectionError.invalidEndpoint }
        let key = DeviceSigningKey(alias: host.keyAlias)
        var tried = Set<HostEndpoint>()
        var failure: Error?
        func attempt(_ endpoint: HostEndpoint, discovered: Bool) async throws -> HostConnection? {
            guard tried.insert(endpoint).inserted else { return nil }
            try Task.checkCancellation()
            do {
                let connection = try await HostConnection.reconnect(endpoint: endpoint, fingerprint: fingerprint, deviceID: host.deviceID,
                                                                    key: key, sharingID: sharingID)
                lock.withLock { preferred = (host.id, endpoint) }
                store.recordConnection(host, endpoint: endpoint)
                return connection
            } catch {
                Diagnostics.failure(discovered ? "探索したアドレスに接続できない" : "登録したアドレスに接続できない", error)
                guard Self.canTryAnotherAddress(error) else { throw error }
                // 登録した証明書と違うのは別の機器なので、Macのリセットではなく接続できなかったものとして扱う。
                let effective: Error = if discovered, case HostConnectionError.certificateRejected = error {
                    HostConnectionError.closed
                } else {
                    error
                }
                failure = Self.preferred(effective, over: failure)
                return nil
            }
        }
        let remembered = lock.withLock { preferred?.id == host.id ? preferred?.endpoint : nil }
        for endpoint in [remembered, host.lastConnectedEndpoint, host.endpoint].compactMap({ $0 }) {
            if let connection = try await attempt(endpoint, discovered: false) { return connection }
        }
        for endpoint in await HostBrowser.discover(fingerprint: host.fingerprint) {
            if let connection = try await attempt(endpoint, discovered: true) { return connection }
        }
        throw failure ?? HostConnectionError.closed
    }

    private func current(_ host: HostRecord) throws -> HostRecord {
        let records = store.snapshot()
        if host.pending, let pending = records.pending, pending.sameRegistration(host) { return pending }
        guard let current = records.hosts.first(where: { $0.id == host.id }) else {
            throw HostConnectionError.registrationUnavailable
        }
        return current
    }

    private static func canTryAnotherAddress(_ error: Error) -> Bool {
        if case HostConnectionError.certificateRejected = error { return true }
        return HostConnectionError.isConnectionFailure(error)
    }

    // 証明書の不一致は登録のやり直しが必要なので、単なる接続失敗より優先して知らせる。
    private static func preferred(_ error: Error, over previous: Error?) -> Error {
        guard let previous else { return error }
        return rank(error) >= rank(previous) ? error : previous
    }

    private static func rank(_ error: Error) -> Int {
        switch error {
        case HostConnectionError.certificateRejected: 2
        case HostConnectionError.localNetworkDenied: 1
        default: 0
        }
    }

    @MainActor
    private static func deviceName() -> String {
        UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone"
    }
}
