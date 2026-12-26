import AppKit
import ApplicationServices
import KomadoCore

@MainActor
enum ControlSurface {
    case window(WindowControlSafety, ControlWindowSnapshot, [ControlWindowSnapshot], panel: FocusedWindow.Panel? = nil)
    case application(ApplicationControlSafety)
    case desktop

    enum PointerAccess { case allowed, covered, denied }

    func access(at point: CGPoint, for action: PointerInput.Action, mapping: CaptureFrameMapping) -> PointerAccess {
        switch self {
        case let .window(window, current, windows, panel):
            let hit = ControlWindowSnapshot.at(point)
            // 枠の外側でもサイズ変更のために親ウインドウが返る。子ウインドウの判定には回さない。
            if hit == current {
                return window.permits(point: point, hit: hit, windows: windows) ? .allowed : .denied
            }
            if let hit, let panel, hit == panel.window, panel.bounds.contains(point) {
                guard panel.acceptsInput else { return .denied }
                if let element = window.accessibilityElement,
                   FocusedWindow.attachedPanel(for: element, target: current) == panel { return .allowed }
            }
            if mapping.sourceSize != nil, hit?.processID == current.processID,
               let owner = FocusedWindow.overlayOwner(at: point, processID: current.processID),
               window.matchesFocusedWindow(focusedProcessID: current.processID, focusedBounds: owner.bounds,
                                           focusedElement: owner.element, windows: windows) { return .allowed }
            if case .click = action, let hit, hit.id != current.id, current.bounds.contains(point) { return .covered }
            return .denied
        case let .application(safety):
            if let pid = FocusedWindow.processID(at: point), safety.permits(hitProcessID: pid) { return .allowed }
            if case .click = action, let hit = ControlWindowSnapshot.at(point), let windows = ControlWindowSnapshot.onScreen(),
               safety.isCovered(at: point, by: hit, windows: windows) { return .covered }
            return .denied
        case .desktop: return .allowed
        }
    }

    func allowsKeyWithoutWindow(displayCount: Int) -> Bool {
        // デスクトップ全体が見えていれば、Finderにウインドウがなくてもショートカットを使える。
        if case .desktop = self { return displayCount == 1 }
        return false
    }

    struct KeyboardTarget {
        let element: AXUIElement
        let resolvedSheet: Bool
        let sheetOwner: AXUIElement?
    }

    struct Field: Equatable {
        let window: AXUIElement
        let element: AXUIElement
        let kind: KeyboardField
    }

    func focusedField(bounds: CGRect, matching expected: AXUIElement? = nil) -> Field? {
        guard let target = keyboardTarget(isKey: false, bounds: bounds),
              let field = expected ?? FocusedWindow.focusedField(in: target.element),
              let kind = FocusedWindow.keyboardField(field, in: target.element) else { return nil }
        return Field(window: target.element, element: field, kind: kind)
    }

    func keyboardTarget(isKey: Bool, bounds: CGRect) -> KeyboardTarget? {
        let resolveSheet: Bool
        if case .window = self { resolveSheet = true } else { resolveSheet = !isKey }
        guard let focus = FocusedWindow.snapshot(resolveAttachedSheet: resolveSheet, resolveMenu: isKey) else { return nil }
        var sheetOwner: AXUIElement?
        switch self {
        case let .window(window, current, windows, panel):
            if !window.matchesFocusedWindow(focusedProcessID: focus.processID, focusedBounds: focus.bounds,
                                            focusedElement: focus.element, windows: windows) {
                if let panel, panel.acceptsInput, panel.window.processID == focus.processID, panel.bounds == focus.bounds,
                   let element = window.accessibilityElement,
                   FocusedWindow.attachedPanel(for: element, target: current) == panel {
                    return KeyboardTarget(element: focus.element, resolvedSheet: false, sheetOwner: nil)
                }
                guard isKey, let owner = FocusedWindow.popupOwner(of: focus.element, processID: focus.processID),
                      window.matchesFocusedWindow(focusedProcessID: focus.processID, focusedBounds: owner.bounds,
                                                  focusedElement: owner.element, windows: windows) else { return nil }
            }
            if focus.resolvedSheet { sheetOwner = focus.element }
        case let .application(safety):
            guard safety.permitsKeyboard(focusedProcessID: focus.processID, focusedBounds: focus.bounds,
                                         displayBounds: bounds) else { return nil }
            if isKey, let owner = FocusedWindow.windowOwningSheet(focus.element), !CFEqual(owner, focus.element) {
                sheetOwner = owner
            }
        case .desktop:
            guard bounds.contains(CGPoint(x: focus.bounds.midX, y: focus.bounds.midY)) else { return nil }
        }
        return KeyboardTarget(element: focus.element, resolvedSheet: focus.resolvedSheet, sheetOwner: sheetOwner)
    }
}
