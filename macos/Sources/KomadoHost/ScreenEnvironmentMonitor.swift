import AppKit
import CoreGraphics
import Foundation

struct CaptureDisplay: Equatable {
    let id: CGDirectDisplayID
    let bounds: CGRect
    let pixels: CGSize
    let rotation: Double
    let mirrored: Bool

    static func current(_ id: CGDirectDisplayID) -> Self? {
        guard id != 0, CGDisplayIsActive(id) != 0 else { return nil }
        let mode = CGDisplayCopyDisplayMode(id)
        let pixels = CGSize(width: mode?.pixelWidth ?? CGDisplayPixelsWide(id), height: mode?.pixelHeight ?? CGDisplayPixelsHigh(id))
        return Self(id: id, bounds: CGDisplayBounds(id), pixels: pixels,
                    rotation: CGDisplayRotation(id), mirrored: CGDisplayIsInMirrorSet(id) != 0)
    }
}

final class ScreenEnvironmentMonitor: @unchecked Sendable {
    enum Change { case inactiveSession, displayUnavailable, configurationChanged, applicationActivated }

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
            (application, NSApplication.didChangeScreenParametersNotification, .configurationChanged),
            (workspace, NSWorkspace.didActivateApplicationNotification, .applicationActivated),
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
