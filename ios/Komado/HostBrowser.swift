import Foundation
import Network

enum HostBrowser {
    static func matches(_ serviceName: String, fingerprint: String) -> Bool {
        serviceName.lowercased() == "komado-" + fingerprint.prefix(40).lowercased()
    }

    static func discover(fingerprint: String) async -> [HostEndpoint] {
        let collector = DiscoveryCollector()
        let browser = NWBrowser(for: .bonjour(type: "_komado._tcp", domain: "local."), using: .tcp)
        browser.stateUpdateHandler = { state in
            switch state {
            case .failed, .waiting: collector.finish()
            default: break
            }
        }
        browser.browseResultsChangedHandler = { results, _ in
            for result in results {
                guard case let .service(serviceName, _, _, _) = result.endpoint,
                      matches(serviceName, fingerprint: fingerprint), collector.begin(result.endpoint) else { continue }
                Task {
                    if let endpoint = await resolve(result.endpoint) { collector.add(endpoint) }
                }
            }
        }
        browser.start(queue: DispatchQueue(label: "me.mallows.komado.browse"))
        await withTaskCancellationHandler {
            await collector.wait()
        } onCancel: {
            collector.finish()
        }
        browser.cancel()
        return collector.endpoints
    }

    private static func resolve(_ endpoint: NWEndpoint) async -> HostEndpoint? {
        await withCheckedContinuation { continuation in
            let connection = NWConnection(to: endpoint, using: .tcp)
            let gate = ResumeGate<HostEndpoint?>()
            gate.attach(continuation)
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    if let remote = connection.currentPath?.remoteEndpoint, case let .hostPort(host, port) = remote {
                        gate.resume(HostEndpoint(address: "\(host)", port: port.rawValue))
                    } else {
                        gate.resume(nil)
                    }
                    connection.cancel()
                case .failed, .cancelled:
                    gate.resume(nil)
                default:
                    break
                }
            }
            connection.start(queue: DispatchQueue(label: "me.mallows.komado.resolve"))
            DispatchQueue.global().asyncAfter(deadline: .now() + 2) {
                gate.resume(nil)
                connection.cancel()
            }
        }
    }
}

private final class ResumeGate<Value: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var resumed = false
    private var continuation: CheckedContinuation<Value, Never>?

    func attach(_ continuation: CheckedContinuation<Value, Never>) {
        lock.lock()
        self.continuation = continuation
        lock.unlock()
    }

    func resume(_ value: Value) {
        lock.lock()
        defer { lock.unlock() }
        guard !resumed, let continuation else { return }
        resumed = true
        self.continuation = nil
        continuation.resume(returning: value)
    }
}

// 同じ名前の広告が複数あると最初の応答が目的のMacとは限らないため、最初の応答の後も少し待って集める。
private final class DiscoveryCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var found: [HostEndpoint] = []
    private var started = Set<String>()
    private var firstAt: ContinuousClock.Instant?
    private var finished = false

    var endpoints: [HostEndpoint] {
        lock.lock()
        defer { lock.unlock() }
        return found
    }

    func begin(_ endpoint: NWEndpoint) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return !finished && started.insert("\(endpoint)").inserted
    }

    func add(_ endpoint: HostEndpoint) {
        lock.lock()
        defer { lock.unlock() }
        guard !finished, !found.contains(endpoint) else { return }
        if found.isEmpty { firstAt = .now }
        found.append(endpoint)
    }

    func finish() {
        lock.lock()
        finished = true
        lock.unlock()
    }

    func wait(limit: Duration = .seconds(4), settle: Duration = .seconds(1)) async {
        let deadline = ContinuousClock.now + limit
        while true {
            let done = lock.withLock {
                let done = finished || ContinuousClock.now >= deadline || firstAt.map { ContinuousClock.now >= $0 + settle } == true
                if done { finished = true }
                return done
            }
            if done { return }
            try? await Task.sleep(for: .milliseconds(50))
        }
    }
}
