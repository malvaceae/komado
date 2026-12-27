import SwiftUI

extension GeometryProxy {
    var foldFrame: CGRect? {
        // Xcode 27.0と27.1は同じSwift 6.4を使うが、折り目を取得できるのはiOS 27.1 SDKから。
        #if compiler(>=6.4) && !IOS_27_0_SDK
        if #available(iOS 27.1, *) {
            return reservedRegions(kind: .division).first { $0.isActive }?.frame
        }
        #endif
        return nil
    }
}

struct SessionLayout: Equatable {
    let display: CGRect
    let controls: CGRect?

    init(size: CGSize, fold: CGRect?) {
        let bounds = CGRect(origin: .zero, size: size)
        guard let fold, bounds.intersects(fold) else {
            display = bounds
            controls = nil
            return
        }

        // 折り目には操作を避ける余白も含まれる。キーボードで片側が隠れたときは広い側にまとめる。
        let axis: CGRectEdge = fold.width > fold.height ? .minYEdge : .minXEdge
        let gap = bounds.intersection(fold)
        let before = bounds.divided(atDistance: axis == .minYEdge ? gap.minY : gap.minX, from: axis).slice
        let after = bounds.divided(atDistance: axis == .minYEdge ? gap.maxY : gap.maxX, from: axis).remainder
        if min(before.width, after.width) < 200 || min(before.height, after.height) < 144 {
            display = before.width * before.height >= after.width * after.height ? before : after
            controls = nil
        } else {
            display = before
            controls = after
        }
    }
}
