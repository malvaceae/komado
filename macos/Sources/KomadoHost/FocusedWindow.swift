import AppKit
import ApplicationServices
import Carbon.HIToolbox
import KomadoCore
import ScreenCaptureKit

@MainActor
enum FocusedWindow {
    static func bringOnScreen(_ window: SCWindow, windows: [SCWindow], retained: AXUIElement? = nil) async throws -> SCWindow? {
        guard let pid = window.owningApplication?.processID else { return nil }
        let application = AXUIElementCreateApplication(pid)
        let element = WindowActions.element(for: window, among: windows)
            ?? WindowActions.retainedElement(retained, for: window, among: windows)
            ?? WindowActions.childWindow(for: window, among: windows, application: application)
        if let element, !raise(element, in: application) { return nil }
        if window.isOnScreen, let element, bounds(of: element) == window.frame { return window }
        if element == nil {
            let frontmost = NSWorkspace.shared.frontmostApplication?.processIdentifier == pid
            if !frontmost { activate(pid) }
            if !WindowActions.selectFromWindowMenu(window, among: windows, application: application) {
                if window.isOnScreen { return window }
                if frontmost { return nil }
            }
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

    static func activate(_ pid: pid_t) {
        _ = NSRunningApplication(processIdentifier: pid)?.activate(options: [])
        // macOS 14以降は前面でないアプリからの前面化の依頼が無視されることがあるため、アクセシビリティでも前面にする。
        _ = AXUIElementSetAttributeValue(AXUIElementCreateApplication(pid), kAXFrontmostAttribute as CFString, kCFBooleanTrue)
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

    static func snapshot(resolveAttachedSheet: Bool = false, resolveMenu: Bool = false)
        -> (processID: Int32, bounds: CGRect, element: AXUIElement, resolvedSheet: Bool)? {
        guard let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier else { return nil }
        guard let current = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)) else {
            guard resolveMenu,
                  let menu = ControlWindowSnapshot.onScreen(whereLayer: { $0 == CGWindowLevelForKey(.popUpMenuWindow) })?
                    .first(where: { $0.processID == pid }) else { return nil }
            let center = CGPoint(x: menu.bounds.midX, y: menu.bounds.midY)
            guard ControlWindowSnapshot.at(center) == menu,
                  let owner = overlayOwner(at: center, processID: pid, includesMenuBackground: true) else { return nil }
            return (pid, owner.bounds, owner.element, false)
        }
        guard let focused = resolveAttachedSheet ? windowOwningSheet(current) : current,
              let bounds = bounds(of: focused), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return (pid, bounds, focused, !CFEqual(current, focused))
    }

    static func focusAfterClick(at point: CGPoint) async -> AXUIElement? {
        guard let hit = element(at: point), let pid = processID(of: hit), let role = role(of: hit) else { return nil }
        if role == kAXTextFieldRole as String || role == kAXTextAreaRole as String {
            return await waitForFocus(in: pid) { $0 == hit }
        }
        guard let field = element(kAXFocusedUIElementAttribute, of: AXUIElementCreateApplication(pid)),
              bounds(of: field)?.contains(point) == true else { return nil }
        return field
    }

    static func focusAfterTab(from previous: AXUIElement) async -> AXUIElement? {
        guard let pid = processID(of: previous) else { return nil }
        if let current = await waitForFocus(in: pid, matching: { $0 != previous }) { return current }
        // 複数行のエディタはTabを字下げに使い、同じ欄に留まることがある。
        return !Task.isCancelled && role(of: previous) == kAXTextAreaRole as String ? previous : nil
    }

    // CGEventの送信直後は、前の入力欄にフォーカスが残っていることがある。
    private static func waitForFocus(in pid: pid_t, matching matches: (AXUIElement) -> Bool) async -> AXUIElement? {
        let application = AXUIElementCreateApplication(pid)
        let deadline = ContinuousClock.now + .milliseconds(150)
        repeat {
            guard !Task.isCancelled else { return nil }
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == pid,
               let field = element(kAXFocusedUIElementAttribute, of: application), matches(field) { return field }
            do { try await Task.sleep(for: .milliseconds(5)) } catch { return nil }
        } while ContinuousClock.now < deadline
        return nil
    }

    static func prepareForInput(processID: pid_t) {
        // アプリのAXRoleを問い合わせて初めてページ内の入力欄を公開するブラウザがある。
        _ = role(of: AXUIElementCreateApplication(processID))
    }

    static func focusedField(in window: AXUIElement) -> AXUIElement? {
        guard let pid = processID(of: window),
              let field = element(kAXFocusedUIElementAttribute, of: AXUIElementCreateApplication(pid)),
              processID(of: field) == pid else { return nil }
        return field
    }

    static func keyboardField(_ field: AXUIElement, in window: AXUIElement) -> KeyboardField? {
        let secure = IsSecureEventInputEnabled()
        guard let pid = processID(of: window),
              let role = role(of: field),
              let owner = windowAncestor(of: field), CFEqual(owner, window) else { return nil }
        var value: CFTypeRef?
        let subrole: String?
        switch AXUIElementCopyAttributeValue(field, kAXSubroleAttribute as CFString, &value) {
        case .success:
            guard let string = value as? String else { return nil }
            subrole = string
        case .noValue, .attributeUnsupported: subrole = nil
        default: return nil
        }
        guard field == focusedField(in: window), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        if secure || IsSecureEventInputEnabled() { return .password }
        return keyboardField(role: role, subrole: subrole)
    }

    static func keyboardField(role: String, subrole: String?) -> KeyboardField? {
        if subrole == kAXSecureTextFieldSubrole as String { return .password }
        guard role == kAXTextFieldRole as String || role == kAXTextAreaRole as String else { return nil }
        return subrole == nil || subrole == kAXSearchFieldSubrole as String ? .text : nil
    }

    static func sendText(_ text: String, in window: AXUIElement, field: AXUIElement?, sheet: Bool,
                         post: () -> Bool) -> Bool {
        guard let pid = processID(of: window) else { return false }
        let selectedText = kAXSelectedTextAttribute as CFString
        if sheet {
            var writable: DarwinBoolean = false
            guard #available(macOS 14.2, *), let field, role(of: field) == kAXTextFieldRole as String,
                  windowAncestor(of: field, requiresSheet: true) == window,
                  AXUIElementIsAttributeSettable(field, selectedText, &writable) == .success, writable.boolValue else { return false }
        }
        guard let current = element(kAXFocusedWindowAttribute, of: AXUIElementCreateApplication(pid)),
              windowOwningSheet(current) == window, (current != window) == sheet,
              field == focusedField(in: window),
              NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return false }
        // 通常の入力欄に直接挿入すると、先に送った削除キーや矢印キーを追い越す。
        guard sheet, let field else { return post() }
        // 別プロセスの保存パネルには親アプリ宛てのキーイベントが届かない。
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
            owner = menuOwner ?? windowAncestor(of: item) ?? {
                let menu = itemRole == kAXMenuRole as String ? item : element(kAXParentAttribute, of: item)
                return menu.flatMap { expandedPopUpWindow(for: $0, application: application, processID: pid) }
            }()
        } else { owner = windowAncestor(of: item) }
        guard let owner, let window = windowOwningSheet(owner),
              role(of: window) == kAXWindowRole as String, processID(of: window) == pid,
              let bounds = bounds(of: window) else { return nil }
        if let parent = popupOwner(of: window, processID: pid, isMenu: isMenu) { return parent }
        let current = element(kAXFocusedWindowAttribute, of: application)
        // Finderはメニューの表示中にフォーカス中のウインドウの参照を外す。
        if menuOwner == nil || current != nil {
            guard let current, let focused = windowOwningSheet(current),
                  window == focused || popupOwner(of: focused, processID: pid)?.element == window else { return nil }
        }
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        return (bounds, window)
    }

    static func popupOwner(of popup: AXUIElement, processID pid: Int32, isMenu: Bool = false) -> (bounds: CGRect, element: AXUIElement)? {
        guard WindowOverlay.identify(popup) == .popup, processID(of: popup) == pid,
              NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        let application = AXUIElementCreateApplication(pid)
        guard let main = element(kAXMainWindowAttribute, of: application), main != popup, processID(of: main) == pid,
              let frame = bounds(of: main), let popupFrame = bounds(of: popup), frame.intersects(popupFrame),
              let focused = element(kAXFocusedWindowAttribute, of: application) else { return nil }
        // メニューや入力候補を開いたときは、元のウインドウにフォーカスが残る。
        if focused != popup {
            guard focused == main else { return nil }
            if !isMenu {
                guard let field = focusedTextInput(in: main), let inputBounds = bounds(of: field),
                      popupFrame.intersects(inputBounds) else { return nil }
            }
        }
        return (frame, main)
    }

    private static func focusedTextInput(in window: AXUIElement) -> AXUIElement? {
        guard let field = focusedField(in: window), let inputRole = role(of: field),
              [kAXTextFieldRole, kAXTextAreaRole, kAXComboBoxRole].contains(inputRole),
              windowAncestor(of: field) == window else { return nil }
        return field
    }

    struct Panel: Equatable {
        let window: ControlWindowSnapshot
        let bounds: CGRect
        let captureBounds: CGRect
        var acceptsInput = true
    }

    static func attachedPanel(for window: AXUIElement, target: ControlWindowSnapshot) -> Panel? {
        let pid = target.processID
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        let application = AXUIElementCreateApplication(pid)
        guard let focused = element(kAXFocusedWindowAttribute, of: application),
              bounds(of: window) == target.bounds else { return nil }
        if focused != window {
            guard element(kAXMainWindowAttribute, of: application) == window,
                  WindowOverlay.identify(focused) == .modalDialog,
                  let frame = bounds(of: focused) else { return nil }
            // ダイアログ本体が非表示として登録され、影を含む別のウインドウに描かれる場合がある。
            let center = CGPoint(x: frame.midX, y: frame.midY)
            guard let hit = element(at: center), hit == focused || element(kAXWindowAttribute, of: hit) == focused,
                  let panel = ControlWindowSnapshot.at(center), panel.processID == pid, panel.id != target.id,
                  panel.bounds.contains(frame) else { return nil }
            return Panel(window: panel, bounds: frame, captureBounds: target.bounds.union(frame))
        }
        guard let panels = ControlWindowSnapshot.onScreen(whereLayer: { $0 > CGWindowLevelForKey(.normalWindow) })?
                .filter({ $0.processID == pid && $0.id != target.id }) else { return nil }
        if panels.isEmpty { return selectionIndicator(of: window, target: target) }
        guard let field = focusedTextInput(in: window), let input = bounds(of: field),
              let windows = accessibleWindows(of: application) else { return nil }
        var indicator: Panel?
        for candidate in windows where candidate != window {
            guard let frame = bounds(of: candidate), let panel = panels.first(where: { $0.bounds == frame }),
                  panels.last(where: { $0.bounds == frame }) == panel else { continue }
            switch WindowOverlay.identify(candidate) {
            case .inputCandidates:
                // 下端の入力欄では、変換候補がウインドウの外に出ることがある。
                guard frame.intersects(target.bounds) || (frame.minX < input.maxX && frame.maxX > input.minX) else { continue }
                return Panel(window: panel, bounds: frame, captureBounds: target.bounds.union(frame))
            case .inputIndicator:
                if !target.bounds.contains(frame), input.intersects(frame) {
                    indicator = Panel(window: panel, bounds: frame, captureBounds: target.bounds)
                }
            default: continue
            }
        }
        return indicator ?? selectionIndicator(of: window, target: target)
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

    // 選択をやり直すときに行頭のボタンが消えても、映像の幅を変えてドラッグを中断しない。
    static func selectionIndicator(of window: AXUIElement, target: ControlWindowSnapshot,
                                   windows: [ControlWindowSnapshot]? = nil) -> Panel? {
        let pid = target.processID
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return nil }
        let application = AXUIElementCreateApplication(pid)
        guard element(kAXFocusedWindowAttribute, of: application) == window,
              let field = focusedTextInput(in: window), let input = bounds(of: field),
              let start = selectionStart(in: field),
              let windows = windows ?? ControlWindowSnapshot.onScreen(whereLayer: { $0 == CGWindowLevelForKey(.normalWindow) })
              else { return nil }
        let candidates = windows.filter {
            $0.processID == pid && $0.id != target.id && $0.bounds.intersects(target.bounds) &&
                !target.bounds.contains($0.bounds)
        }
        guard !candidates.isEmpty, let overlays = accessibleWindows(of: application) else { return nil }
        let matches = candidates.filter { candidate in
            let frame = candidate.bounds
            return frame.intersects(input) && (frame.minX < input.minX || frame.maxX > input.maxX) &&
                frame.minY <= start.midY && start.midY < frame.maxY &&
                overlays.contains { bounds(of: $0) == frame && WindowOverlay.identify($0) == .selectionIndicator }
        }
        guard matches.count == 1, let panel = matches.first else { return nil }
        return Panel(window: panel, bounds: panel.bounds, captureBounds: target.bounds, acceptsInput: false)
    }

    private static func selectionStart(in field: AXUIElement) -> CGRect? {
        var value: CFTypeRef?
        var range = CFRange()
        guard AXUIElementCopyAttributeValue(field, kAXSelectedTextRangeAttribute as CFString, &value) == .success,
              let selected = value, CFGetTypeID(selected) == AXValueGetTypeID(),
              AXValueGetValue(selected as! AXValue, .cfRange, &range), range.location >= 0, range.length > 0 else { return nil }
        range.length = 1
        var rect = CGRect.zero
        guard let first = AXValueCreate(.cfRange, &range),
              AXUIElementCopyParameterizedAttributeValue(field, kAXBoundsForRangeParameterizedAttribute as CFString,
                                                         first, &value) == .success,
              let bounds = value, CFGetTypeID(bounds) == AXValueGetTypeID(),
              AXValueGetValue(bounds as! AXValue, .cgRect, &rect), rect.height > 0 else { return nil }
        return rect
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
            // AXSelectedTextが成功しても、Webページでは文字が入らず、アドレスバーでは候補が更新されないことがある。
            if requiresSheet && (role == "AXWebArea" || role == kAXToolbarRole as String) { return nil }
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
