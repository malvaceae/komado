import SwiftUI
import UIKit
import KomadoProtocol

struct PointerSurface: UIViewRepresentable {
    var control: Bool
    var trackpad: Bool
    var trackpadViewport: CGSize?
    var scale: CGFloat
    var offset: CGSize
    var video: CGSize
    @Binding var cursor: CGPoint
    var cursorSpeed: Int
    var scrollSpeed: Int
    var modifiers: UInt8
    var onTap: (CGPoint, UInt8, UInt8) -> Void
    var onRightClick: (CGPoint, UInt8) -> Void
    var onMiddleClick: (CGPoint, UInt8) -> Void
    var onMove: (CGPoint) -> Void
    var onDrag: (PointerInput.Phase, CGPoint, UInt8) -> Void
    var onScroll: (CGPoint, Int32, Int32) -> Void
    var onPan: (CGSize) -> Void
    var onScale: (CGFloat, CGPoint, CGSize) -> Void

    func makeUIView(context: Context) -> PointerSurfaceView {
        let view = PointerSurfaceView()
        view.coordinator = context.coordinator
        return view
    }

    func updateUIView(_ uiView: PointerSurfaceView, context: Context) {
        let previous = context.coordinator.parent
        context.coordinator.parent = self
        uiView.coordinator = context.coordinator
        if previous.trackpad != trackpad || previous.video != video || previous.control != control
            || previous.trackpadViewport != trackpadViewport {
            uiView.cancelGestures(previous)
        }
    }

    static func dismantleUIView(_ uiView: PointerSurfaceView, coordinator: Coordinator) {
        uiView.cancelGestures(coordinator.parent)
        uiView.coordinator = nil
    }

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    final class Coordinator {
        var parent: PointerSurface
        init(parent: PointerSurface) { self.parent = parent }
    }
}

final class PointerSurfaceView: UIView, UIGestureRecognizerDelegate {
    weak var coordinator: PointerSurface.Coordinator?
    private var dragging = false
    private var longPressArmed = false
    private var longPressPoint = CGPoint.zero
    private var longPressLocation = CGPoint.zero
    private var lastDragPoint: CGPoint?
    private var lastPinchFocus = CGPoint.zero
    private var boundsSize = CGSize.zero
    private var lastTrackpad = CGPoint.zero
    private var lastPan = CGPoint.zero
    private var pinchStart: CGFloat = 1
    private var mouseDown = CGPoint.zero
    private var mouseDragging = false
    private var mouseIgnored = false
    private var scrollRemainder = CGPoint.zero
    private var lastTap: (time: TimeInterval, location: CGPoint)?
    private var pinch: UIPinchGestureRecognizer?
    private var twoFingerScroll: UIPanGestureRecognizer?

    private func currentModifiers(_ parent: PointerSurface) -> UInt8 {
        parent.modifiers
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isMultipleTouchEnabled = true
        // Apple Pencilは指と同じ操作として扱う。
        let direct = [NSNumber(value: UITouch.TouchType.direct.rawValue), NSNumber(value: UITouch.TouchType.pencil.rawValue)]
        let tap = UITapGestureRecognizer(target: self, action: #selector(tapped(_:)))
        tap.numberOfTouchesRequired = 1
        tap.buttonMaskRequired = .primary
        let twoFinger = UITapGestureRecognizer(target: self, action: #selector(twoFingerTapped(_:)))
        twoFinger.numberOfTouchesRequired = 2
        twoFinger.allowedTouchTypes = direct
        // マウスのボタンを押し続けても右クリックやドラッグの重複にならないよう、長押しは指だけにする。
        let press = UILongPressGestureRecognizer(target: self, action: #selector(pressed(_:)))
        press.allowableMovement = Self.touchSlop
        press.allowedTouchTypes = direct
        tap.require(toFail: press)
        // ボタンの指定だけでは指の操作を除外できず、タップや長押しで余分なクリックが送られる。
        let pointer = [NSNumber(value: UITouch.TouchType.indirectPointer.rawValue)]
        let secondary = UITapGestureRecognizer(target: self, action: #selector(secondaryTapped(_:)))
        secondary.buttonMaskRequired = .secondary
        secondary.allowedTouchTypes = pointer
        let middle = UITapGestureRecognizer(target: self, action: #selector(middleTapped(_:)))
        middle.buttonMaskRequired = .button(3)
        middle.allowedTouchTypes = pointer
        let pan = UIPanGestureRecognizer(target: self, action: #selector(panned(_:)))
        pan.maximumNumberOfTouches = 1
        pan.allowedTouchTypes = direct
        let mouseDrag = UIPanGestureRecognizer(target: self, action: #selector(mouseDragged(_:)))
        mouseDrag.allowedTouchTypes = pointer
        let scroll = UIPanGestureRecognizer(target: self, action: #selector(scrolled(_:)))
        scroll.minimumNumberOfTouches = 2
        scroll.maximumNumberOfTouches = 2
        scroll.allowedTouchTypes = direct
        let wheel = UIPanGestureRecognizer(target: self, action: #selector(wheeled(_:)))
        wheel.allowedScrollTypesMask = .all
        wheel.maximumNumberOfTouches = 0
        let pinch = UIPinchGestureRecognizer(target: self, action: #selector(pinched(_:)))
        let hover = UIHoverGestureRecognizer(target: self, action: #selector(hovered(_:)))
        hover.allowedTouchTypes = pointer
        self.pinch = pinch
        twoFingerScroll = scroll
        [tap, twoFinger, press, secondary, middle, pan, mouseDrag, scroll, wheel, pinch, hover].forEach {
            $0.delegate = self
            addGestureRecognizer($0)
        }
    }

    required init?(coder: NSCoder) { nil }

    private static let touchSlop: CGFloat = 8
    private static let doubleTapInterval: TimeInterval = 0.3

    override func layoutSubviews() {
        super.layoutSubviews()
        if bounds.size != boundsSize {
            if boundsSize != .zero, let parent = coordinator?.parent { cancelGestures(parent) }
            boundsSize = bounds.size
        }
    }

    // 表示の大きさや操作の方法が変わったら、途中の操作を終えて最初からやり直す。
    func cancelGestures(_ parent: PointerSurface) {
        if dragging {
            let point = lastDragPoint ?? (parent.trackpad ? parent.cursor : longPressPoint)
            parent.onDrag(.end, point, currentModifiers(parent))
        }
        dragging = false
        longPressArmed = false
        mouseDragging = false
        mouseIgnored = false
        lastTap = nil
        lastDragPoint = nil
        gestureRecognizers?.forEach {
            $0.isEnabled = false
            $0.isEnabled = true
        }
    }

    // 2本指の操作は拡大とスクロールのどちらか一方として扱う。
    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
        let pair: Set<ObjectIdentifier> = [ObjectIdentifier(gestureRecognizer), ObjectIdentifier(other)]
        if let pinch, let twoFingerScroll, pair == [ObjectIdentifier(pinch), ObjectIdentifier(twoFingerScroll)] { return false }
        return true
    }

    @objc private func tapped(_ gesture: UITapGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control else { return }
        let location = gesture.location(in: self)
        guard let point = parent.trackpad ? parent.cursor : mapped(location, parent) else { return }
        // トラックパッドモードではカーソルの位置を比べ、指を置く位置が離れていてもダブルクリックにする。
        let target = parent.trackpad
            ? VideoPointerMapping.project(point, view: parent.trackpadViewport ?? bounds.size, video: parent.video,
                                          scale: parent.scale, offset: parent.offset) ?? location
            : location
        let now = ProcessInfo.processInfo.systemUptime
        let double = lastTap.map {
            now - $0.time <= Self.doubleTapInterval && hypot(target.x - $0.location.x, target.y - $0.location.y) <= Self.touchSlop
        } ?? false
        lastTap = double ? nil : (now, target)
        parent.onTap(point, double ? 2 : 1, currentModifiers(parent))
    }

    @objc private func twoFingerTapped(_ gesture: UITapGestureRecognizer) {
        lastTap = nil
        guard let parent = coordinator?.parent, parent.control, parent.trackpad else { return }
        parent.onRightClick(parent.cursor, currentModifiers(parent))
    }

    @objc private func secondaryTapped(_ gesture: UITapGestureRecognizer) {
        clickPointer(gesture, middle: false)
    }

    @objc private func middleTapped(_ gesture: UITapGestureRecognizer) {
        clickPointer(gesture, middle: true)
    }

    private func clickPointer(_ gesture: UITapGestureRecognizer, middle: Bool) {
        lastTap = nil
        guard let parent = coordinator?.parent, parent.control,
              let point = mapped(gesture.location(in: self), parent) else { return }
        if parent.trackpad { parent.cursor = point }
        let modifiers = currentModifiers(parent)
        if middle { parent.onMiddleClick(point, modifiers) } else { parent.onRightClick(point, modifiers) }
    }

    @objc private func pressed(_ gesture: UILongPressGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control else { return }
        let location = gesture.location(in: self)
        let modifiers = currentModifiers(parent)
        switch gesture.state {
        case .began:
            lastTap = nil
            guard let point = parent.trackpad ? parent.cursor : mapped(location, parent) else { return }
            longPressArmed = true
            longPressPoint = point
            longPressLocation = location
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        case .changed:
            guard longPressArmed || dragging,
                  let point = parent.trackpad ? parent.cursor : clamped(location, parent) else { return }
            if longPressArmed,
               abs(location.x - longPressLocation.x) > Self.touchSlop || abs(location.y - longPressLocation.y) > Self.touchSlop {
                longPressArmed = false
                dragging = true
                parent.onDrag(.begin, longPressPoint, modifiers)
            }
            if dragging {
                lastDragPoint = point
                parent.onDrag(.move, point, modifiers)
            }
        case .ended, .cancelled, .failed:
            let point = parent.trackpad ? parent.cursor : clamped(location, parent)
            if dragging {
                parent.onDrag(.end, point ?? longPressPoint, modifiers)
                dragging = false
                lastDragPoint = nil
            } else if longPressArmed, gesture.state == .ended {
                parent.onRightClick(longPressPoint, modifiers)
            }
            longPressArmed = false
        default:
            break
        }
    }

    @objc func mouseDragged(_ gesture: UIPanGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control else { return }
        let location = gesture.location(in: self)
        switch gesture.state {
        case .began:
            lastTap = nil
            // パンを認識するまでの移動量を引いて、ボタンを押した位置からドラッグする。
            let translation = gesture.translation(in: self)
            mouseDown = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
            mouseDragging = false
            // 右ボタンなどのドラッグは左ボタンのドラッグとして送らない。
            mouseIgnored = gesture.buttonMask != .primary
            fallthrough
        case .changed:
            guard !mouseIgnored, hypot(location.x - mouseDown.x, location.y - mouseDown.y) > Self.touchSlop || mouseDragging else { return }
            if !mouseDragging {
                guard let start = mapped(mouseDown, parent) else {
                    mouseIgnored = true
                    return
                }
                mouseDragging = true
                dragging = true
                lastDragPoint = start
                parent.onDrag(.begin, start, currentModifiers(parent))
            }
            if let point = clamped(location, parent) {
                if parent.trackpad { parent.cursor = point }
                lastDragPoint = point
                parent.onDrag(.move, point, currentModifiers(parent))
            }
        case .ended, .cancelled, .failed:
            if mouseDragging, let lastDragPoint {
                let point = gesture.state == .ended ? clamped(location, parent) ?? lastDragPoint : lastDragPoint
                if parent.trackpad { parent.cursor = point }
                parent.onDrag(.end, point, currentModifiers(parent))
                self.lastDragPoint = nil
            }
            mouseDragging = false
            mouseIgnored = false
            dragging = false
        default:
            break
        }
    }

    @objc func panned(_ gesture: UIPanGestureRecognizer) {
        guard let parent = coordinator?.parent else { return }
        let location = gesture.location(in: self)
        if gesture.state == .began { lastTap = nil }
        if parent.trackpad, parent.control {
            // 移動と判定されるまでの指の動きもカーソルに反映する。
            if gesture.state == .began {
                let translation = gesture.translation(in: self)
                lastTrackpad = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
            }
            guard !dragging || gesture.state == .changed,
                  let image = VideoPointerMapping.imageSize(view: parent.trackpadViewport ?? bounds.size,
                                                           video: parent.video, scale: parent.scale) else {
                lastTrackpad = location
                return
            }
            // 指の移動量を画面上の距離のまま、感度を掛けてカーソルに反映する。
            let factor = CGFloat(parent.cursorSpeed) / 100
            let next = CGPoint(
                x: min(max(parent.cursor.x + (location.x - lastTrackpad.x) * factor / image.width, 0), 0.999_999),
                y: min(max(parent.cursor.y + (location.y - lastTrackpad.y) * factor / image.height, 0), 0.999_999)
            )
            lastTrackpad = location
            parent.cursor = next
            if !dragging { parent.onMove(next) }
            if parent.scale > 1 {
                parent.onPan(.zero)
            }
        } else if parent.scale > 1, !dragging {
            if gesture.state == .began { lastPan = .zero }
            let translation = gesture.translation(in: self)
            parent.onPan(CGSize(width: translation.x - lastPan.x, height: translation.y - lastPan.y))
            lastPan = translation
        }
    }

    @objc private func scrolled(_ gesture: UIPanGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control else { return }
        if gesture.state == .began {
            scrollRemainder = .zero
            lastTap = nil
        }
        let translation = gesture.translation(in: self)
        gesture.setTranslation(.zero, in: self)
        let factor = parent.trackpad ? CGFloat(parent.scrollSpeed) / 100 : 1
        // 小さな移動は端数を持ち越し、ゆっくりしたスクロールも届くようにする。
        let delta = CGPoint(x: translation.x * factor + scrollRemainder.x, y: translation.y * factor + scrollRemainder.y)
        let dx = max(-120, min(120, delta.x.rounded(.towardZero)))
        let dy = max(-120, min(120, delta.y.rounded(.towardZero)))
        scrollRemainder = CGPoint(x: delta.x - delta.x.rounded(.towardZero), y: delta.y - delta.y.rounded(.towardZero))
        guard dx != 0 || dy != 0 else { return }
        let point = parent.trackpad ? parent.cursor : mapped(gesture.location(in: self), parent)
        if let point { parent.onScroll(point, Int32(dx), Int32(dy)) }
    }

    // マウスのホイールはトラックパッドの感度を掛けず、ボタンを押している間は送らない。
    @objc private func wheeled(_ gesture: UIPanGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control, !mouseDragging, !dragging else { return }
        let translation = gesture.translation(in: self)
        gesture.setTranslation(.zero, in: self)
        let dx = max(-120, min(120, translation.x.rounded()))
        let dy = max(-120, min(120, translation.y.rounded()))
        guard dx != 0 || dy != 0, let point = mapped(gesture.location(in: self), parent) else { return }
        parent.onScroll(point, Int32(dx), Int32(dy))
    }

    // 2本の指の中点の移動で表示位置も動かす。
    @objc private func pinched(_ gesture: UIPinchGestureRecognizer) {
        guard let parent = coordinator?.parent else { return }
        var focus = gesture.location(in: self)
        // 折り目を挟んだ操作面でのピンチは、映像側の同じ相対位置を中心にする。
        if let viewport = parent.trackpadViewport, bounds.width > 0, bounds.height > 0 {
            focus.x *= viewport.width / bounds.width
            focus.y *= viewport.height / bounds.height
        }
        if gesture.state == .began {
            pinchStart = parent.scale
            lastPinchFocus = focus
            lastTap = nil
        }
        guard gesture.numberOfTouches >= 2 || gesture.state != .changed else { return }
        parent.onScale(pinchStart * gesture.scale, lastPinchFocus,
                       CGSize(width: focus.x - lastPinchFocus.x, height: focus.y - lastPinchFocus.y))
        lastPinchFocus = focus
    }

    @objc private func hovered(_ gesture: UIHoverGestureRecognizer) {
        guard let parent = coordinator?.parent, parent.control, gesture.state == .changed,
              let point = mapped(gesture.location(in: self), parent) else { return }
        if parent.trackpad { parent.cursor = point }
        parent.onMove(point)
    }

    private func mapped(_ location: CGPoint, _ parent: PointerSurface) -> CGPoint? {
        VideoPointerMapping.normalize(location, view: bounds.size, video: parent.video, scale: parent.scale, offset: parent.offset)
    }

    private func clamped(_ location: CGPoint, _ parent: PointerSurface) -> CGPoint? {
        VideoPointerMapping.normalizeClamped(location, view: bounds.size, video: parent.video, scale: parent.scale, offset: parent.offset)
    }
}
