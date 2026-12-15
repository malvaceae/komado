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

struct AccessibleWindowGeometry {
    let bounds: CGRect
    let subrole: String?
    let reference: WindowAccessibilityReference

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
        let windows: [(CGRect, String?, AXUIElement)] = await withCheckedContinuation { reply in
            DispatchQueue.global(qos: .userInitiated).async {
                let app = AXUIElementCreateApplication(pid)
                guard limitWait(on: app, until: deadline), let elements = accessibleWindows(of: app) else {
                    reply.resume(returning: [])
                    return
                }
                var results: [(CGRect, String?, AXUIElement)] = []
                for window in elements {
                    guard limitWait(on: window, until: deadline) else { results.removeAll(); break }
                    let values = attributes([kAXPositionAttribute, kAXSizeAttribute, kAXSubroleAttribute], of: window)
                    AXUIElementSetMessagingTimeout(window, 0)
                    guard let values, let rect = decodedBounds(values) else { continue }
                    results.append((rect, values[2] as? String, window))
                }
                reply.resume(returning: results)
            }
        }
        return windows.map { Self(bounds: $0.0, subrole: $0.1, reference: WindowAccessibilityReference($0.2)) }
    }

    private static func limitWait(on element: AXUIElement, until deadline: ContinuousClock.Instant) -> Bool {
        let remaining = ContinuousClock.now.duration(to: deadline)
        guard remaining > .zero else { return false }
        return AXUIElementSetMessagingTimeout(element, Float(remaining / .seconds(1))) == .success
    }
}
