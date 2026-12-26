import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
import KomadoCore

struct ControlWindowSnapshot: Equatable {
    let id: UInt32
    let processID: Int32
    let bounds: CGRect
}

extension ControlWindowSnapshot {
    static func onScreen(whereLayer include: (CGWindowLevel) -> Bool = { _ in true }) -> [ControlWindowSnapshot]? {
        guard let raw = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
            as? [[String: Any]] else { return nil }
        return raw.compactMap { info in
            guard let level = info[kCGWindowLayer as String] as? NSNumber, include(level.int32Value) else { return nil }
            return Self(info: info)
        }
    }

    // 入力ソースの表示がはみ出すと、AXの作成通知より先に拡大された映像が届くことがある。
    func extendsToInputIndicator(_ mapping: CaptureFrameMapping, previous: CaptureFrameMapping? = nil) -> Bool {
        guard let size = mapping.sourceSize, size.width > bounds.width || size.height > bounds.height,
              let current = Self.window(withID: id), current.processID == processID, current.bounds.size == bounds.size else { return false }
        // 表示が消えた後にも同じ寸法のフレームが届く。親自体のリサイズとは区別する。
        if previous == mapping { return true }
        guard let panels = Self.onScreen(whereLayer: { $0 == CGWindowLevelForKey(.floatingWindow) }) else { return false }
        for panel in panels where panel.processID == processID && current.bounds.intersects(panel.bounds) &&
            mapping.sourceSizeMatches(current.bounds.union(panel.bounds).size) {
            let windows = accessibleWindows(of: AXUIElementCreateApplication(processID)) ?? []
            return windows.contains { accessibleWindowBounds(of: $0) == panel.bounds && WindowOverlay.identify($0) == .inputIndicator }
        }
        return false
    }

    @MainActor
    static func at(_ point: CGPoint) -> ControlWindowSnapshot? {
        guard point.x.isFinite, point.y.isFinite else { return nil }
        // 主画面の左上を原点とするQuartzと、左下を原点とするAppKitではY軸の向きが逆になる。
        let appKitPoint = CGPoint(x: point.x, y: CGDisplayBounds(CGMainDisplayID()).height - point.y)
        let number = NSWindow.windowNumber(at: appKitPoint, belowWindowWithWindowNumber: 0)
        guard let id = CGWindowID(exactly: number) else { return nil }
        return window(withID: id)
    }

    static func window(withID id: CGWindowID) -> ControlWindowSnapshot? {
        windowState(withID: id)?.window
    }

    typealias State = (window: ControlWindowSnapshot, isOnScreen: Bool, title: String?)

    static func windowState(withID id: CGWindowID) -> State? {
        guard id != kCGNullWindowID,
              let descriptions = CGWindowListCopyWindowInfo(.optionIncludingWindow, id) as? [[String: Any]],
              let info = descriptions.first, let hit = Self(info: info), hit.id == id else { return nil }
        return (hit, info[kCGWindowIsOnscreen as String] as? Bool == true, info[kCGWindowName as String] as? String)
    }

    private init?(info: [String: Any]) {
        guard let id = (info[kCGWindowNumber as String] as? NSNumber)?.uint32Value,
              let pid = (info[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value,
              let dictionary = info[kCGWindowBounds as String] as? [String: Any],
              let bounds = CGRect(dictionaryRepresentation: dictionary as CFDictionary),
              [bounds.minX, bounds.minY, bounds.width, bounds.height, bounds.maxX, bounds.maxY].allSatisfy(\.isFinite),
              bounds.width > 0, bounds.height > 0 else { return nil }
        let alpha = (info[kCGWindowAlpha as String] as? NSNumber)?.doubleValue ?? 1
        guard alpha.isFinite, alpha > 0 else { return nil }
        self.init(id: id, processID: pid, bounds: bounds)
    }
}

struct WindowControlSafety {
    let target: ControlWindowSnapshot
    let accessibilityElement: AXUIElement?

    init(target: ControlWindowSnapshot, accessibilityElement: AXUIElement? = nil) {
        self.target = target
        self.accessibilityElement = accessibilityElement
    }

    func currentTarget(in windows: [ControlWindowSnapshot]) -> ControlWindowSnapshot? {
        let matches = windows.filter { $0.id == target.id }
        guard matches.count == 1, let current = matches.first, current.processID == target.processID else { return nil }
        return current
    }

    @MainActor
    func canStart(_ action: PointerInput.Action) -> Bool {
        guard let accessibilityElement else { return true }
        // 同じアプリがウインドウIDを再利用しても、閉じたウインドウへの操作を新しく始めない。
        switch action {
        case .click, .drag(.begin), .scroll: return !WindowActions.isClosed(accessibilityElement)
        case .move, .drag(.move), .drag(.end): return true
        }
    }

    func permits(point: CGPoint, hit: ControlWindowSnapshot?, windows: [ControlWindowSnapshot]) -> Bool {
        guard let current = currentTarget(in: windows), current == hit else { return false }
        return point.x.isFinite && point.y.isFinite && current.bounds.contains(point)
    }

    func matchesFocusedWindow(focusedProcessID: Int32, focusedBounds: CGRect, focusedElement: AXUIElement? = nil,
                              windows: [ControlWindowSnapshot]) -> Bool {
        guard let current = currentTarget(in: windows), focusedProcessID == current.processID,
              focusedBounds == current.bounds else { return false }
        if let accessibilityElement {
            guard let focusedElement else { return false }
            return CFEqual(accessibilityElement, focusedElement)
        }
        return windows.filter { $0.processID == current.processID && $0.bounds == current.bounds }.count == 1
    }

    @MainActor
    func captureBounds(for current: ControlWindowSnapshot, mapping: CaptureFrameMapping,
                       windows: [ControlWindowSnapshot], attachedPanel: FocusedWindow.Panel? = nil) -> CGRect? {
        if let attachedPanel, attachedPanel.captureBounds != current.bounds,
           mapping.sourceSize == nil || mapping.sourceSizeMatches(attachedPanel.captureBounds.size) {
            guard attachedPanel.window.processID == current.processID, windows.contains(attachedPanel.window),
                  current.bounds.union(attachedPanel.bounds) == attachedPanel.captureBounds else { return nil }
            return CGRect(origin: attachedPanel.captureBounds.origin, size: mapping.sourceSize ?? attachedPanel.captureBounds.size)
        }
        guard let size = mapping.sourceSize else { return current.bounds }
        var bounds = current.bounds
        if !mapping.sourceSizeMatches(bounds.size) {
            var displayID = CGDirectDisplayID(0)
            var count: UInt32 = 0
            if CGGetDisplaysWithPoint(CGPoint(x: bounds.midX, y: bounds.midY), 1, &displayID, &count) == .success,
               count == 1 {
                let display = CGDisplayBounds(displayID)
                // フルスクリーンでは、ウインドウの上にツールバーを含めてディスプレイ全体が収録されることがある。
                if display.contains(bounds), bounds.minX == display.minX, bounds.maxX == display.maxX,
                   bounds.maxY == display.maxY, mapping.sourceSizeMatches(display.size) {
                    return CGRect(origin: display.origin, size: size)
                }
            }
            // ScreenCaptureKitの画面上の矩形は、シートがはみ出しても親ウインドウの範囲を返す。
            let owner = accessibilityElement ?? FocusedWindow.snapshot(resolveAttachedSheet: true)?.element
            if let owner, let ownerBounds = FocusedWindow.bounds(of: owner),
               matchesFocusedWindow(focusedProcessID: current.processID, focusedBounds: ownerBounds,
                                    focusedElement: owner, windows: windows) {
                let sheets = FocusedWindow.attachedSheetBounds(of: owner, processID: current.processID)
                for sheet in sheets where windows.contains(where: { $0.processID == current.processID && $0.bounds == sheet }) {
                    bounds = bounds.union(sheet)
                }
                if mapping.sourceSizeMatches(bounds.size) { return CGRect(origin: bounds.origin, size: size) }
                if let indicator = FocusedWindow.selectionIndicator(of: owner, target: current, windows: windows) {
                    bounds = bounds.union(indicator.bounds)
                    if mapping.sourceSizeMatches(bounds.size) { return CGRect(origin: bounds.origin, size: size) }
                }
            }
            // メニューの影まで収録されるため、親ウインドウの左上が映像の原点とは限らない。
            guard let menus = ControlWindowSnapshot.onScreen(whereLayer: { $0 == CGWindowLevelForKey(.popUpMenuWindow) }) else { return nil }
            for menu in menus where menu.processID == current.processID {
                let center = CGPoint(x: menu.bounds.midX, y: menu.bounds.midY)
                guard ControlWindowSnapshot.at(center) == menu,
                      let owner = FocusedWindow.overlayOwner(at: center, processID: menu.processID, includesMenuBackground: true),
                      matchesFocusedWindow(focusedProcessID: menu.processID, focusedBounds: owner.bounds,
                                           focusedElement: owner.element, windows: windows) else { continue }
                bounds = bounds.union(menu.bounds)
            }
            guard mapping.sourceSizeMatches(bounds.size) else { return nil }
        }
        return CGRect(origin: bounds.origin, size: size)
    }
}

struct ApplicationControlSafety {
    let processID: Int32

    func display(for windows: [ControlWindowSnapshot], among displays: [CaptureDisplay],
                 preferring selected: ControlWindowSnapshot?, keeping current: CaptureDisplay? = nil) -> CaptureDisplay? {
        let locations = windows.compactMap { window -> (UInt32, CaptureDisplay)? in
            guard window.processID == processID else { return nil }
            let center = CGPoint(x: window.bounds.midX, y: window.bounds.midY)
            if let display = displays.first(where: { $0.bounds.contains(center) }) { return (window.id, display) }
            let overlaps = displays.compactMap { display -> (CGFloat, CaptureDisplay)? in
                let area = window.bounds.intersection(display.bounds)
                return area.isEmpty ? nil : (area.width * area.height, display)
            }
            return overlaps.max { $0.0 < $1.0 }.map { (window.id, $0.1) }
        }
        if let current, locations.contains(where: { $0.1 == current }) { return current }
        if let selected, selected.processID == processID,
           let preferred = locations.first(where: { $0.0 == selected.id }) { return preferred.1 }
        return locations.first?.1
    }

    func permits(hitProcessID: Int32) -> Bool { hitProcessID == processID }

    func isCovered(at point: CGPoint, by hit: ControlWindowSnapshot, windows: [ControlWindowSnapshot]) -> Bool {
        hit.processID != processID && hit.bounds.contains(point) &&
            windows.contains { $0.processID == processID && $0.bounds.contains(point) }
    }

    func permitsKeyboard(focusedProcessID: Int32, focusedBounds: CGRect, displayBounds: CGRect) -> Bool {
        focusedProcessID == processID && displayBounds.contains(CGPoint(x: focusedBounds.midX, y: focusedBounds.midY))
    }
}
