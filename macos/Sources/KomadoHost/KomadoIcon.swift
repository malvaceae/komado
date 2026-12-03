import AppKit

@MainActor
enum KomadoIcon {
    static let standby = image(sharing: false)
    static let sharing = image(sharing: true)

    private static func image(sharing: Bool) -> NSImage {
        let image = NSImage(size: NSSize(width: 18, height: 18), flipped: true) { _ in
            NSColor.black.set()
            let frame = NSBezierPath(roundedRect: NSRect(x: 2.25, y: 2.25, width: 13.5, height: 13.5), xRadius: 2.5, yRadius: 2.5)
            frame.lineWidth = 1.5
            frame.stroke()
            if sharing { NSBezierPath(rect: NSRect(x: 9, y: 9, width: 6.5, height: 6.5)).fill() }
            let lattice = NSBezierPath()
            lattice.move(to: NSPoint(x: 9, y: 2.5))
            lattice.line(to: NSPoint(x: 9, y: 15.5))
            lattice.move(to: NSPoint(x: 2.5, y: 9))
            lattice.line(to: NSPoint(x: 15.5, y: 9))
            lattice.lineWidth = 1.5
            lattice.stroke()
            return true
        }
        image.isTemplate = true
        return image
    }
}
