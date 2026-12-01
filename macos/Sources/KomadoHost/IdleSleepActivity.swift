import Foundation

final class IdleSleepActivity {
    private var activity: (any NSObjectProtocol)?

    init(reason: String = "Komado screen sharing") {
        activity = ProcessInfo.processInfo.beginActivity(options: .idleSystemSleepDisabled, reason: reason)
    }

    func end() {
        guard let current = activity else { return }
        activity = nil
        ProcessInfo.processInfo.endActivity(current)
    }

    deinit { end() }
}
