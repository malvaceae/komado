import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
@preconcurrency import ScreenCaptureKit

struct WindowSelection: Equatable, Sendable {
    let info: WindowInfo
    let bundleIdentifier: String
    var processID: Int32 { Int32(info.applicationID) }
}

@MainActor
public enum WindowCatalog {
    enum CatalogError: Error { case unavailable }

    static func all() async throws -> [WindowSelection] {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        return try selections(in: content.windows).sorted {
            if $0.info.onScreen != $1.info.onScreen { return $0.info.onScreen }
            if $0.info.application != $1.info.application { return $0.info.application < $1.info.application }
            if $0.info.title != $1.info.title { return $0.info.title < $1.info.title }
            return $0.info.id < $1.info.id
        }
    }

    public static func shareableWindow(for processID: Int32, among windows: [SCWindow]) throws -> SCWindow? {
        let owned = windows.filter { $0.owningApplication?.processID == processID }
        let eligible = Set(try selections(in: owned).map(\.info.id))
        return owned.first { $0.isOnScreen && eligible.contains($0.windowID) }
            ?? owned.first { eligible.contains($0.windowID) }
    }

    private static func selections(in windows: [SCWindow]) throws -> [WindowSelection] {
        let canInspectWindows = AXIsProcessTrusted()
        let normalLayer = Int(CGWindowLevelForKey(.normalWindow))
        let standardSubrole = kAXStandardWindowSubrole as String
        let normalWindows = Dictionary(grouping: windows.filter { $0.windowLayer == normalLayer },
                                       by: { $0.owningApplication?.processID })
        var policies: [Int32: NSApplication.ActivationPolicy] = [:]
        var geometry: [Int32: [(bounds: CGRect, element: AXUIElement)]] = [:]
        var onScreen: [[String: Any]]?
        var result: [WindowSelection] = []
        var ids = Set<UInt32>()
        for window in windows {
            let title = catalogLabel(window.title ?? "", fallback: "")
            guard let selection = selection(window, title: title) else { continue }
            let processID = selection.processID
            let policy = policies[processID] ?? NSRunningApplication(processIdentifier: processID)?.activationPolicy ?? .prohibited
            policies[processID] = policy
            guard policy != .prohibited else { continue }
            let hasNormalLayer = window.windowLayer == normalLayer
            let needsStandardWindow = policy == .accessory && !hasNormalLayer
            if title.isEmpty || needsStandardWindow || (!window.isOnScreen && (!hasNormalLayer || policy == .accessory)) {
                guard canInspectWindows else { continue }
                if geometry[processID] == nil { geometry[processID] = windowGeometry(for: processID) }
                let candidates = geometry[processID] ?? []
                guard !candidates.isEmpty else { continue }
                var bounds = window.frame
                // 収録一覧に移動前の座標が残ることがあるため、表示中の通常ウインドウは現在位置で照合する。
                if hasNormalLayer, window.isOnScreen {
                    if onScreen == nil {
                        onScreen = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
                            as? [[String: Any]] ?? []
                    }
                    bounds = onScreenWindowBounds(id: window.windowID, processID: processID, in: onScreen ?? []) ?? bounds
                }
                var matches = candidates.lazy.compactMap { entry -> String? in
                    guard entry.bounds == bounds, let subrole = windowSubrole(entry.element),
                          subrole == standardSubrole || (!needsStandardWindow &&
                            (subrole == kAXDialogSubrole as String || subrole == kAXFloatingWindowSubrole as String)) else { return nil }
                    return subrole
                }.makeIterator()
                guard let subrole = matches.next() else { continue }
                // AXで対応先が1件しか見つからないときは、同じ位置に重なる通常のレイヤーを優先する。
                if subrole == standardSubrole, !hasNormalLayer, normalWindows[processID]?.contains(where: {
                    $0.frame == window.frame && $0.isOnScreen == window.isOnScreen && ($0.title ?? "") == (window.title ?? "")
                }) == true, matches.next() == nil { continue }
            }
            guard ids.insert(selection.info.id).inserted else { throw CatalogError.unavailable }
            result.append(selection)
            guard result.count <= Int(UInt16.max) else { throw CatalogError.unavailable }
        }
        return result
    }

    static func matches(_ expected: WindowSelection) async throws -> Bool {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        return content.windows.contains { matches(window: $0, info: expected.info, processID: expected.processID) }
    }

    private static func windowGeometry(for processID: Int32) -> [(bounds: CGRect, element: AXUIElement)] {
        let element = AXUIElementCreateApplication(processID)
        return (accessibleWindows(of: element) ?? []).compactMap { window in
            guard let bounds = accessibleWindowBounds(of: window) else { return nil }
            return (bounds, window)
        }
    }

    private static func onScreenWindowBounds(id: CGWindowID, processID: Int32, in windows: [[String: Any]]) -> CGRect? {
        guard let info = windows.first(where: {
                  ($0[kCGWindowNumber as String] as? NSNumber)?.uint32Value == id &&
                      ($0[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == processID
              }),
              let bounds = info[kCGWindowBounds as String] as? [String: Any] else { return nil }
        return CGRect(dictionaryRepresentation: bounds as CFDictionary)
    }

    private static func windowSubrole(_ window: AXUIElement) -> String? {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(window, kAXSubroleAttribute as CFString, &value) == .success else { return nil }
        return value as? String
    }

    public static func matches(window: SCWindow, info: WindowInfo, processID: Int32) -> Bool {
        window.windowID == info.id && window.owningApplication?.processID == processID
    }

    private static func selection(_ window: SCWindow, title: String) -> WindowSelection? {
        guard let owner = window.owningApplication, owner.processID > 0, window.windowID > 0,
              window.frame.width.isFinite, window.frame.height.isFinite,
              window.frame.width >= 2, window.frame.height >= 2,
              window.frame.width <= 65_535, window.frame.height <= 65_535 else { return nil }
        let info = WindowInfo(id: window.windowID, width: UInt32(window.frame.width.rounded(.up)),
                              height: UInt32(window.frame.height.rounded(.up)),
                              application: catalogLabel(owner.applicationName, fallback: "アプリ"),
                              title: title.isEmpty ? "タイトルなし" : title, onScreen: window.isOnScreen,
                              applicationID: UInt32(owner.processID))
        return WindowSelection(info: info, bundleIdentifier: owner.bundleIdentifier)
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
