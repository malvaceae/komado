import ApplicationServices
import CoreGraphics
import Foundation

public let windowAccessibilityTimeout: Float = 1

private func attributes(_ names: [String], of element: AXUIElement) -> [AnyObject]? {
    var values: CFArray?
    guard AXUIElementCopyMultipleAttributeValues(element, names as CFArray, [], &values) == .success,
          let values = values as? [AnyObject], values.count == names.count else { return nil }
    return values
}

private func decodedBounds(_ values: [AnyObject]) -> CGRect? {
    guard CFGetTypeID(values[0]) == AXValueGetTypeID(), CFGetTypeID(values[1]) == AXValueGetTypeID() else { return nil }
    var position = CGPoint.zero, size = CGSize.zero
    guard AXValueGetValue(values[0] as! AXValue, .cgPoint, &position),
          AXValueGetValue(values[1] as! AXValue, .cgSize, &size),
          position.x.isFinite, position.y.isFinite, size.width.isFinite, size.height.isFinite,
          size.width > 0, size.height > 0 else { return nil }
    return CGRect(origin: position, size: size)
}

public func accessibleWindowBounds(of window: AXUIElement) -> CGRect? {
    attributes([kAXPositionAttribute, kAXSizeAttribute], of: window).flatMap(decodedBounds)
}

public func accessibleWindows(of application: AXUIElement) -> [AXUIElement]? {
    guard let values = attributes([kAXWindowsAttribute, kAXMainWindowAttribute, kAXFocusedWindowAttribute],
                                  of: application) else { return nil }
    let reported = values[0] as? [AXUIElement]
    var windows = reported ?? []
    // 別のデスクトップのウインドウはAXWindowsから漏れても、メインまたはフォーカス中として取得できることがある。
    for value in values.dropFirst() where CFGetTypeID(value) == AXUIElementGetTypeID() {
        let window = value as! AXUIElement
        if !windows.contains(window) { windows.append(window) }
    }
    return reported == nil && windows.isEmpty ? nil : windows
}

public enum WindowOverlay: Sendable {
    case popup, modalDialog, inputCandidates, inputIndicator, selectionIndicator

    public static func identify(_ window: AXUIElement) -> Self? {
        guard let values = attributes([kAXSubroleAttribute, kAXMainAttribute, kAXModalAttribute, kAXCloseButtonAttribute],
                                      of: window),
              let subrole = values[0] as? String,
              subrole == kAXUnknownSubrole as String || subrole == kAXDialogSubrole as String,
              values[1] as? Bool == false, let modal = values[2] as? Bool,
              CFGetTypeID(values[3]) != AXUIElementGetTypeID() else { return nil }
        // 非アクティブな通常ウインドウもAXMainはfalseなので、メインになれるかも調べる。
        var settable: DarwinBoolean = false
        guard AXUIElementIsAttributeSettable(window, kAXMainAttribute as CFString, &settable) == .success,
              !settable.boolValue else { return nil }
        if modal {
            var pid: pid_t = 0
            guard subrole == kAXDialogSubrole as String, AXUIElementGetPid(window, &pid) == .success,
                  let main = attributes([kAXMainWindowAttribute], of: AXUIElementCreateApplication(pid))?.first,
                  CFGetTypeID(main) == AXUIElementGetTypeID(), !CFEqual(main, window) else { return nil }
            return .modalDialog
        }
        if subrole == kAXUnknownSubrole as String { return .popup }
        guard let contents = attributes([kAXTitleAttribute, kAXChildrenAttribute], of: window),
              (contents[0] as? String)?.isEmpty == true,
              let children = contents[1] as? [AXUIElement] else { return nil }
        let roles = children.map { attributes([kAXRoleAttribute], of: $0)?.first as? String }
        if roles.contains(kAXListRole as String) { return .inputCandidates }
        if roles == [kAXButtonRole as String, kAXImageRole as String] { return .selectionIndicator }
        return roles == [kAXButtonRole as String] ? .inputIndicator : nil
    }
}

struct AccessibleWindowGeometry {
    let bounds: CGRect
    let subrole: String?
    let overlay: WindowOverlay?
    let reference: WindowAccessibilityReference

    // 収録中のタイトルバーに付く共有メニューにもウインドウIDとタイトルがある。
    @MainActor
    func containsDecoration(_ frame: CGRect, processID: pid_t) -> Bool {
        guard bounds.contains(frame) else { return false }
        if overlay == .popup { return true }
        // 共有開始直後はメニューボタンがまだなく、タイトルバー自体がヒットする。
        var hit: AXUIElement?
        if AXUIElementCopyElementAtPosition(AXUIElementCreateApplication(processID), Float(frame.midX), Float(frame.midY), &hit) == .success,
           hit == reference.element { return true }
        guard let children = attributes([kAXChildrenAttribute], of: reference.element)?.first as? [AXUIElement] else { return false }
        return children.contains { child in
            attributes([kAXRoleAttribute], of: child)?.first as? String == kAXMenuButtonRole as String &&
                accessibleWindowBounds(of: child)?.contains(frame) == true
        }
    }

    @MainActor
    static func read(processes: Set<pid_t>) async -> [pid_t: [Self]] {
        let deadline = ContinuousClock.now + .seconds(Double(windowAccessibilityTimeout))
        return await withTaskGroup(of: (pid_t, [Self]).self) { group in
            for pid in processes {
                group.addTask { (pid, await read(pid: pid, until: deadline)) }
            }
            var result = [pid_t: [Self]]()
            for await (pid, windows) in group { result[pid] = windows }
            return result
        }
    }

    @MainActor
    private static func read(pid: pid_t, until deadline: ContinuousClock.Instant) async -> [Self] {
        let windows: [(CGRect, String?, WindowOverlay?, AXUIElement)] = await withCheckedContinuation { reply in
            DispatchQueue.global(qos: .userInitiated).async {
                let app = AXUIElementCreateApplication(pid)
                guard limitWait(on: app, until: deadline), let elements = accessibleWindows(of: app) else {
                    reply.resume(returning: [])
                    return
                }
                var results: [(CGRect, String?, WindowOverlay?, AXUIElement)] = []
                for window in elements {
                    guard limitWait(on: window, until: deadline) else { results.removeAll(); break }
                    defer { AXUIElementSetMessagingTimeout(window, 0) }
                    let values = attributes([kAXPositionAttribute, kAXSizeAttribute, kAXSubroleAttribute], of: window)
                    guard let values, let rect = decodedBounds(values) else { continue }
                    let subrole = values[2] as? String
                    let inspect = subrole == kAXUnknownSubrole as String || subrole == kAXDialogSubrole as String
                    results.append((rect, subrole, inspect ? WindowOverlay.identify(window) : nil, window))
                }
                reply.resume(returning: results)
            }
        }
        return windows.map { Self(bounds: $0.0, subrole: $0.1, overlay: $0.2, reference: WindowAccessibilityReference($0.3)) }
    }

    private static func limitWait(on element: AXUIElement, until deadline: ContinuousClock.Instant) -> Bool {
        let remaining = ContinuousClock.now.duration(to: deadline)
        guard remaining > .zero else { return false }
        return AXUIElementSetMessagingTimeout(element, Float(remaining / .seconds(1))) == .success
    }
}
