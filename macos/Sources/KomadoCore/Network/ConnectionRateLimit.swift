import Foundation
import Network

struct ConnectionRateLimit {
    private static let capacity = 10
    private static let window: Duration = .seconds(60)
    private var arrivals: [String: [Duration]] = [:]

    mutating func admit(_ source: String, at now: Duration) -> Bool {
        arrivals = arrivals.compactMapValues { times in
            let recent = times.filter { $0 + Self.window > now }
            return recent.isEmpty ? nil : recent
        }
        guard arrivals[source, default: []].count < Self.capacity else { return false }
        arrivals[source, default: []].append(now)
        return true
    }

    mutating func confirmAuthentication(_ source: String) {
        _ = arrivals[source]?.popLast()
    }

    static func source(of endpoint: NWEndpoint) -> String {
        guard case let .hostPort(host, _) = endpoint else { return "\(endpoint)" }
        switch host {
        case let .ipv4(address): return "\(address)"
        case let .ipv6(address):
            if let mapped = address.asIPv4 { return "\(mapped)" }
            // IPv6では1台がプレフィックス内のアドレスを自由に使えるため、/64単位で数える。
            return address.rawValue.prefix(8).map { String(format: "%02x", $0) }.joined() + "::/64"
        case let .name(name, _): return name.lowercased()
        @unknown default: return "\(host)"
        }
    }
}
