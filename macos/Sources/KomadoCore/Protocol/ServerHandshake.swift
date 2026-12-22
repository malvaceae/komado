import Foundation
import KomadoProtocol

public actor ServerHandshake {
    private enum Mode { case pairing, authentication(UUID) }
    private enum State {
        case initial
        case processing(UUID)
        case awaitingProof(Mode)
        case authenticated(PairedDevice, UUID?)
        case closed
    }

    private let sessionID: UUID
    private let source: String
    private let pairing: PairingCoordinator
    private let authentication: DeviceAuthenticationCoordinator
    private var state: State = .initial

    public init(sessionID: UUID, source: String, pairing: PairingCoordinator, authentication: DeviceAuthenticationCoordinator) {
        self.sessionID = sessionID
        self.source = source
        self.pairing = pairing
        self.authentication = authentication
    }

    public func receive(_ message: SignalMessage) async -> SignalMessage? {
        switch (state, message) {
        case (.initial, let .pair(name, invitation, publicKey)):
            let operation = UUID()
            state = .processing(operation)
            do {
                let challenge = try await pairing.begin(sessionID: sessionID, invitation: invitation,
                                                        name: name, publicKeyDER: publicKey, source: source)
                guard isProcessing(operation) else { await pairing.cancel(sessionID: sessionID); return nil }
                guard let challenge else { await close(); return .rejected }
                state = .awaitingProof(.pairing)
                return .pairingChallenge(deviceID: challenge.deviceID, challenge.challenge)
            } catch {
                guard isProcessing(operation) else { await pairing.cancel(sessionID: sessionID); return nil }
                await close()
                return .rejected
            }
        case (.initial, let .authenticate(deviceID, sharingID)):
            let operation = UUID()
            state = .processing(operation)
            do {
                let challenge = try await authentication.issue(sessionID: sessionID, deviceID: deviceID)
                guard isProcessing(operation) else { await authentication.cancel(sessionID: sessionID); return nil }
                guard let challenge else { await close(); return .rejected }
                state = .awaitingProof(.authentication(sharingID))
                return .challenge(challenge)
            } catch {
                guard isProcessing(operation) else { await authentication.cancel(sessionID: sessionID); return nil }
                await close()
                return .rejected
            }
        case let (.awaitingProof(mode), .proof(signature)):
            let operation = UUID()
            state = .processing(operation)
            do {
                let device: PairedDevice?
                let sharingID: UUID?
                switch mode {
                case .pairing:
                    device = try await pairing.finish(sessionID: sessionID, signatureDER: signature)
                    sharingID = nil
                case let .authentication(id):
                    device = try await authentication.authenticate(sessionID: sessionID, signatureDER: signature)
                    sharingID = id
                }
                guard isProcessing(operation) else { await close(); return nil }
                guard let device else { await close(); return .rejected }
                state = .authenticated(device, sharingID)
                return .accepted(deviceID: device.id)
            } catch {
                guard isProcessing(operation) else { await close(); return nil }
                await close()
                return .rejected
            }
        case (.closed, _):
            return nil
        default:
            await close()
            return .rejected
        }
    }

    public func authenticatedSession() -> (device: PairedDevice, sharingID: UUID?)? {
        if case let .authenticated(device, sharingID) = state { return (device, sharingID) }
        return nil
    }

    public func disconnect() async { await close() }

    private func isProcessing(_ operation: UUID) -> Bool {
        if case let .processing(current) = state { return current == operation }
        return false
    }

    private func close() async {
        state = .closed
        await pairing.cancel(sessionID: sessionID)
        await authentication.cancel(sessionID: sessionID)
    }
}
