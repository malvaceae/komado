import AppKit
import Foundation

final class ScreenEnvironmentMonitor: @unchecked Sendable {
    enum Change { case inactiveSession, displayUnavailable }

    private var registrations: [(NotificationCenter, NSObjectProtocol)] = []

    @MainActor
    init(workspace: NotificationCenter = NSWorkspace.shared.notificationCenter,
         application: NotificationCenter = .default,
         onChange: @escaping @Sendable (Change) -> Void) {
        let notifications: [(NotificationCenter, Notification.Name, Change)] = [
            (workspace, NSWorkspace.sessionDidResignActiveNotification, .inactiveSession),
            (application, .NSApplicationProtectedDataWillBecomeUnavailable, .inactiveSession),
            (workspace, NSWorkspace.willSleepNotification, .displayUnavailable),
            (workspace, NSWorkspace.willPowerOffNotification, .displayUnavailable),
            (workspace, NSWorkspace.screensDidSleepNotification, .displayUnavailable),
            (application, NSApplication.didChangeScreenParametersNotification, .displayUnavailable),
        ]
        for (center, name, change) in notifications {
            let token = center.addObserver(forName: name, object: nil, queue: nil) { _ in onChange(change) }
            registrations.append((center, token))
        }
    }

    deinit {
        for (center, token) in registrations { center.removeObserver(token) }
    }
}
