import AppKit
import CoreGraphics
import Foundation

/// Never infer identity solely from an application name or an accessibility title.
struct ControlWindowSnapshot: Equatable {
    let id: UInt32
    let processID: Int32
    let bounds: CGRect
}

extension ControlWindowSnapshot {
    static func onScreen() -> [ControlWindowSnapshot]? {
        guard let raw = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID)
            as? [[String: Any]] else { return nil }
        return raw.compactMap(Self.init(info:))
    }

    @MainActor
    static func at(_ point: CGPoint) -> ControlWindowSnapshot? {
        guard point.x.isFinite, point.y.isFinite else { return nil }
        // Quartz measures y downwards from the primary display's top edge; AppKit measures it upwards.
        let appKitPoint = CGPoint(x: point.x, y: CGDisplayBounds(CGMainDisplayID()).height - point.y)
        let number = NSWindow.windowNumber(at: appKitPoint, belowWindowWithWindowNumber: 0)
        guard let id = CGWindowID(exactly: number), id != kCGNullWindowID,
              let descriptions = CGWindowListCopyWindowInfo(.optionIncludingWindow, id) as? [[String: Any]],
              let info = descriptions.first, let hit = Self(info: info), hit.id == id else { return nil }
        return hit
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

    func currentTarget(in windows: [ControlWindowSnapshot]) -> ControlWindowSnapshot? {
        let matches = windows.filter { $0.id == target.id }
        guard matches.count == 1, let current = matches.first, current.processID == target.processID else { return nil }
        return current
    }

    /// Reject closed or replaced targets and points that hit another window.
    func permits(point: CGPoint, hit: ControlWindowSnapshot?, windows: [ControlWindowSnapshot]) -> Bool {
        guard let current = currentTarget(in: windows), current == hit else { return false }
        return point.x.isFinite && point.y.isFinite && current.bounds.contains(point)
    }

    /// The focused AX window must belong to the same process and geometry.
    /// Reject identical window bounds in the same process as ambiguous.
    func permitsKeyboard(focusedProcessID: Int32, focusedBounds: CGRect,
                         windows: [ControlWindowSnapshot]) -> Bool {
        guard let current = currentTarget(in: windows), focusedProcessID == current.processID,
              focusedBounds == current.bounds else { return false }
        return windows.filter { $0.processID == current.processID && $0.bounds == current.bounds }.count == 1
    }
}

struct ApplicationControlSafety {
    let processID: Int32

    func permits(hitProcessID: Int32) -> Bool { hitProcessID == processID }

    func permitsKeyboard(focusedProcessID: Int32, focusedBounds: CGRect, displayBounds: CGRect) -> Bool {
        focusedProcessID == processID && displayBounds.contains(CGPoint(x: focusedBounds.midX, y: focusedBounds.midY))
    }
}
