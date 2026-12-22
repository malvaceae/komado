import CoreGraphics

enum VideoPointerMapping {
    static func normalize(_ point: CGPoint, view: CGSize, video: CGSize, scale: CGFloat, offset: CGSize) -> CGPoint? {
        guard view.width > 0, view.height > 0, video.width > 0, video.height > 0, scale > 0,
              point.x.isFinite, point.y.isFinite else { return nil }
        let fit = min(view.width / video.width, view.height / video.height)
        let image = CGSize(width: video.width * fit * scale, height: video.height * fit * scale)
        guard image.width > 0, image.height > 0 else { return nil }
        let left = (view.width - image.width) / 2 + offset.width
        let top = (view.height - image.height) / 2 + offset.height
        let x = (point.x - left) / image.width
        let y = (point.y - top) / image.height
        guard x.isFinite, y.isFinite, (0..<1).contains(x), (0..<1).contains(y) else { return nil }
        return CGPoint(x: x, y: y)
    }

    // ドラッグの終点は映像の外でも送るため、表示中の映像の端に寄せる。
    static func normalizeClamped(_ point: CGPoint, view: CGSize, video: CGSize, scale: CGFloat, offset: CGSize) -> CGPoint? {
        guard let image = imageSize(view: view, video: video, scale: scale), point.x.isFinite, point.y.isFinite else { return nil }
        let point = CGPoint(x: min(max(point.x, 0), view.width), y: min(max(point.y, 0), view.height))
        let left = (view.width - image.width) / 2 + offset.width
        let top = (view.height - image.height) / 2 + offset.height
        let x = (point.x - left) / image.width
        let y = (point.y - top) / image.height
        guard x.isFinite, y.isFinite else { return nil }
        return CGPoint(x: min(max(x, 0), 0.999_999), y: min(max(y, 0), 0.999_999))
    }

    static func imageSize(view: CGSize, video: CGSize, scale: CGFloat) -> CGSize? {
        guard view.width > 0, view.height > 0, video.width > 0, video.height > 0, scale > 0 else { return nil }
        let fit = min(view.width / video.width, view.height / video.height)
        let image = CGSize(width: video.width * fit * scale, height: video.height * fit * scale)
        guard image.width > 0, image.height > 0 else { return nil }
        return image
    }

    static func project(_ normalized: CGPoint, view: CGSize, video: CGSize, scale: CGFloat, offset: CGSize) -> CGPoint? {
        guard view.width > 0, view.height > 0, video.width > 0, video.height > 0, scale > 0 else { return nil }
        let fit = min(view.width / video.width, view.height / video.height)
        let image = CGSize(width: video.width * fit * scale, height: video.height * fit * scale)
        guard image.width > 0, image.height > 0 else { return nil }
        let left = (view.width - image.width) / 2 + offset.width
        let top = (view.height - image.height) / 2 + offset.height
        return CGPoint(x: left + normalized.x * image.width, y: top + normalized.y * image.height)
    }

    static func clamp(_ offset: CGSize, view: CGSize, video: CGSize, scale: CGFloat) -> CGSize {
        guard view.width > 0, view.height > 0, video.width > 0, video.height > 0, scale > 0 else { return .zero }
        let fit = min(view.width / video.width, view.height / video.height)
        let image = CGSize(width: video.width * fit * scale, height: video.height * fit * scale)
        let limitX = max(0, (image.width - view.width) / 2)
        let limitY = max(0, (image.height - view.height) / 2)
        return CGSize(width: min(max(offset.width, -limitX), limitX), height: min(max(offset.height, -limitY), limitY))
    }

    static func keepVisible(_ cursor: CGPoint, offset: CGSize, view: CGSize, video: CGSize, scale: CGFloat, margin: CGFloat) -> CGSize {
        guard let point = project(cursor, view: view, video: video, scale: scale, offset: offset) else { return offset }
        func shift(_ value: CGFloat, _ length: CGFloat) -> CGFloat {
            let edge = max(length / 2 - margin, 0)
            return min(max(value - length / 2, -edge), edge) - (value - length / 2)
        }
        return clamp(CGSize(width: offset.width + shift(point.x, view.width), height: offset.height + shift(point.y, view.height)),
                     view: view, video: video, scale: scale)
    }
}
