import Foundation
import Network
import os

// 画面、入力、クリップボードの内容とアドレスを含み得るエラーの文言は記録せず、状態の変化と失敗の種類だけを残す。
enum Diagnostics {
    static let client = Logger(subsystem: "me.mallows.komado", category: "client")

    static func notice(_ message: String) {
        client.notice("\(message, privacy: .public)")
    }

    static func failure(_ message: String, _ error: Error? = nil) {
        let text = error.map { "\(message): \(describe($0))" } ?? message
        client.error("\(text, privacy: .public)")
    }

    static func describe(_ error: Error) -> String {
        switch error {
        case let error as HostConnectionError:
            switch error {
            case let .sessionEnded(reason): "HostConnectionError.sessionEnded(\(reason.rawValue))"
            case let .permissionRequired(permission): "HostConnectionError.permissionRequired(\(permission.rawValue))"
            case let .protocolMismatch(macNeedsUpdate): "HostConnectionError.protocolMismatch(macNeedsUpdate: \(macNeedsUpdate))"
            case let .pairingConnectionUnavailable(cause): "HostConnectionError.pairingConnectionUnavailable < \(describe(cause))"
            case .invalidEndpoint, .certificateRejected, .authenticationRejected, .sessionInactive,
                 .catalogUnavailable, .unexpectedMessage, .watchStopped, .offerCancelled, .localNetworkDenied,
                 .registrationUnavailable, .closed:
                "HostConnectionError.\(error)"
            }
        case let error as NWError:
            switch error {
            case let .posix(code): "NWError.posix(\(code.rawValue))"
            case let .dns(code): "NWError.dns(\(code))"
            case let .tls(status): "NWError.tls(\(status))"
            default: "NWError"
            }
        default:
            "\(type(of: error))(\((error as NSError).code))"
        }
    }
}
