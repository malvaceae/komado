import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
import KomadoProtocol
@preconcurrency import ScreenCaptureKit

@MainActor
public final class WindowAccessibilityReference {
    public let element: AXUIElement

    init(_ element: AXUIElement) { self.element = element }
}

public struct WindowSelection: Equatable, Sendable {
    public let info: WindowInfo
    let bundleIdentifier: String
    public internal(set) var accessibility: WindowAccessibilityReference?
    public var processID: Int32 { Int32(info.applicationID) }

    @MainActor
    public func matches(_ window: SCWindow) -> Bool {
        guard window.windowID == info.id, let owner = window.owningApplication else { return false }
        return owner.processID == processID && owner.bundleIdentifier == bundleIdentifier
    }

    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.info == rhs.info && lhs.bundleIdentifier == rhs.bundleIdentifier
    }
}

@MainActor
public enum WindowCatalog {
    enum CatalogError: Error { case unavailable }
    private static let untitled = "タイトルなし"

    public static func displayTitle(_ title: String?) -> String {
        catalogLabel(title ?? "", fallback: untitled)
    }

    static func all(keepingAccessibilityReferences: Bool = true) async throws -> [WindowSelection] {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        return try await selections(in: content.windows, keepingAccessibilityReferences: keepingAccessibilityReferences).sorted {
            if $0.info.onScreen != $1.info.onScreen { return $0.info.onScreen }
            if $0.info.application != $1.info.application { return $0.info.application < $1.info.application }
            if $0.info.title != $1.info.title { return $0.info.title < $1.info.title }
            return $0.info.id < $1.info.id
        }
    }

    public static func shareableWindows(for processID: Int32, among windows: [SCWindow]) async throws -> [SCWindow] {
        let owned = windows.filter { $0.owningApplication?.processID == processID }
        let eligible = Set(try await selections(in: owned).map(\.info.id))
        return owned.filter { eligible.contains($0.windowID) }
    }

    private static func selections(in windows: [SCWindow], keepingAccessibilityReferences: Bool = false) async throws -> [WindowSelection] {
        let canInspectWindows = AXIsProcessTrusted()
        let normalLayer = Int(CGWindowLevelForKey(.normalWindow))
        let visibleIDs = NSWindow.windowNumbers(options: [.allApplications, .allSpaces]).map { Set($0.map(\.uint32Value)) }
        let standardSubrole = kAXStandardWindowSubrole as String
        let normalWindows = Dictionary(grouping: windows.filter { $0.windowLayer == normalLayer },
                                       by: { $0.owningApplication?.processID })
        let windowsByProcess = keepingAccessibilityReferences ? Dictionary(grouping: windows, by: { $0.owningApplication?.processID }) : [:]
        let titleCounts = windowsByProcess.mapValues { owned in
            owned.reduce(into: [String: Int]()) { counts, window in
                counts[catalogLabel(window.title ?? "", fallback: ""), default: 0] += 1
            }
        }
        var policies: [Int32: NSApplication.ActivationPolicy] = [:]
        var processes = Set<pid_t>()
        var candidates: [(window: SCWindow, selection: WindowSelection, inspect: Bool, standardOnly: Bool, reference: Bool)] = []
        for window in windows {
            let title = catalogLabel(window.title ?? "", fallback: "")
            guard let selection = selection(window, title: title) else { continue }
            let processID = selection.processID
            let policy = policies[processID] ?? NSRunningApplication(processIdentifier: processID)?.activationPolicy ?? .prohibited
            policies[processID] = policy
            guard policy != .prohibited else { continue }
            let hasNormalLayer = window.windowLayer == normalLayer
            let needsStandardWindow = policy == .accessory && !hasNormalLayer
            // 閉じたシートも収録一覧に残るため、どのデスクトップにもない候補は最小化中のものを含めてAXで照合する。
            let needsVisibilityCheck = !window.isOnScreen &&
                (policy == .accessory || visibleIDs?.contains(window.windowID) == false)
            let inspect = title.isEmpty || !hasNormalLayer || needsVisibilityCheck
            let reference = keepingAccessibilityReferences && canInspectWindows && (title.isEmpty || (titleCounts[processID]?[title] ?? 0) > 1)
            if inspect && !canInspectWindows { continue }
            // タイトル付きのポップアップも通常ウインドウと同じレイヤーに現れる。
            if inspect || reference || (canInspectWindows && window.isOnScreen && (normalWindows[processID]?.count ?? 0) > 1) {
                processes.insert(processID)
            }
            candidates.append((window, selection, inspect, needsStandardWindow, reference))
        }

        let geometry = await AccessibleWindowGeometry.read(processes: processes)
        try Task.checkCancellation()
        var onScreen: [[String: Any]]?
        var actionCandidates: [CGWindowID: AccessibleWindowGeometry] = [:]
        var result: [WindowSelection] = []
        var ids = Set<UInt32>()
        for (window, selection, inspect, needsStandardWindow, reference) in candidates {
            let processID = selection.processID
            let hasNormalLayer = window.windowLayer == normalLayer
            let entries = geometry[processID] ?? []
            var bounds = window.frame
            // 収録一覧に移動前の座標が残ることがあるため、表示中の通常ウインドウは現在位置で照合する。
            if !entries.isEmpty, hasNormalLayer, window.isOnScreen {
                if onScreen == nil {
                    onScreen = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
                        as? [[String: Any]] ?? []
                }
                bounds = windowBounds(id: window.windowID, processID: processID, in: onScreen ?? []) ?? bounds
            }
            let aligned = entries.filter { $0.bounds == bounds }
            if !aligned.isEmpty && aligned.allSatisfy({ $0.overlay != nil }) { continue }
            if !inspect, aligned.isEmpty, window.isOnScreen,
               entries.contains(where: { $0.containsDecoration(bounds, processID: processID) }) { continue }
            if inspect {
                var matches = aligned.lazy.compactMap { entry -> String? in
                    guard entry.overlay == nil, let subrole = entry.subrole,
                          subrole == standardSubrole || (!needsStandardWindow &&
                            (subrole == kAXDialogSubrole as String || subrole == kAXFloatingWindowSubrole as String)) else { return nil }
                    return subrole
                }.makeIterator()
                guard let subrole = matches.next() else { continue }
                // フルスクリーンの補助ウインドウは本体と別のタイトルでも同じ位置に残る。
                if !hasNormalLayer, subrole == standardSubrole, matches.next() == nil,
                   normalWindows[processID]?.contains(where: { $0.frame == bounds }) == true { continue }
            }
            if reference, aligned.count == 1, window.frame == bounds,
               windowsByProcess[processID]?.filter({ $0.frame == bounds }).count == 1 {
                actionCandidates[window.windowID] = aligned[0]
            }
            guard ids.insert(selection.info.id).inserted else { throw CatalogError.unavailable }
            result.append(selection)
            guard result.count <= Int(UInt16.max) else { throw CatalogError.unavailable }
        }
        guard !actionCandidates.isEmpty,
              let latest = CGWindowListCopyWindowInfo([.optionAll, .excludeDesktopElements], kCGNullWindowID)
                as? [[String: Any]] else { return result }
        // 各アプリへの照会が終わった後の位置と収録一覧の位置を照合する。
        return result.map { selection in
            guard let candidate = actionCandidates[selection.info.id],
                  windowBounds(id: selection.info.id, processID: selection.processID, in: latest) == candidate.bounds
            else { return selection }
            var confirmed = selection
            confirmed.accessibility = candidate.reference
            return confirmed
        }
    }

    static func matches(_ expected: WindowSelection) async throws -> Bool {
        guard CGPreflightScreenCaptureAccess() else { throw HostPermission.screenRecording }
        let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
        return content.windows.contains(where: expected.matches)
    }

    private static func windowBounds(id: CGWindowID, processID: Int32, in windows: [[String: Any]]) -> CGRect? {
        guard let info = windows.first(where: {
                  ($0[kCGWindowNumber as String] as? NSNumber)?.uint32Value == id &&
                      ($0[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == processID
              }),
              let bounds = info[kCGWindowBounds as String] as? [String: Any] else { return nil }
        return CGRect(dictionaryRepresentation: bounds as CFDictionary)
    }

    private static func selection(_ window: SCWindow, title: String) -> WindowSelection? {
        guard let owner = window.owningApplication, owner.processID > 0, window.windowID > 0,
              window.frame.width.isFinite, window.frame.height.isFinite,
              window.frame.width >= 2, window.frame.height >= 2,
              window.frame.width <= 65_535, window.frame.height <= 65_535 else { return nil }
        let info = WindowInfo(id: window.windowID, width: UInt32(window.frame.width.rounded(.up)),
                              height: UInt32(window.frame.height.rounded(.up)),
                              application: catalogLabel(owner.applicationName, fallback: "アプリ"),
                              title: title.isEmpty ? untitled : title, onScreen: window.isOnScreen,
                              applicationID: UInt32(owner.processID))
        return WindowSelection(info: info, bundleIdentifier: owner.bundleIdentifier)
    }
}

func catalogLabel(_ input: String, fallback: String) -> String {
    let label = String(input.unicodeScalars.filter { $0.value >= 32 && !(0x7f...0x9f).contains($0.value) })
        .trimmingCharacters(in: .whitespacesAndNewlines)
    guard !label.isEmpty else { return fallback }
    guard label.utf8.count > 96 else { return label }
    // ファイル名や末尾の番号を残し、同じ接頭辞を持つウインドウを区別する。
    let separator = "…"
    let available = 96 - separator.utf8.count
    var prefix = "", suffix = ""
    for character in label {
        let value = String(character)
        guard prefix.utf8.count + value.utf8.count <= available / 2 else { break }
        prefix += value
    }
    for character in label.reversed() {
        let value = String(character)
        guard prefix.utf8.count + value.utf8.count + suffix.utf8.count <= available else { break }
        suffix = value + suffix
    }
    return prefix + separator + suffix
}
