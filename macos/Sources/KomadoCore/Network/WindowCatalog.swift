import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
@preconcurrency import ScreenCaptureKit

struct WindowSelection: Equatable, Sendable {
    let info: WindowInfo
    var processID: Int32 { Int32(info.applicationID) }
}

/// Window titles are sent only to an authenticated peer and are never logged.
@MainActor
public enum WindowCatalog {
    enum CatalogError: Error { case unavailable }

    static func all() async throws -> [WindowSelection] {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        let canInspectWindows = AXIsProcessTrusted()
        var applications: [Int32: (selectable: Bool, windows: [(CGRect, String?)]?, accessory: Bool)] = [:]
        var result: [WindowSelection] = []
        var ids = Set<UInt32>()
        for window in content.windows {
            guard let selection = selection(window) else { continue }
            let processID = selection.processID
            let application: (selectable: Bool, windows: [(CGRect, String?)]?, accessory: Bool)
            if let cached = applications[processID] {
                application = cached
            } else {
                application = NSRunningApplication(processIdentifier: processID).map {
                    let selectable = $0.activationPolicy != .prohibited
                    return (selectable, selectable ? accessibleWindows(for: $0, canInspectWindows: canInspectWindows) : nil,
                            $0.activationPolicy == .accessory)
                } ?? (false, nil, false)
                applications[processID] = application
            }
            guard application.selectable else { continue }
            let matching = application.windows?.filter { $0.0 == window.frame }
            if application.accessory {
                if !window.isOnScreen && matching?.isEmpty != false { continue }
                if window.windowLayer != 0 && matching?.contains(where: { $0.1 == kAXStandardWindowSubrole as String }) != true { continue }
            } else if !window.isOnScreen, let matching, matching.isEmpty {
                continue
            }
            guard ids.insert(selection.info.id).inserted else { throw CatalogError.unavailable }
            result.append(selection)
            guard result.count <= Int(UInt16.max) else { throw CatalogError.unavailable }
        }
        return result.sorted {
            if $0.info.onScreen != $1.info.onScreen { return $0.info.onScreen }
            if $0.info.application != $1.info.application { return $0.info.application < $1.info.application }
            if $0.info.title != $1.info.title { return $0.info.title < $1.info.title }
            return $0.info.id < $1.info.id
        }
    }

    static func matches(_ expected: WindowSelection) async throws -> Bool {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
        return content.windows.contains { matches(window: $0, info: expected.info, processID: expected.processID) }
    }

    private static func accessibleWindows(for application: NSRunningApplication, canInspectWindows: Bool) -> [(CGRect, String?)]? {
        guard canInspectWindows else { return nil }
        let element = AXUIElementCreateApplication(application.processIdentifier)
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(element, kAXWindowsAttribute as CFString, &value) == .success,
              let windows = value as? [AXUIElement] else { return nil }
        var result: [(CGRect, String?)] = []
        for window in windows {
            guard let bounds = accessibleWindowBounds(of: window) else { return nil }
            var value: CFTypeRef?
            _ = AXUIElementCopyAttributeValue(window, kAXSubroleAttribute as CFString, &value)
            result.append((bounds, value as? String))
        }
        return result
    }

    public static func matches(window: SCWindow, info: WindowInfo, processID: Int32) -> Bool {
        window.windowID == info.id && window.owningApplication?.processID == processID
    }

    private static func selection(_ window: SCWindow) -> WindowSelection? {
        guard let owner = window.owningApplication, owner.processID > 0, window.windowID > 0,
              window.frame.width.isFinite, window.frame.height.isFinite,
              window.frame.width >= 2, window.frame.height >= 2,
              window.frame.width <= 65_535, window.frame.height <= 65_535 else { return nil }
        let info = WindowInfo(id: window.windowID, width: UInt32(window.frame.width.rounded(.up)),
                              height: UInt32(window.frame.height.rounded(.up)),
                              application: catalogLabel(owner.applicationName, fallback: "アプリ"),
                              title: catalogLabel(window.title ?? "", fallback: "タイトルなし"), onScreen: window.isOnScreen,
                              applicationID: UInt32(owner.processID))
        return WindowSelection(info: info)
    }

}

func catalogLabel(_ input: String, fallback: String) -> String {
    var result = ""
    for scalar in input.unicodeScalars.prefix(512) {
        if scalar.value < 32 || (0x7f...0x9f).contains(scalar.value) { continue }
        let character = String(scalar)
        if result.utf8.count + character.utf8.count > 96 { break }
        result.append(character)
    }
    let trimmed = result.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? fallback : trimmed
}
