import Foundation
import os

enum Diagnostics {
    static let client = Logger(subsystem: "me.mallows.komado", category: "client")

    static func notice(_ message: String) {
        client.notice("\(message, privacy: .public)")
    }

    static func failure(_ message: String) {
        client.error("\(message, privacy: .public)")
    }
}
