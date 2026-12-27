import Foundation
import KomadoProtocol
import SwiftUI

@MainActor
final class AppModel: ObservableObject {
    enum RegistrationState: Equatable {
        case confirmReplacement, registering, unconfirmed, registered, alreadyRegistered
        case networkPermissionRequired, connectionUnavailable, verificationFailed, failed
        case macUpdateRequired, deviceUpdateRequired
        case removing, removed, removeFailed

        var retryable: Bool {
            self == .networkPermissionRequired || self == .connectionUnavailable || self == .verificationFailed
        }
    }

    private enum Request {
        case register(PairingInvitation, replacing: HostRecord?)
        case verify(HostRecord)
    }

    @Published private(set) var records = HostRecords.empty
    @Published private(set) var state: RegistrationState?
    @Published var scanning = false
    @Published private(set) var session: SessionModel?
    @Published var keyCleanupFailed = false

    // 開閉やウインドウの幅の変更で詳細画面が作り直されても、選択中のMacとの接続は保つ。
    var selected: HostRecord? {
        get { session?.host }
        set {
            guard newValue?.id != session?.host.id else { return }
            session?.close()
            session = newValue.map { SessionModel(host: $0) }
        }
    }

    let store = HostStore()
    private var request: Request?
    private var scanReplacing: HostRecord?

    var busy: Bool { state == .registering || state == .removing }
    var verifying: Bool { if case .verify = request { true } else { false } }
    var replacingHost: HostRecord? { if case let .register(_, host) = request { host } else { nil } }
    var scannedInvitation: PairingInvitation? { if case let .register(invitation, _) = request { invitation } else { nil } }

    init() {
        refresh()
        retryKeyCleanup()
    }

    func refresh() {
        records = store.snapshot()
        if let selected, !records.hosts.contains(where: { $0.id == selected.id }) {
            self.selected = nil
        }
    }

    func startScan(replacing host: HostRecord? = nil) {
        guard state == nil, !records.damaged, !records.unreadable, records.pending == nil else { return }
        scanReplacing = host
        scanning = true
    }

    // 接続画面から登録し直すときは、共有を閉じてから一覧で読み取りを始める。
    func reregister(_ host: HostRecord) {
        refresh()
        guard state == nil, records.pending == nil,
              let current = records.hosts.first(where: { $0.id == host.id }) else { return }
        selected = nil
        startScan(replacing: current)
    }

    func cancelScan() {
        scanning = false
        if state == nil { scanReplacing = nil }
    }

    func handleScan(_ invitation: PairingInvitation) {
        scanning = false
        guard state == nil else { return }
        let replacing = scanReplacing.flatMap { host in records.hosts.first { $0.id == host.id } }
        request = .register(invitation, replacing: replacing)
        if let replacing, replacing.fingerprint != invitation.fingerprint {
            state = .confirmReplacement
        } else {
            runRequest()
        }
    }

    func confirmReplacement() {
        if state == .confirmReplacement { runRequest() }
    }

    func verify(_ host: HostRecord) {
        guard state == nil else { return }
        scanReplacing = records.hosts.first { $0.id == host.id }
        request = .verify(host)
        runRequest()
    }

    func retry() {
        if state?.retryable == true { runRequest() }
    }

    func continueAfterSettings() {
        if state == .networkPermissionRequired { runRequest() }
    }

    func rescan() {
        let replacing = scanReplacing
        acknowledge()
        startScan(replacing: replacing)
    }

    func acknowledge() {
        guard !busy else { return }
        if state == .confirmReplacement || state == .registered || state == .alreadyRegistered { scanReplacing = nil }
        request = nil
        state = nil
    }

    func remove(_ host: HostRecord) {
        removeRegistration { $0.remove(host) }
    }

    func discardPending(_ host: HostRecord) {
        scanReplacing = nil
        removeRegistration { $0.finishRegistration(host, accepted: false) }
    }

    func removeInvalid(damaged: Bool) {
        removeRegistration { $0.removeInvalidEntries(damaged: damaged) }
    }

    func retryKeyCleanup() {
        keyCleanupFailed = !store.deleteUnusedKeys() && !store.snapshot().hasInvalidEntries
    }

    private func removeRegistration(_ change: (HostStore) -> Bool) {
        guard state == nil else { return }
        state = .removing
        let removed = change(store)
        refresh()
        if removed {
            retryKeyCleanup()
            state = nil
        } else {
            state = .removeFailed
        }
    }

    private func runRequest() {
        guard let request else { return }
        state = .registering
        Task {
            let result: RegistrationState = switch request {
            case let .register(invitation, replacing): await register(invitation, replacing: replacing)
            case let .verify(host): await verifyRegistration(host)
            }
            if !result.retryable { self.request = nil }
            refresh()
            retryKeyCleanup()
            // 結果を知らせる必要がないものは一覧の表示だけで伝える。
            state = result == .unconfirmed ? nil : result
        }
    }

    private func register(_ invitation: PairingInvitation, replacing: HostRecord?) async -> RegistrationState {
        let records = store.snapshot()
        if records.pending != nil { return .unconfirmed }
        if records.damaged || records.unreadable { return .failed }
        if records.hosts.contains(where: { $0.id != replacing?.id && $0.fingerprint == invitation.fingerprint }) {
            return .alreadyRegistered
        }
        guard let token = Hex.data(invitation.token) else { return .failed }
        let alias = DeviceSigningKey.makeAlias()
        guard store.reserveSigningKey(alias) else { return .failed }
        let key = DeviceSigningKey(alias: alias)
        let initial = HostEndpoint(address: invitation.host, port: invitation.port)
        let staged = StagedRegistration()
        let store = store
        do {
            let connection = try await HostConnector.pair(invitation: invitation, token: token, key: key) { deviceID, endpoint in
                let host = HostRecord(id: replacing?.id ?? UUID(), name: invitation.name, endpoint: initial, deviceID: deviceID,
                                      fingerprint: invitation.fingerprint, keyAlias: alias, lastConnectedAt: Date(),
                                      lastConnectedEndpoint: endpoint == initial ? nil : endpoint, pending: true)
                guard store.stageRegistration(host, replacing: replacing) else { throw HostConnectionError.unexpectedMessage }
                staged.host = host
            }
            await connection.close()
            guard let host = staged.host else { return .unconfirmed }
            return complete(host, accepted: true)
        } catch HostConnectionError.authenticationRejected {
            Diagnostics.failure("Macが登録を拒否")
            guard let host = staged.host else { return .failed }
            return complete(host, accepted: false)
        } catch let HostConnectionError.pairingConnectionUnavailable(error) {
            Diagnostics.failure("登録先のMacに接続できない", error)
            return connectionUnavailable(error)
        } catch let HostConnectionError.protocolMismatch(macNeedsUpdate) {
            Diagnostics.failure("通信仕様の版が異なる")
            if staged.host != nil { return .unconfirmed }
            return macNeedsUpdate ? .macUpdateRequired : .deviceUpdateRequired
        } catch {
            Diagnostics.failure("登録できない", error)
            return staged.host != nil ? .unconfirmed : .failed
        }
    }

    private func verifyRegistration(_ host: HostRecord) async -> RegistrationState {
        guard store.snapshot().pending?.sameRegistration(host) == true else { return .failed }
        let accepted: Bool
        do {
            let connection = try await HostConnector(store: store).connect(host, sharingID: UUID())
            await connection.close()
            accepted = true
        } catch HostConnectionError.authenticationRejected {
            accepted = false
        } catch let HostConnectionError.protocolMismatch(macNeedsUpdate) {
            return macNeedsUpdate ? .macUpdateRequired : .deviceUpdateRequired
        } catch {
            Diagnostics.failure("登録を確認できない", error)
            return HostConnectionError.isConnectionFailure(error) ? connectionUnavailable(error) : .verificationFailed
        }
        let result = complete(host, accepted: accepted)
        return result == .unconfirmed ? .verificationFailed : result
    }

    private func connectionUnavailable(_ error: Error) -> RegistrationState {
        if case HostConnectionError.localNetworkDenied = error { return .networkPermissionRequired }
        return .connectionUnavailable
    }

    private func complete(_ host: HostRecord, accepted: Bool) -> RegistrationState {
        guard store.finishRegistration(host, accepted: accepted) else { return .unconfirmed }
        return accepted ? .registered : .failed
    }
}

private final class StagedRegistration: @unchecked Sendable {
    private let lock = NSLock()
    private var value: HostRecord?

    var host: HostRecord? {
        get { lock.withLock { value } }
        set { lock.withLock { value = newValue } }
    }
}
