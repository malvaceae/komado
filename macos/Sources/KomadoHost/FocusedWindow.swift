import AppKit
import ApplicationServices
import KomadoCore
import ScreenCaptureKit

@MainActor
enum FocusedWindow {
    static func bringOnScreen(_ window: SCWindow, windows: [SCWindow], retained: AXUIElement? = nil) async throws -> SCWindow? {
        guard let pid = window.owningApplication?.processID else { return nil }
        let application = AXUIElementCreateApplication(pid)
        let element = WindowActions.element(for: window, among: windows)
            ?? WindowActions.retainedElement(retained, for: window, among: windows)
        if let element, !raise(element, in: application) { return nil }
        if window.isOnScreen, element.map({ bounds(of: $0) == window.frame }) ?? true { return window }
        if element == nil {
            let frontmost = NSWorkspace.shared.frontmostApplication?.processIdentifier == pid
            if !frontmost { _ = NSRunningApplication(processIdentifier: pid)?.activate(options: []) }
            if !WindowActions.selectFromWindowMenu(window, among: windows, application: application) && frontmost { return nil }
        }

        let deadline = ContinuousClock.now + .seconds(5)
        var raised = element != nil
        repeat {
            try Task.checkCancellation()
            let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
            guard let current = content.windows.first(where: { $0.windowID == window.windowID && $0.owningApplication?.processID == pid }) else { return nil }
            if current.isOnScreen, let focused = snapshot(), focused.processID == pid, focused.bounds == current.frame {
                return current
            }
            if !raised, let element = WindowActions.element(for: current, among: content.windows) {
                guard raise(element, in: application) else { return nil }
                raised = true
            }
            try await Task.sleep(for: .milliseconds(100))
        } while ContinuousClock.now < deadline
        return nil
    }

    private static func raise(_ window: AXUIElement, in application: AXUIElement) -> Bool {
        var minimized: CFTypeRef?
        if AXUIElementCopyAttributeValue(window, kAXMinimizedAttribute as CFString, &minimized) == .success,
           minimized as? Bool == true,
           AXUIElementSetAttributeValue(window, kAXMinimizedAttribute as CFString, kCFBooleanFalse) != .success { return false }
        _ = AXUIElementPerformAction(window, kAXRaiseAction as CFString)
        _ = AXUIElementSetAttributeValue(application, kAXFrontmostAttribute as CFString, kCFBooleanTrue)
        return true
    }

    static func isOnDisplay(_ bounds: CGRect) -> Bool {
        guard let focused = snapshot() else { return false }
        return bounds.contains(CGPoint(x: focused.bounds.midX, y: focused.bounds.midY))
    }

    static func snapshot(resolveAttachedSheet: Bool = false) -> (processID: Int32, bounds: CGRect, element: AXUIElement, resolvedSheet: Bool)? {
        guard let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier,
              let current = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)),
              let focused = resolveAttachedSheet ? windowOwningSheet(current) : current,
              let bounds = bounds(of: focused), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return (pid, bounds, focused, !CFEqual(current, focused))
    }

    static func replaceSelectedText(_ text: String, of window: AXUIElement, sheetOnly: Bool) -> Bool? {
        if sheetOnly {
            guard #available(macOS 14.2, *) else { return nil }
        }
        guard let pid = processID(of: window) else { return nil }
        let application = AXUIElementCreateApplication(pid)
        let selectedText = kAXSelectedTextAttribute as CFString
        let target = element(kAXFocusedUIElementAttribute, of: application).flatMap { field -> AXUIElement? in
            let fieldRole = role(of: field)
            guard processID(of: field) == pid,
                  fieldRole == kAXTextFieldRole as String || (!sheetOnly && fieldRole == kAXTextAreaRole as String),
                  let owner = windowAncestor(of: field, requiresSheet: sheetOnly), CFEqual(owner, window) else { return nil }
            var writable: DarwinBoolean = false
            guard AXUIElementIsAttributeSettable(field, selectedText, &writable) == .success, writable.boolValue else { return nil }
            return field
        }
        if !sheetOnly {
            guard let current = element(kAXFocusedWindowAttribute, of: application), let focused = windowOwningSheet(current),
                  CFEqual(focused, window), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return false }
        }
        guard let field = target else { return nil }
        guard let focused = element(kAXFocusedUIElementAttribute, of: application), CFEqual(focused, field),
              NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return false }
        // フォーカスが移っても、文字の挿入先が変わらないよう入力欄を指定する。
        return AXUIElementSetAttributeValue(field, selectedText, text as CFString) == .success
    }

    static func cancelAttachedSheet(of window: AXUIElement) -> Bool {
        guard let pid = processID(of: window), let sheet = focusedSheet(of: window, processID: pid) else { return false }
        var actions: CFArray?
        if AXUIElementCopyActionNames(sheet, &actions) == .success,
           let names = actions as? [String], names.contains(kAXCancelAction) {
            guard let focused = focusedSheet(of: window, processID: pid), CFEqual(focused, sheet) else { return false }
            return AXUIElementPerformAction(sheet, kAXCancelAction as CFString) == .success
        }
        guard let button = element(kAXCancelButtonAttribute, of: sheet) ?? savePanelCancelButton(of: sheet),
              role(of: button) == kAXButtonRole as String, processID(of: button) == pid,
              let focused = focusedSheet(of: window, processID: pid), CFEqual(focused, sheet) else { return false }
        return AXUIElementPerformAction(button, kAXPressAction as CFString) == .success
    }

    private static func focusedSheet(of window: AXUIElement, processID pid: Int32) -> AXUIElement? {
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid,
              let sheet = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)),
              role(of: sheet) == kAXSheetRole as String,
              let owner = windowOwningSheet(sheet), CFEqual(owner, window),
              NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return sheet
    }

    private static func savePanelCancelButton(of sheet: AXUIElement) -> AXUIElement? {
        // 標準の保存パネルはキャンセルボタンの識別子を公開する。
        guard string(kAXIdentifierAttribute, of: sheet) == "save-panel" else { return nil }
        var pending = [sheet]
        var visited: Set<AXUIElement> = []
        var match: AXUIElement?
        while let parent = pending.popLast() {
            guard visited.insert(parent).inserted else { continue }
            var value: CFTypeRef?
            guard AXUIElementCopyAttributeValue(parent, kAXChildrenAttribute as CFString, &value) == .success,
                  let children = value as? [AXUIElement] else { continue }
            for child in children {
                let childRole = role(of: child)
                if childRole == kAXButtonRole as String {
                    guard string(kAXIdentifierAttribute, of: child) == "CancelButton" else { continue }
                    if let match, !CFEqual(match, child) { return nil }
                    match = child
                } else if childRole != kAXWindowRole as String, childRole != kAXSheetRole as String {
                    pending.append(child)
                }
            }
        }
        return match
    }

    // メニューとポップオーバーにはAXWindowがない場合がある。
    static func processID(at point: CGPoint) -> Int32? {
        guard let hit = element(at: point) else { return nil }
        return processID(of: hit)
    }

    static func overlayOwner(at point: CGPoint, processID pid: Int32,
                             includesMenuBackground: Bool = false) -> (bounds: CGRect, element: AXUIElement)? {
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid,
              let item = element(at: point), processID(of: item) == pid else { return nil }
        let owner: AXUIElement?
        if let role = role(of: item), role == kAXMenuItemRole as String || (includesMenuBackground && role == kAXMenuRole as String) {
            owner = element(kAXTopLevelUIElementAttribute, of: item)
        } else {
            owner = windowAncestor(of: item)
        }
        guard let owner, let window = windowOwningSheet(owner),
              let current = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)),
              let focused = windowOwningSheet(current), CFEqual(window, focused), let bounds = bounds(of: window),
              NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return (bounds, window)
    }

    private static func windowOwningSheet(_ current: AXUIElement) -> AXUIElement? {
        guard #available(macOS 14.2, *), role(of: current) == kAXSheetRole as String else { return current }
        guard let owner = windowAncestor(of: current), let pid = processID(of: current),
              processID(of: owner) == pid else { return nil }
        return owner
    }

    private static func windowAncestor(of item: AXUIElement, requiresSheet: Bool = false) -> AXUIElement? {
        var current = item
        var visited: Set<AXUIElement> = []
        var foundSheet = false
        while visited.insert(current).inserted, let role = role(of: current) {
            if role == kAXPopoverRole as String { return requiresSheet ? nil : element(kAXWindowAttribute, of: current) }
            // 補助ウインドウのコントロールは、AXWindow属性とAXParentでたどり着くウインドウが異なることがある。
            if role == kAXWindowRole as String { return !requiresSheet || foundSheet ? current : nil }
            if role == kAXSheetRole as String { foundSheet = true }
            guard role != kAXApplicationRole as String,
                  let parent = element(kAXParentAttribute, of: current) else { return nil }
            current = parent
        }
        return nil
    }

    private static func role(of item: AXUIElement) -> String? {
        string(kAXRoleAttribute, of: item)
    }

    private static func string(_ name: String, of item: AXUIElement) -> String? {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(item, name as CFString, &value) == .success else { return nil }
        return value as? String
    }

    private static func element(_ name: String, of target: AXUIElement) -> AXUIElement? {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(target, name as CFString, &value) == .success,
              let value, CFGetTypeID(value) == AXUIElementGetTypeID() else { return nil }
        return (value as! AXUIElement)
    }

    private static func element(at point: CGPoint) -> AXUIElement? {
        guard point.x.isFinite, point.y.isFinite, Float(point.x).isFinite, Float(point.y).isFinite else { return nil }
        var element: AXUIElement?
        guard AXUIElementCopyElementAtPosition(AXUIElementCreateSystemWide(), Float(point.x), Float(point.y), &element) == .success else { return nil }
        return element
    }

    private static func processID(of element: AXUIElement) -> Int32? {
        var hitPID: pid_t = 0
        guard AXUIElementGetPid(element, &hitPID) == .success, hitPID > 0 else { return nil }
        return hitPID
    }

    static func bounds(of window: AXUIElement) -> CGRect? {
        accessibleWindowBounds(of: window)
    }
}
