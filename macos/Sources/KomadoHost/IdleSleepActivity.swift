import Foundation

final class IdleSleepActivity {
    private var activity: (any NSObjectProtocol)?

    init(reason: String, keepsDisplayAwake: Bool = false) {
        let options: ProcessInfo.ActivityOptions = keepsDisplayAwake ? [.idleSystemSleepDisabled, .idleDisplaySleepDisabled] : .idleSystemSleepDisabled
        activity = ProcessInfo.processInfo.beginActivity(options: options, reason: reason)
    }

    func end() {
        guard let current = activity else { return }
        activity = nil
        ProcessInfo.processInfo.endActivity(current)
    }

    deinit { end() }
}
