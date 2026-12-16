import AppKit
import ApplicationServices
import KomadoCore
import ScreenCaptureKit

@MainActor
enum WindowActions {
    @MainActor
    private final class WindowCandidate {
        let element: AXUIElement
        lazy var bounds = accessibleWindowBounds(of: element)
        lazy var title: String? = WindowActions.attribute(kAXTitleAttribute, of: element)

        init(_ element: AXUIElement) {
            self.element = element
        }
    }

    static func perform(_ action: WindowAction, window: SCWindow, windows: [SCWindow],
                        reference: WindowAccessibilityReference? = nil) -> Bool {
        guard let owner = window.owningApplication, owner.processID > 0 else { return false }
        let element: AXUIElement
        if let reference {
            var pid: pid_t = 0
            guard AXUIElementGetPid(reference.element, &pid) == .success, pid == owner.processID else { return false }
            element = reference.element
        } else {
            guard let title = window.title, !title.isEmpty,
                  let candidates = accessibleWindows(of: AXUIElementCreateApplication(owner.processID)),
                  let named = Self.element(matching: title, application: owner.applicationName, id: window.windowID,
                                           candidates: candidates.map(WindowCandidate.init),
                                           windows: windows.filter { $0.owningApplication?.processID == owner.processID }) else { return false }
            element = named
        }
        switch action {
        case .minimize, .restore:
            return AXUIElementSetAttributeValue(element, kAXMinimizedAttribute as CFString,
                                                action == .minimize ? kCFBooleanTrue : kCFBooleanFalse) == .success
        case .close:
            var value: CFTypeRef?
            guard AXUIElementCopyAttributeValue(element, kAXCloseButtonAttribute as CFString, &value) == .success,
                  let value, CFGetTypeID(value) == AXUIElementGetTypeID() else { return false }
            let button = value as! AXUIElement
            return AXUIElementPerformAction(button, kAXPressAction as CFString) == .success
        }
    }

    static func element(for window: SCWindow, among windows: [SCWindow]) -> AXUIElement? {
        guard let owner = window.owningApplication, owner.processID > 0,
              let elements = accessibleWindows(of: AXUIElementCreateApplication(owner.processID)) else { return nil }
        let candidates = elements.map(WindowCandidate.init)
        return element(for: window, owner: owner, owned: windows.filter { $0.owningApplication?.processID == owner.processID },
                       candidates: candidates, onScreenBounds: onScreenBounds(for: owner.processID), recheckBounds: true)
    }

    static func isFullscreen(_ element: AXUIElement) -> Bool {
        attribute("AXFullScreen", of: element) == true
    }

    static func isClosed(_ element: AXUIElement) -> Bool {
        var role: CFTypeRef?
        return AXUIElementCopyAttributeValue(element, kAXRoleAttribute as CFString, &role) == .invalidUIElement
    }

    static func visibleElements(processID: Int32, among windows: [SCWindow]) -> [CGWindowID: AXUIElement] {
        let owned = windows.filter { $0.owningApplication?.processID == processID }
        guard let owner = owned.first?.owningApplication,
              let elements = accessibleWindows(of: AXUIElementCreateApplication(processID)) else { return [:] }
        let candidates = elements.map(WindowCandidate.init)
        let onScreenBounds = onScreenBounds(for: processID)
        var visible: [CGWindowID: AXUIElement] = [:]
        for window in owned where window.isOnScreen {
            visible[window.windowID] = element(for: window, owner: owner, owned: owned, candidates: candidates,
                                               onScreenBounds: onScreenBounds, recheckBounds: false)
        }
        return visible
    }

    static func retainedElement(_ element: AXUIElement?, for window: SCWindow, among windows: [SCWindow]) -> AXUIElement? {
        guard !window.isOnScreen, let element, let owner = window.owningApplication,
              let title = window.title, !title.isEmpty, let label: String = attribute(kAXTitleAttribute, of: element),
              accessibleWindowBounds(of: element) == window.frame else { return nil }
        var processID: pid_t = 0
        guard AXUIElementGetPid(element, &processID) == .success, processID == owner.processID else { return nil }
        let matching = windows.filter {
            guard $0.owningApplication?.processID == processID, $0.frame == window.frame, let title = $0.title else { return false }
            return title == label || matchesDecoratedTitle(label, title: title, application: owner.applicationName)
        }
        return matching.map(\.windowID) == [window.windowID] ? element : nil
    }

    static func childWindow(for window: SCWindow, among windows: [SCWindow], application: AXUIElement) -> AXUIElement? {
        guard !window.isOnScreen else { return nil }
        // AXWindowsに出ないウインドウも、アプリ直下にある場合は対象を照合できる。
        var match: AXUIElement?
        for child in children(of: application) {
            guard attribute(kAXRoleAttribute, of: child) as String? == kAXWindowRole as String,
                  let candidate = retainedElement(child, for: window, among: windows) else { continue }
            guard match == nil else { return nil }
            match = candidate
        }
        return match
    }

    private static func onScreenBounds(for processID: Int32) -> [CGWindowID: CGRect] {
        (ControlWindowSnapshot.onScreen() ?? []).reduce(into: [:]) { bounds, window in
            if window.processID == processID { bounds[window.id] = window.bounds }
        }
    }

    private static func element(for window: SCWindow, owner: SCRunningApplication, owned: [SCWindow],
                                candidates: [WindowCandidate], onScreenBounds: [CGWindowID: CGRect],
                                recheckBounds: Bool) -> AXUIElement? {
        // 収録一覧の取得後に別のウインドウが同じ位置へ移動することがある。
        let bounds = onScreenBounds[window.windowID] ?? window.frame
        let sameFrame = owned.filter { (onScreenBounds[$0.windowID] ?? $0.frame) == bounds }
        guard sameFrame.contains(where: { $0.windowID == window.windowID }) else { return nil }
        let matches = candidates.filter { $0.bounds == bounds }
        if sameFrame.count == 1, matches.count == 1,
           !recheckBounds || accessibleWindowBounds(of: matches[0].element) == bounds {
            return matches[0].element
        }

        // Mission Controlでは収録側の座標がプレビューに合わせて変わる。
        guard let title = window.title, !title.isEmpty else { return nil }
        return element(matching: title, application: owner.applicationName, id: window.windowID,
                       candidates: matches.isEmpty ? candidates : matches, windows: matches.isEmpty ? owned : sameFrame)
    }

    private static func element(matching title: String, application: String, id: CGWindowID,
                                candidates: [WindowCandidate], windows: [SCWindow]) -> AXUIElement? {
        let titled = candidates.compactMap { candidate -> (AXUIElement, String)? in
            guard let label = candidate.title else { return nil }
            return (candidate.element, label)
        }
        let exact = titled.filter { $0.1 == title }
        if !exact.isEmpty {
            guard exact.count == 1, windows.filter({ $0.title == title }).map(\.windowID) == [id] else { return nil }
            return exact[0].0
        }

        let decorated = titled.filter { matchesDecoratedTitle($0.1, title: title, application: application) }
        guard decorated.count == 1, let (element, label) = decorated.first,
              windows.filter({ candidate in
                  guard let name = candidate.title else { return false }
                  return name == label || matchesDecoratedTitle(label, title: name, application: application)
              }).map(\.windowID) == [id] else { return nil }
        return element
    }

    static func selectFromWindowMenu(_ window: SCWindow, among windows: [SCWindow], application: AXUIElement) -> Bool {
        guard let pid = window.owningApplication?.processID, let title = window.title, !title.isEmpty,
              windows.filter({ $0.owningApplication?.processID == pid && $0.title == title }).map(\.windowID) == [window.windowID],
              let menuBar: AXUIElement = attribute(kAXMenuBarAttribute, of: application) else { return false }
        // AppKitのウインドウメニューには、別のSpaceでAXWindowsに出ない項目も表示される。
        let showWindow = NSStringFromSelector(#selector(NSWindow.makeKeyAndOrderFront(_:)))
        let items = children(of: menuBar).flatMap { children(of: $0) }.flatMap { children(of: $0) }
        let matches = items.filter {
            attribute(kAXIdentifierAttribute, of: $0) as String? == showWindow &&
                attribute(kAXTitleAttribute, of: $0) as String? == title
        }
        guard matches.count == 1 else { return false }
        return AXUIElementPerformAction(matches[0], kAXPressAction as CFString) == .success
    }

    private static func matchesDecoratedTitle(_ label: String, title: String, application: String) -> Bool {
        guard !title.isEmpty, !application.isEmpty else { return false }
        let prefix = "\(title) - \(application)"
        return label.hasPrefix(prefix) && (label.dropFirst(prefix.count).first?.isWhitespace ?? true)
    }

    private static func children(of element: AXUIElement) -> [AXUIElement] {
        attribute(kAXChildrenAttribute, of: element) ?? []
    }

    private static func attribute<Value>(_ name: String, of element: AXUIElement) -> Value? {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(element, name as CFString, &value) == .success else { return nil }
        return value as? Value
    }
}
