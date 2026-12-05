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
            let content = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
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

    static func isOnDisplay(_ bounds: CGRect, resolveMenu: Bool = false) -> Bool {
        guard let focused = snapshot(resolveMenu: resolveMenu) else { return false }
        return bounds.contains(CGPoint(x: focused.bounds.midX, y: focused.bounds.midY))
    }

    static func snapshot(resolveAttachedSheet: Bool = false, resolveMenu: Bool = false)
        -> (processID: Int32, bounds: CGRect, element: AXUIElement, resolvedSheet: Bool)? {
        guard let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier else { return nil }
        guard let current = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)) else {
            guard resolveMenu,
                  let menu = ControlWindowSnapshot.onScreen(onlyPopupMenus: true)?.first(where: { $0.processID == pid }) else { return nil }
            let center = CGPoint(x: menu.bounds.midX, y: menu.bounds.midY)
            guard ControlWindowSnapshot.at(center) == menu,
                  let owner = overlayOwner(at: center, processID: pid, includesMenuBackground: true) else { return nil }
            return (pid, owner.bounds, owner.element, false)
        }
        guard let focused = resolveAttachedSheet ? windowOwningSheet(current) : current,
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

    static func hasFocusedSheet(of window: AXUIElement, displayBounds: CGRect?) -> Bool {
        guard let pid = processID(of: window), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid,
              let sheet = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)),
              role(of: sheet) == kAXSheetRole as String,
              let owner = windowOwningSheet(sheet), CFEqual(owner, window) else { return false }
        if let displayBounds {
            guard let sheetBounds = bounds(of: sheet),
                  displayBounds.contains(CGPoint(x: sheetBounds.midX, y: sheetBounds.midY)) else { return false }
        }
        return NSWorkspace.shared.frontmostApplication?.processIdentifier == pid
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
        let itemRole = role(of: item)
        let isMenu = itemRole == kAXMenuItemRole as String || (includesMenuBackground && itemRole == kAXMenuRole as String)
        let application = AXUIElementCreateApplication(pid)
        let menuOwner = isMenu ? element(kAXTopLevelUIElementAttribute, of: item) : nil
        let owner: AXUIElement?
        if isMenu {
            owner = menuOwner ?? {
                let menu = itemRole == kAXMenuRole as String ? item : element(kAXParentAttribute, of: item)
                return menu.flatMap { expandedPopUpWindow(for: $0, application: application, processID: pid) }
            }()
        } else { owner = windowAncestor(of: item) }
        guard let owner, let window = windowOwningSheet(owner),
              role(of: window) == kAXWindowRole as String, processID(of: window) == pid,
              let bounds = bounds(of: window) else { return nil }
        let current = element(kAXFocusedWindowAttribute, of: application)
        // Finderはメニューの表示中にフォーカス中のウインドウの参照を外す。
        if menuOwner == nil || current != nil {
            guard let current, let focused = windowOwningSheet(current), CFEqual(window, focused) else { return nil }
        }
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return (bounds, window)
    }

    private static func expandedPopUpWindow(for menu: AXUIElement,
                                            application: AXUIElement, processID pid: Int32) -> AXUIElement? {
        // WebKitの選択メニューは、メニュー側のアクセシビリティ情報に所属先を持たない。
        guard role(of: menu) == kAXMenuRole as String, processID(of: menu) == pid,
              let button = element(kAXFocusedUIElementAttribute, of: application),
              role(of: button) == kAXPopUpButtonRole as String, processID(of: button) == pid,
              let window = element(kAXWindowAttribute, of: button),
              let buttonBounds = bounds(of: button), let menuBounds = bounds(of: menu),
              menuBounds.intersects(buttonBounds) else { return nil }
        var expanded: CFTypeRef?
        guard AXUIElementCopyAttributeValue(button, kAXExpandedAttribute as CFString, &expanded) == .success,
              expanded as? Bool == true else { return nil }
        return window
    }

    static func windowOwningSheet(_ current: AXUIElement) -> AXUIElement? {
        guard #available(macOS 14.2, *), role(of: current) == kAXSheetRole as String else { return current }
        guard let owner = windowAncestor(of: current), let pid = processID(of: current),
              processID(of: owner) == pid else { return nil }
        return owner
    }

    static func attachedSheetBounds(of window: AXUIElement, processID pid: Int32) -> [CGRect] {
        guard #available(macOS 14.2, *), processID(of: window) == pid else { return [] }
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(window, kAXChildrenAttribute as CFString, &value) == .success,
              let children = value as? [AXUIElement] else { return [] }
        return children.compactMap { child in
            guard role(of: child) == kAXSheetRole as String else { return nil }
            return bounds(of: child)
        }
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
