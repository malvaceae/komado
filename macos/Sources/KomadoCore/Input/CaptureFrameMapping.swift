import CoreGraphics

// フレームサイズと収録領域はどちらも出力映像の画素数で表す。
public struct CaptureFrameMapping: Equatable, Sendable {
    private let frame: CGRect
    private let content: CGRect
    public var frameSize: CGSize { frame.size }
    public let sourceSize: CGSize?

    public init?(frameSize: CGSize, contentRect: CGRect, pixelsPerSourcePoint: CGFloat? = nil) {
        let values = [frameSize.width, frameSize.height, contentRect.minX, contentRect.minY,
                      contentRect.width, contentRect.height, contentRect.maxX, contentRect.maxY]
        guard values.allSatisfy(\.isFinite), frameSize.width > 0, frameSize.height > 0,
              contentRect.width > 0, contentRect.height > 0, contentRect.minX >= 0, contentRect.minY >= 0,
              contentRect.maxX <= frameSize.width, contentRect.maxY <= frameSize.height else { return nil }
        frame = CGRect(origin: .zero, size: frameSize)
        content = contentRect
        if let scale = pixelsPerSourcePoint {
            guard scale.isFinite, scale > 0 else { return nil }
            let size = CGSize(width: contentRect.width / scale, height: contentRect.height / scale)
            guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return nil }
            sourceSize = size
        } else {
            sourceSize = nil
        }
    }

    public func normalizedContentPoint(x: Double, y: Double) -> CGPoint? {
        guard x.isFinite, y.isFinite, (0...1).contains(x), (0...1).contains(y) else { return nil }
        let point = CGPoint(x: CGFloat(x) * frame.width, y: CGFloat(y) * frame.height)
        guard point.x >= content.minX, point.x <= content.maxX,
              point.y >= content.minY, point.y <= content.maxY else { return nil }
        return CGPoint(x: (point.x - content.minX) / content.width,
                       y: (point.y - content.minY) / content.height)
    }

    public func hasSameCoordinates(as other: Self, windowSizeUnchanged: Bool = false) -> Bool {
        if self == other { return true }
        // リンク先の表示などが1ポイントだけはみ出しても、映像上の端の移動が1ポイント未満なら操作を続けられる。
        let tolerance: CGFloat = windowSizeUnchanged ? 1 : 0
        guard frame == other.frame, let size = sourceSize, let previous = other.sourceSize,
              abs(size.width.rounded() - previous.width.rounded()) <= tolerance,
              abs(size.height.rounded() - previous.height.rounded()) <= tolerance else { return false }
        // 同じ収録範囲でも、ディスプレイとウインドウの収録では端数の画素を置く側が異なる。
        let dx = max(abs(content.minX - other.content.minX), abs(content.maxX - other.content.maxX))
        let dy = max(abs(content.minY - other.content.minY), abs(content.maxY - other.content.maxY))
        return dx * max(size.width / content.width, previous.width / other.content.width) < 1 &&
               dy * max(size.height / content.height, previous.height / other.content.height) < 1
    }

    public func sourceSizeMatches(_ size: CGSize) -> Bool {
        guard let sourceSize else { return false }
        // 収録の寸法は出力フレームの画素境界に丸められる。
        let tolerance = max(1, 2 * sourceSize.width / content.width)
        return abs(size.width - sourceSize.width) <= tolerance && abs(size.height - sourceSize.height) <= tolerance
    }
}
