import CoreGraphics
import KomadoProtocol

public extension PointerInput {
    func point(in geometry: CaptureGeometry, mapping: CaptureFrameMapping) -> CGPoint? {
        guard let normalized = mapping.normalizedContentPoint(x: Double(x) / 1_000_000, y: Double(y) / 1_000_000) else { return nil }
        return geometry.point(x: normalized.x, y: normalized.y, captureRevision: captureRevision)
    }
}
