import Foundation

struct ConnectionRateLimit {
    private static let capacity = 10
    private static let window: Duration = .seconds(60)
    private var arrivals: [Duration] = []

    mutating func admit(at now: Duration) -> Duration? {
        arrivals.removeAll { $0 + Self.window <= now }
        guard arrivals.count < Self.capacity else { return arrivals[0] + Self.window - now }
        arrivals.append(now)
        return nil
    }

    mutating func confirmAuthentication() {
        _ = arrivals.popLast()
    }
}
