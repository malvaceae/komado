import AppKit
import Foundation
import KomadoProtocol

struct ApplicationSelection: Sendable {
    let info: ApplicationInfo
    let bundleIdentifier: String
}

@MainActor
enum ApplicationCatalog {
    static func all() async throws -> [ApplicationSelection] {
        var ids = Set<UInt32>()
        let values = try await WindowCatalog.all(keepingAccessibilityReferences: false).compactMap { window -> ApplicationSelection? in
            let id = window.info.applicationID
            guard ids.insert(id).inserted else { return nil }
            return ApplicationSelection(info: ApplicationInfo(id: id, name: window.info.application),
                                        bundleIdentifier: window.bundleIdentifier)
        }
        return values.sorted { $0.info.name == $1.info.name ? $0.info.id < $1.info.id : $0.info.name < $1.info.name }
    }

    static func matches(_ expected: ApplicationSelection) async throws -> Bool {
        try await WindowCatalog.all(keepingAccessibilityReferences: false).contains {
            $0.info.applicationID == expected.info.id && $0.bundleIdentifier == expected.bundleIdentifier
        }
    }

    static func icon(processID: Int32, bundleIdentifier: String) -> Data {
        guard let application = NSRunningApplication(processIdentifier: processID), !application.isTerminated,
              (application.bundleIdentifier ?? "") == bundleIdentifier else { return Data() }
        return catalogIcon(application.icon)
    }
}

@MainActor
func catalogIcon(_ image: NSImage?) -> Data {
    guard let icon = image else { return Data() }
    for size in [96, 64, 32] {
        guard let bitmap = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: size, pixelsHigh: size,
                                            bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                                            colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0),
              let context = NSGraphicsContext(bitmapImageRep: bitmap) else { continue }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = context
        context.imageInterpolation = .high
        icon.draw(in: CGRect(x: 0, y: 0, width: size, height: size))
        NSGraphicsContext.restoreGraphicsState()
        if let data = bitmap.representation(using: .png, properties: [:]), data.count <= 8192 { return data }
    }
    return Data()
}
