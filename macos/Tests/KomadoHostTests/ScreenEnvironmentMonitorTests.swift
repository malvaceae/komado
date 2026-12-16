import AppKit
import Foundation
import XCTest
@testable import KomadoHost

private final class Changes: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [ScreenEnvironmentMonitor.Change] = []
    func append(_ change: ScreenEnvironmentMonitor.Change) { lock.withLock { recorded.append(change) } }
    var values: [ScreenEnvironmentMonitor.Change] { lock.withLock { recorded } }
}

final class ScreenEnvironmentMonitorTests: XCTestCase {
    @MainActor
    func testExpectedNotificationsAndObserverRemoval() {
        let workspace = NotificationCenter(), application = NotificationCenter(), changes = Changes()
        var monitor: ScreenEnvironmentMonitor? = ScreenEnvironmentMonitor(workspace: workspace, application: application) { changes.append($0) }
        XCTAssertNotNil(monitor)
        workspace.post(name: NSWorkspace.sessionDidResignActiveNotification, object: nil)
        workspace.post(name: NSWorkspace.willSleepNotification, object: nil)
        workspace.post(name: NSWorkspace.willPowerOffNotification, object: nil)
        workspace.post(name: NSWorkspace.screensDidSleepNotification, object: nil)
        application.post(name: NSApplication.didChangeScreenParametersNotification, object: nil)
        workspace.post(name: NSWorkspace.didActivateApplicationNotification, object: nil)
        application.post(name: .NSApplicationProtectedDataWillBecomeUnavailable, object: nil)
        let expected: [ScreenEnvironmentMonitor.Change] = [
            .inactiveSession, .displayUnavailable, .displayUnavailable, .displayUnavailable,
            .configurationChanged, .applicationActivated, .inactiveSession,
        ]
        XCTAssertEqual(changes.values, expected)
        monitor = nil
        workspace.post(name: NSWorkspace.willSleepNotification, object: nil)
        workspace.post(name: NSWorkspace.willPowerOffNotification, object: nil)
        workspace.post(name: NSWorkspace.screensDidSleepNotification, object: nil)
        application.post(name: NSApplication.didChangeScreenParametersNotification, object: nil)
        workspace.post(name: NSWorkspace.didActivateApplicationNotification, object: nil)
        application.post(name: .NSApplicationProtectedDataWillBecomeUnavailable, object: nil)
        XCTAssertEqual(changes.values, expected)
    }
}
