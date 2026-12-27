import SwiftUI
import KomadoProtocol
@preconcurrency import LiveKitWebRTC

struct SessionFullscreenKey: PreferenceKey {
    static let defaultValue: Bool? = nil

    static func reduce(value: inout Bool?, nextValue: () -> Bool?) {
        value = nextValue() ?? value
    }
}

struct SessionView: View {
    @ObservedObject var session: SessionModel
    @EnvironmentObject private var model: AppModel
    let target: ShareTarget
    @State private var showKeyboard = false
    @State private var modifiers: UInt8 = 0
    @State private var hardwareModifiers: UInt8 = 0
    @State private var more = false
    @State private var statisticsPresented = false
    @State private var helpPresented = false
    @State private var trackpadSettingsPresented = false
    @State private var fullscreen = false
    @State private var spanFold = false
    @State private var controlsBias = CGPoint(x: 1, y: -1)
    @State private var controlsDragStart: CGPoint?
    @State private var controlsSize = CGSize.zero
    @State private var zoomControls = false
    @State private var containerSize = CGSize.zero
    @State private var cursorDraft: Double = 100
    @State private var scrollDraft: Double = 100
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var scale: CGFloat = 1
    @State private var offset: CGSize = .zero
    @State private var cursor = CGPoint(x: 0.5, y: 0.5)
    @State private var videoSize = CGSize.zero
    @State private var viewSize = CGSize.zero
    @State private var separateControls = false
    @State private var fitSize = CGSize.zero
    @State private var keyboardPresented = false
    @State private var keyBarWidth: CGFloat = 0
    @State private var lastTap: CGPoint?
    @FocusState private var hardwareFocused: Bool

    var body: some View {
        GeometryReader { proxy in
            let layout = SessionLayout(size: proxy.size, fold: proxy.foldFrame)
            let canSpan = layout.controls != nil && !keyboardVisible
            let spanning = fullscreen && spanFold && canSpan
            let display = spanning ? CGRect(origin: .zero, size: proxy.size) : layout.display
            let split = layout.controls != nil && !spanning
            HStack(spacing: 0) {
                VStack(spacing: 0) {
                    videoArea(separateControls: split)
                        .clipped()
                        .ignoresSafeArea(.container, edges: fullscreen && !keyboardVisible ? .all : [])
                    if !split { bottomBar }
                }
                if !split, landscape, !fullscreen, !keyboardVisible { sideRail }
            }
            .frame(width: display.width, height: display.height)
            .position(x: display.midX, y: display.midY)
            .onChange(of: split, initial: true) { _, enabled in separateControls = enabled }

            if !spanning, let controls = layout.controls {
                foldedControls(size: controls.size)
                    .environment(\.colorScheme, fullscreen ? .dark : colorScheme)
                    .frame(width: controls.width, height: controls.height)
                    .position(x: controls.midX, y: controls.midY)
            }

            if fullscreen {
                // 映像を折り目の両側に広げても、操作バーは折り目に重ならない範囲で動かす。
                fullscreenControls(canSpan: canSpan)
                    .frame(width: layout.display.width, height: layout.display.height)
                    .position(x: layout.display.midX, y: layout.display.midY)
            }
        }
        .background(fullscreen ? Color.black : Color(uiColor: .systemBackground))
        .preference(key: SessionFullscreenKey.self, value: fullscreen)
        // キーボードの表示に影響されない画面全体の大きさで縦横を判定する。
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onAppear { containerSize = proxy.size }
                    .onChange(of: proxy.size) { _, size in containerSize = size }
            }
            .ignoresSafeArea()
        }
        .background {
            if session.control {
                KeyboardInputField(session: session, password: session.keyboardField == .password, modifiers: modifiers,
                                   softwareKeyboard: showKeyboard,
                                   onText: { session.sendText($0) },
                                   onPreview: { session.previewComposition($0) },
                                   onKey: { session.sendKey($0, modifiers: $1) },
                                   onHardwareModifiers: { hardwareModifiers = $0 },
                                   onKeyboardHidden: {
                                       showKeyboard = false
                                       modifiers = 0
                                       session.hidePreviewUntilFinished()
                                   })
                    .frame(width: 1, height: 1)
            }
        }
        .navigationBarBackButtonHidden(true)
        .toolbar(navigationBarHidden ? .hidden : .automatic, for: .navigationBar)
        .statusBarHidden(fullscreen || (landscape && session.control && keyboardVisible))
        .focusable()
        .focused($hardwareFocused)
        .onKeyPress(phases: .down) { press in
            handleHardware(press) ? .handled : .ignored
        }
        .toolbar {
            ToolbarItem(placement: .navigation) {
                Button { goBack() } label: { Image(systemName: "chevron.backward") }
                    .accessibilityLabel("戻る")
            }
            ToolbarItem(placement: .principal) {
                VStack(spacing: 0) {
                    Text(title).lineLimit(1)
                    if let subtitle {
                        Text(subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                    }
                    if session.firstFrame, !session.control {
                        Text("表示のみ").font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
        }
        .sheet(isPresented: $more) { moreSheet }
        .sheet(isPresented: $statisticsPresented) { statisticsSheet }
        .sheet(isPresented: $helpPresented) { helpSheet }
        .sheet(isPresented: $trackpadSettingsPresented) { trackpadSheet }
        .onAppear { hardwareFocused = true }
        .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
        .onChange(of: session.firstFrame, initial: true) { _, ready in
            UIApplication.shared.isIdleTimerDisabled = ready
            if !ready {
                more = false
                zoomControls = false
            }
        }
        .onChange(of: zoomAvailable) { _, available in
            if !available { zoomControls = false }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { _ in
            keyboardPresented = true
        }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardDidHideNotification)) { _ in
            keyboardPresented = false
            updateViewSize(viewSize)
        }
        .onChange(of: session.inputReady) { _, ready in
            if !ready {
                modifiers = 0
                session.hidePreviewUntilFinished()
            }
        }
        // 画面の向きが変わったら、変換中の文字を確定する。
        .onChange(of: landscape) { _, _ in session.finishComposition() }
        .onChange(of: session.trackpad) { _, enabled in
            lastTap = nil
            guard enabled else { return }
            // トラックパッドモードでは、表示中の範囲の中央からカーソルを始める。
            let center = CGPoint(x: viewSize.width / 2, y: viewSize.height / 2)
            cursor = VideoPointerMapping.normalize(center, view: viewSize, video: currentVideoSize, scale: displayScale, offset: offset)
                ?? CGPoint(x: 0.5, y: 0.5)
            session.move(at: cursor)
        }
    }

    private func videoArea(separateControls: Bool) -> some View {
        GeometryReader { geometry in
            ZStack {
                Color.black
                if let track = session.media.videoTrack {
                    VideoTrackView(track: track, onVideoSize: { size in
                        videoSize = size
                        session.noteVideoSize(size)
                    }, onFirstFrame: { session.noteFirstFrame() })
                        .scaleEffect(displayScale)
                        .offset(offset)
                        .overlay {
                            if session.control, session.trackpad || separateControls,
                               let point = VideoPointerMapping.project(cursor, view: geometry.size, video: currentVideoSize, scale: displayScale, offset: offset) {
                                ZStack {
                                    Circle().stroke(.black, lineWidth: 4)
                                    Circle().stroke(.white, lineWidth: 2)
                                }
                                .frame(width: 14, height: 14)
                                .position(point)
                            }
                        }
                    pointerSurface(trackpad: session.trackpad && !separateControls, viewport: geometry.size)
                        .accessibilityLabel(videoDescription)
                }
                if !session.firstFrame {
                    VStack(spacing: 12) {
                        ProgressView(session.reconnecting ? session.status : session.media.status)
                            .tint(.white)
                            .foregroundStyle(.white)
                        if session.textDeliveryUnconfirmed {
                            Text(SessionModel.textUnconfirmedMessage)
                                .font(.callout)
                                .foregroundStyle(.white)
                                .multilineTextAlignment(.center)
                        }
                        if session.reconnectWaiting {
                            Button("接続し直す") { session.reconnectNow() }
                                .buttonStyle(.borderedProminent)
                        }
                    }
                    .padding()
                }
                if session.firstFrame, session.media.interrupted {
                    Text("接続が不安定です。回復するまで操作を止めています…")
                        .font(.callout)
                        .padding(8)
                        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 8))
                        .frame(maxHeight: .infinity, alignment: .top)
                        .padding(.top, 8)
                }
                if session.control, session.inputReady, showKeyboard || keyboardVisible, let preview = session.previewText {
                    Text(preview)
                        .underline()
                        .lineLimit(1)
                        .truncationMode(.head)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 4)
                        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 8))
                        .frame(maxHeight: .infinity, alignment: .bottom)
                        .padding(8)
                }
                if zoomControls, !keyboardVisible {
                    zoomControlsView
                        .frame(maxHeight: .infinity, alignment: .bottom)
                }
                if let toast = session.toast {
                    ToastView(text: toast) { session.toast = nil }
                        .frame(maxHeight: .infinity, alignment: .bottom)
                }
            }
            .onAppear { updateViewSize(geometry.size) }
            .onChange(of: geometry.size) { _, size in updateViewSize(size) }
        }
    }

    private func pointerSurface(trackpad: Bool, viewport: CGSize) -> some View {
        func followTouch(_ point: CGPoint) {
            if separateControls && !trackpad { cursor = point }
        }

        return PointerSurface(
            control: session.control,
            trackpad: trackpad,
            trackpadViewport: trackpad ? viewport : nil,
            scale: displayScale,
            offset: offset,
            video: currentVideoSize,
            cursor: $cursor,
            cursorSpeed: session.cursorSpeed,
            scrollSpeed: session.scrollSpeed,
            modifiers: modifiers | hardwareModifiers,
            onTap: { point, count, mods in
                lastTap = point
                followTouch(point)
                if count == 2 { session.doubleClick(at: point, modifiers: mods) }
                else { session.click(at: point, modifiers: mods) }
            },
            onRightClick: { point, modifiers in
                followTouch(point)
                session.click(at: point, button: .right, modifiers: modifiers)
            },
            onMiddleClick: { point, modifiers in
                followTouch(point)
                session.click(at: point, button: .middle, modifiers: modifiers)
            },
            onMove: { point in
                followTouch(point)
                session.move(at: point)
            },
            onDrag: { phase, point, mods in
                followTouch(point)
                session.drag(phase, at: point, modifiers: mods)
            },
            onScroll: { point, dx, dy in session.scroll(horizontal: dx, vertical: dy, at: point) },
            onPan: { translation in
                if trackpad, session.control, displayScale > 1 {
                    offset = VideoPointerMapping.keepVisible(cursor, offset: offset, view: viewport,
                                                             video: currentVideoSize, scale: displayScale, margin: 10)
                } else {
                    lastTap = nil
                    offset = VideoPointerMapping.clamp(
                        CGSize(width: offset.width + translation.width, height: offset.height + translation.height),
                        view: viewport, video: currentVideoSize, scale: displayScale)
                }
            },
            onScale: { value, focus, pan in
                lastTap = nil
                let next = min(max(value / fitRatio, 1), 4)
                let ratio = next / max(scale, 0.001)
                let center = CGPoint(x: viewport.width / 2, y: viewport.height / 2)
                offset = CGSize(width: focus.x - center.x - (focus.x - center.x - offset.width) * ratio,
                                height: focus.y - center.y - (focus.y - center.y - offset.height) * ratio)
                scale = next
                offset = CGSize(width: offset.width + pan.width, height: offset.height + pan.height)
                clampOffset()
            }
        )
    }

    private func foldedControls(size: CGSize) -> some View {
        VStack(spacing: 0) {
            ZStack {
                RoundedRectangle(cornerRadius: 18)
                    .fill(Color(uiColor: .secondarySystemBackground))
                Label(session.control ? "トラックパッド" : "表示のみ",
                      systemImage: session.control ? "rectangle.and.hand.point.up.left" : "eye")
                    .font(.body)
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                    .accessibilityHidden(true)
                if session.firstFrame {
                    pointerSurface(trackpad: true, viewport: viewSize)
                        .accessibilityLabel(session.control ? "トラックパッド" : "表示位置の操作")
                        .accessibilityHint(session.control
                            ? "指を動かしてカーソルを移動し、タップでクリックします。"
                            : "ピンチで拡大・縮小、ドラッグで表示位置を移動します。")
                }
            }
            .padding(8)
            if session.control, !fullscreen || keyboardVisible {
                keyAccessory
            }
            if !fullscreen {
                let style: ToolbarButtonStyle = size.width < 340 || size.height < 220 || dynamicTypeSize.isAccessibilitySize ? .icon : .labeled
                HStack(spacing: 0) {
                    if navigationBarHidden {
                        toolbarButton("戻る", "chevron.backward", style: style) { goBack() }
                    }
                    toolbarButton("アプリ", "square.grid.2x2", enabled: session.firstFrame, style: style) { session.returnToCatalog() }
                    if session.control {
                        toolbarButton("キーボード", "keyboard", enabled: session.inputReady, checked: showKeyboard,
                                      style: style) { toggleKeyboard() }
                    }
                    toolbarButton("その他", "ellipsis.circle", enabled: session.firstFrame, style: style) { more = true }
                }
                .background(.bar)
            }
        }
    }

    @ViewBuilder
    private var bottomBar: some View {
        if session.control, !fullscreen || keyboardVisible {
            VStack(spacing: 0) {
                if !landscape, !keyboardVisible, !fullscreen {
                    Text(session.trackpad ? "トラックパッドモード" : "直接タッチモード")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal)
                        .padding(.top, 4)
                }
                if landscape, keyboardVisible, !fullscreen {
                    HStack(spacing: 0) {
                        keyAccessory
                        Divider().frame(height: 28)
                        HStack(spacing: 0) { shareButtons(iconOnly: true) }
                            .padding(.horizontal, 4)
                    }
                } else {
                    keyAccessory
                }
            }
            .background(.bar)
        }
        if !fullscreen, !landscape {
            toolbar
        }
    }

    private var title: String {
        switch target {
        case .desktop: "画面全体"
        case let .display(display): display.name
        case let .application(application): application.name
        case let .window(window): window.application
        }
    }

    private var subtitle: String? {
        switch target {
        case .window: session.windowTitle
        case .application: nil
        case .desktop, .display: session.host.name
        }
    }

    private var toolbar: some View {
        Group {
            // 文字を大きくしている狭い画面では、アイコンを省いて2行に並べる。
            if dynamicTypeSize >= .accessibility1, containerSize.width < 480 {
                VStack(spacing: 0) {
                    HStack(spacing: 0) {
                        toolbarButton("アプリ", "square.grid.2x2", enabled: session.firstFrame, style: .text) { session.returnToCatalog() }
                        if session.control {
                            toolbarButton("キーボード", "keyboard", enabled: session.inputReady, checked: showKeyboard, style: .text) { toggleKeyboard() }
                        } else {
                            toolbarButton("その他", "ellipsis.circle", enabled: session.firstFrame, style: .text) { more = true }
                        }
                    }
                    if session.control {
                        HStack(spacing: 0) {
                            toolbarButton("トラックパッド", "rectangle.and.hand.point.up.left", enabled: trackpadAvailable,
                                          checked: session.trackpad, style: .text) { session.trackpad.toggle() }
                            toolbarButton("その他", "ellipsis.circle", enabled: session.firstFrame, style: .text) { more = true }
                        }
                    }
                }
            } else {
                HStack(spacing: 0) {
                    shareButtons(iconOnly: false)
                }
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 4)
        .background(.bar)
    }

    private var sideRail: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 4) {
                    if session.firstFrame, !session.control {
                        Text("表示のみ")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.top, 8)
                    }
                    toolbarButton("戻る", "chevron.backward") { goBack() }
                    shareButtons(iconOnly: false, includeMore: false)
                }
                .padding(.vertical, 4)
            }
            toolbarButton("その他", "ellipsis.circle", enabled: session.firstFrame) { more = true }
                .padding(.bottom, 4)
        }
        .frame(width: 92)
        .background(.bar)
    }

    @ViewBuilder
    private func shareButtons(iconOnly: Bool, includeMore: Bool = true) -> some View {
        let style: ToolbarButtonStyle = iconOnly ? .icon : .labeled
        toolbarButton("アプリ", "square.grid.2x2", enabled: session.firstFrame, style: style) { session.returnToCatalog() }
        if session.control {
            toolbarButton("キーボード", "keyboard", enabled: session.inputReady, checked: showKeyboard, style: style) { toggleKeyboard() }
            toolbarButton("トラックパッド", "rectangle.and.hand.point.up.left", enabled: trackpadAvailable,
                          checked: session.trackpad, style: style) { session.trackpad.toggle() }
        }
        if includeMore {
            toolbarButton("その他", "ellipsis.circle", enabled: session.firstFrame, style: style) { more = true }
        }
    }

    private enum ToolbarButtonStyle { case labeled, icon, text }

    private func toolbarButton(_ title: String, _ icon: String, enabled: Bool = true, checked: Bool? = nil,
                               style: ToolbarButtonStyle = .labeled, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Group {
                switch style {
                case .labeled:
                    VStack(spacing: 2) {
                        Image(systemName: icon).font(.title3)
                        Text(title).font(.caption2).multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity, minHeight: 44)
                case .icon:
                    Image(systemName: icon).font(.title3).frame(width: 44, height: 44)
                case .text:
                    Text(title).font(.caption).multilineTextAlignment(.center).frame(maxWidth: .infinity, minHeight: 44)
                }
            }
            .padding(.vertical, 2)
            .background(checked == true ? Color.accentColor.opacity(0.2) : .clear, in: RoundedRectangle(cornerRadius: 10))
            .contentShape(Rectangle())
        }
        .disabled(!enabled)
        .accessibilityLabel(title)
        .accessibilityAddTraits(checked == nil ? [] : checked == true ? [.isToggle, .isSelected] : .isToggle)
    }

    private func fullscreenControls(canSpan: Bool) -> some View {
        GeometryReader { proxy in
            let available = CGSize(width: max(proxy.size.width - controlsSize.width, 0),
                                   height: max(proxy.size.height - controlsSize.height, 0))
            HStack(spacing: 0) {
                Button { controlsBias.y = controlsBias.y < 0 ? 1 : -1 } label: {
                    Image(systemName: "line.3.horizontal").frame(width: 44, height: 44)
                }
                .accessibilityLabel(controlsBias.y < 0 ? "操作バーを下に移動" : "操作バーを上に移動")
                if canSpan {
                    Button { spanFold.toggle() } label: {
                        Image(systemName: spanFold ? "rectangle.split.2x1" : "arrow.up.left.and.arrow.down.right")
                            .frame(width: 44, height: 44)
                    }
                    .accessibilityLabel(spanFold ? "映像と操作面を分ける" : "折り目をまたいで表示")
                }
                if session.control {
                    Button { toggleKeyboard() } label: {
                        Image(systemName: "keyboard").frame(width: 44, height: 44)
                    }
                    .disabled(!session.inputReady)
                    .accessibilityLabel("キーボード")
                    .accessibilityAddTraits(showKeyboard ? [.isToggle, .isSelected] : .isToggle)
                }
                Button {
                    fullscreen = false
                    spanFold = false
                } label: {
                    ViewThatFits(in: .horizontal) {
                        Text("全画面を終了").padding(.horizontal, 12).frame(minHeight: 44)
                        Image(systemName: "arrow.down.right.and.arrow.up.left").frame(width: 44, height: 44)
                    }
                }
                .accessibilityLabel("全画面を終了")
            }
            .padding(.horizontal, 4)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
            .fixedSize(horizontal: false, vertical: true)
            .onGeometryChange(for: CGSize.self) { $0.size } action: { controlsSize = $0 }
            .position(x: controlsSize.width / 2 + (controlsBias.x + 1) / 2 * available.width,
                      y: controlsSize.height / 2 + (controlsBias.y + 1) / 2 * available.height)
            .gesture(DragGesture().onChanged { value in
                let start = controlsDragStart ?? controlsBias
                controlsDragStart = start
                func moved(_ origin: CGFloat, _ delta: CGFloat, _ length: CGFloat) -> CGFloat {
                    length > 0 ? min(max(origin + 2 * delta / length, -1), 1) : origin
                }
                controlsBias = CGPoint(x: moved(start.x, value.translation.width, available.width),
                                       y: moved(start.y, value.translation.height, available.height))
            }.onEnded { _ in controlsDragStart = nil })
        }
        .padding(8)
    }

    private var zoomControlsView: some View {
        HStack(spacing: 0) {
            Button { zoom(by: 1 / 1.5) } label: { Image(systemName: "minus.magnifyingglass").frame(width: 44, height: 44) }
                .accessibilityLabel("縮小")
            Button("全体を表示") { resetZoom() }
                .padding(.horizontal, 8)
            Button { zoom(by: 1.5) } label: { Image(systemName: "plus.magnifyingglass").frame(width: 44, height: 44) }
                .accessibilityLabel("拡大")
            Divider().frame(height: 24)
            Button { zoomControls = false } label: { Image(systemName: "xmark").frame(width: 44, height: 44) }
                .accessibilityLabel("拡大・縮小を閉じる")
        }
        .padding(.horizontal, 4)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
        .padding()
    }

    private func zoom(by factor: CGFloat) {
        let next = min(max(scale * factor, 1), 4)
        let ratio = next / scale
        offset = CGSize(width: offset.width * ratio, height: offset.height * ratio)
        scale = next
        clampOffset()
    }

    private func resetZoom() {
        scale = 1
        offset = .zero
        clampOffset()
    }

    private var landscape: Bool { containerSize.width > containerSize.height }

    private var zoomAvailable: Bool { currentVideoSize.width > 0 && currentVideoSize.height > 0 }

    private var trackpadAvailable: Bool { session.inputReady && zoomAvailable }

    // iPadでは外部キーボード用の入力欄にフォーカスしただけでも表示通知が届く。
    private var keyboardVisible: Bool { showKeyboard && keyboardPresented }

    private var navigationBarHidden: Bool { fullscreen || landscape || keyboardVisible }

    private func toggleKeyboard() {
        if showKeyboard { modifiers = 0 }
        showKeyboard.toggle()
    }

    private var keyAccessory: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: Self.keySpacing) {
                keyButton("Esc", .escape)
                keyButton("Tab", .tab)
                modifierButton("⌘", 1)
                modifierButton("⌥", 2)
                modifierButton("Ctrl", 4)
                modifierButton("Shift", 8)
                keyButton("↑", .up, label: "上向き矢印")
                keyButton("←", .left, label: "左向き矢印")
                keyButton("↓", .down, label: "下向き矢印")
                keyButton("→", .right, label: "右向き矢印")
                keyButton("Return", .enter)
                keyButton("⌫", .backspace, label: "前の文字を削除")
                keyButton("⌦", .delete, label: "後ろの文字を削除")
                ForEach(1...12, id: \.self) { number in
                    keyButton("F\(number)", KeyboardKey.Key(rawValue: "f\(number)") ?? .f1)
                }
                keyButton("Home", .home)
                keyButton("End", .end)
                keyButton("PgUp", .pageup)
                keyButton("PgDn", .pagedown)
            }
            .padding(.horizontal, Self.keyBarPadding)
        }
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onAppear { keyBarWidth = proxy.size.width }
                    .onChange(of: proxy.size.width) { _, width in keyBarWidth = width }
            }
        }
        // 端をぼかして、横にスクロールできることを示す。
        .mask {
            LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.04),
                                   .init(color: .black, location: 0.96), .init(color: .clear, location: 1)],
                           startPoint: .leading, endPoint: .trailing)
        }
        .padding(.vertical, 8)
        .disabled(!session.inputReady)
    }

    private var moreSheet: some View {
        NavigationStack {
            List {
                Section {
                    moreButton("全画面表示", "arrow.up.left.and.arrow.down.right") { fullscreen = true }
                        .disabled(!session.firstFrame)
                    moreButton("拡大・縮小", "plus.magnifyingglass") { zoomControls = true }
                        .disabled(!zoomAvailable)
                    if session.control {
                        moreButton("Macへコピー", "doc.on.doc") { session.copyToMac() }
                            .disabled(!session.clipboardReady)
                        moreButton("Macからコピー", "doc.on.clipboard") { session.copyFromMac() }
                            .disabled(!session.clipboardReady)
                    }
                }
                if session.control {
                    Section("設定") {
                        moreButton("トラックパッドの感度", "rectangle.and.hand.point.up.left") {
                            cursorDraft = Double(session.cursorSpeed)
                            scrollDraft = Double(session.scrollSpeed)
                            trackpadSettingsPresented = true
                        }
                        .disabled(!(session.trackpad || separateControls) || !trackpadAvailable)
                        Toggle(isOn: Binding(
                            get: { session.automaticClipboard },
                            set: { session.setAutomaticClipboard($0) }
                        )) {
                            Label {
                                Text("クリップボードを自動同期")
                                Text("両端で許可が必要です。機密情報が転送される場合があります。")
                            } icon: {
                                Image(systemName: "arrow.triangle.2.circlepath")
                            }
                        }
                        .disabled(!session.inputReady)
                        if case .window = target {
                            Toggle(isOn: Binding(
                                get: { session.resizeWindow },
                                set: { session.setResizeWindow($0) }
                            )) {
                                Label("ウインドウサイズを自動調整", systemImage: "macwindow")
                            }
                            .disabled(!session.inputReady)
                        }
                    }
                }
                Section {
                    if session.control {
                        moreButton("操作方法", "questionmark.circle") { helpPresented = true }
                    }
                    moreButton("接続情報", "info.circle") {
                        session.resetStatistics()
                        statisticsPresented = true
                    }
                    .disabled(!session.firstFrame)
                    moreButton("Macの一覧に戻る", "desktopcomputer") { returnToMacs() }
                }
            }
            .navigationTitle("その他")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる") { more = false } } }
        }
        .presentationDetents([.medium, .large])
    }

    private func moreButton(_ title: String, _ symbol: String, action: @escaping () -> Void) -> some View {
        Button {
            more = false
            action()
        } label: {
            Label(title, systemImage: symbol)
        }
        .tint(.primary)
    }

    private var statisticsSheet: some View {
        NavigationStack {
            ScrollView {
                Text(session.statistics ?? "接続情報を取得しています…")
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
            }
            .navigationTitle("接続情報")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("閉じる") { statisticsPresented = false } }
            }
            .task(id: session.firstFrame) {
                session.resetStatistics()
                guard session.firstFrame else {
                    session.statistics = "接続情報を取得しています…"
                    return
                }
                while !Task.isCancelled, await session.refreshStatistics() {
                    try? await Task.sleep(for: .seconds(1))
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private var helpSheet: some View {
        NavigationStack {
            List(controlHelp, id: \.self) { Text($0) }
                .navigationTitle("操作方法")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる") { helpPresented = false } } }
        }
        .presentationDetents([.medium])
    }

    private var trackpadSheet: some View {
        NavigationStack {
            Form {
                VStack(alignment: .leading) {
                    Text("カーソル速度：\(Int(cursorDraft))%")
                    Slider(value: $cursorDraft, in: 50...200, step: 1)
                        .accessibilityLabel("カーソル速度")
                }
                VStack(alignment: .leading) {
                    Text("スクロール感度：\(Int(scrollDraft))%")
                    Slider(value: $scrollDraft, in: 50...200, step: 1)
                        .accessibilityLabel("スクロール感度")
                }
                Button("標準に戻す") {
                    cursorDraft = 100
                    scrollDraft = 100
                }
                .disabled(Int(cursorDraft) == 100 && Int(scrollDraft) == 100)
            }
            .navigationTitle("トラックパッドの感度")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { trackpadSettingsPresented = false } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        session.setTrackpadSensitivity(cursor: Int(cursorDraft), scroll: Int(scrollDraft))
                        trackpadSettingsPresented = false
                    }
                }
            }
        }
        .presentationDetents([.medium])
    }

    private var controlHelp: [String] {
        var items = [session.trackpad && !separateControls ? "指を動かしてカーソルを移動し、タップでクリック" : "タップでクリック"]
        if separateControls { items.append("トラックパッドで指を動かしてカーソルを移動し、タップでクリック") }
        items.append("ダブルタップでダブルクリック")
        items.append("長押しで右クリック")
        if session.trackpad || separateControls { items.append("トラックパッドを2本指でタップして右クリック") }
        items.append("長押し後の移動でドラッグ")
        items.append("2本指の移動でスクロール")
        items.append("マウスの移動でカーソルを移動")
        items.append("ピンチで拡大・縮小")
        return items
    }

    private var videoDescription: String {
        guard session.control else { return "Macの画面。ピンチで拡大・縮小、ドラッグまたは矢印キーで表示位置を移動します。" }
        return ([session.trackpad && !separateControls ? "トラックパッド" : "Macの画面"] + controlHelp).joined(separator: "。") + "。"
    }

    private var currentVideoSize: CGSize {
        let layout = session.pointerVideoSize
        return layout == .zero ? videoSize : layout
    }

    // キーボードで表示領域が狭まっても映像を縮めず、開く前の大きさのまま表示位置を動かせるようにする。
    private var fitRatio: CGFloat {
        let video = currentVideoSize
        guard fitSize.width > 0, fitSize.height > 0, viewSize.width > 0, viewSize.height > 0,
              video.width > 0, video.height > 0 else { return 1 }
        let ratio = min(fitSize.width / video.width, fitSize.height / video.height)
            / min(viewSize.width / video.width, viewSize.height / video.height)
        return ratio.isFinite ? max(ratio, 1) : 1
    }

    private var displayScale: CGFloat { scale * fitRatio }

    private func updateViewSize(_ size: CGSize) {
        let keyboardOpen = keyboardVisible || showKeyboard
        if !keyboardOpen || fitSize == .zero || size.width != fitSize.width { fitSize = size }
        viewSize = size
        session.noteViewSize(fitSize)
        clampOffset()
        // 入力位置がキーボードに隠れないよう、最後に触れた位置かカーソルを表示範囲に入れる。
        guard size.width < fitSize.width || size.height < fitSize.height,
              let focus = session.trackpad ? cursor : lastTap else { return }
        offset = VideoPointerMapping.keepVisible(focus, offset: offset, view: viewSize, video: currentVideoSize,
                                                 scale: displayScale, margin: 32)
    }

    private func clampOffset() {
        offset = VideoPointerMapping.clamp(offset, view: viewSize, video: currentVideoSize, scale: displayScale)
    }

    private func handleHardware(_ press: KeyPress) -> Bool {
        // 操作できるときは入力欄がキーを受け取るため、ここでは表示位置の移動だけを扱う。
        if !session.control, displayScale > 1 {
            let step: CGFloat = 48
            switch press.key {
            case .leftArrow: offset.width += step
            case .rightArrow: offset.width -= step
            case .upArrow: offset.height += step
            case .downArrow: offset.height -= step
            default: return false
            }
            clampOffset()
            return true
        }
        return false
    }

    private static let keySpacing: CGFloat = 6
    private static let keyBarPadding: CGFloat = 8

    // 端のキーを一部だけ見せ、横にスクロールできることが分かるようにする。
    private var keyWidth: CGFloat {
        let available = keyBarWidth - Self.keyBarPadding * 2 + Self.keySpacing
        guard available > 0 else { return 48 }
        let columns = max(1, Int(available / (48 + Self.keySpacing) - 0.6))
        return available / (CGFloat(columns) + 0.6) - Self.keySpacing
    }

    private func keyLabel(_ title: String) -> some View {
        Text(title).lineLimit(1).frame(minWidth: max(keyWidth - 24, 0))
    }

    private func modifierButton(_ title: String, _ bit: UInt8) -> some View {
        let active = modifiers & bit != 0
        return Button {
            let selected = modifiers ^ bit
            // 修飾キーの有無が変わるときは入力方法が変わるため、変換中の文字を先に確定する。
            if (modifiers == 0) != (selected == 0) { session.finishComposition() }
            session.cancelPendingInput()
            modifiers = selected
            if modifiers != 0 { showKeyboard = true }
        } label: {
            keyLabel(title)
        }
        .buttonStyle(KeyButtonStyle(selected: active))
        .accessibilityLabel([1: "Command", 2: "Option", 4: "Control", 8: "Shift"][bit] ?? title)
        .accessibilityAddTraits(modifiers & bit == 0 ? .isToggle : [.isToggle, .isSelected])
    }

    private func keyButton(_ title: String, _ key: KeyboardKey.Key, label: String? = nil) -> some View {
        Button { session.sendKey(key, modifiers: modifiers) } label: { keyLabel(title) }
            .buttonStyle(KeyButtonStyle(selected: false))
            .accessibilityLabel(label ?? title)
    }

    // アプリ一覧へ戻る途中でもう一度戻ると、Macの一覧まで戻る。
    private func goBack() {
        if session.returning { returnToMacs() } else { session.returnToCatalog() }
    }

    private func returnToMacs() {
        model.selected = nil
    }
}

// Macのキーとして押せることが分かるよう、修飾キーも他のキーと同じ枠で表示し、選択中だけ塗る。
private struct KeyButtonStyle: ButtonStyle {
    let selected: Bool
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body)
            .padding(.horizontal, 12)
            .frame(minHeight: 40)
            .foregroundStyle(selected ? Color.white : Color.primary)
            .background {
                RoundedRectangle(cornerRadius: 8)
                    .fill(selected ? Color.accentColor : configuration.isPressed ? Color.primary.opacity(0.12) : Color.clear)
            }
            .overlay {
                RoundedRectangle(cornerRadius: 8).strokeBorder(selected ? Color.accentColor : Color.secondary.opacity(0.6))
            }
            .opacity(isEnabled ? 1 : 0.4)
    }
}

private struct VideoTrackView: UIViewRepresentable {
    let track: LKRTCVideoTrack
    var onVideoSize: (CGSize) -> Void
    var onFirstFrame: () -> Void

    func makeUIView(context: Context) -> SampleBufferVideoView {
        let view = SampleBufferVideoView()
        view.onVideoSize = onVideoSize
        view.onFirstFrame = onFirstFrame
        track.add(view)
        return view
    }

    func updateUIView(_ uiView: SampleBufferVideoView, context: Context) {
        uiView.onVideoSize = onVideoSize
        uiView.onFirstFrame = onFirstFrame
    }

    static func dismantleUIView(_ uiView: SampleBufferVideoView, coordinator: ()) {
        uiView.renderFrame(nil)
    }
}

private struct KeyboardInputField: UIViewRepresentable {
    let session: SessionModel
    var password: Bool
    var modifiers: UInt8
    var softwareKeyboard: Bool
    var onText: (String) -> Void
    var onPreview: (String?) -> Void
    var onKey: (KeyboardKey.Key, UInt8) -> Void
    var onHardwareModifiers: (UInt8) -> Void
    var onKeyboardHidden: () -> Void

    func makeUIView(context: Context) -> KeyboardCaptureField {
        let field = KeyboardCaptureField()
        field.delegate = context.coordinator
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.spellCheckingType = .no
        field.smartQuotesType = .no
        field.smartDashesType = .no
        field.smartInsertDeleteType = .no
        // 独自のキー列と重複する入力補助バーは、iPadでキーボードを閉じても空のまま残る。
        field.inputAssistantItem.leadingBarButtonGroups = []
        field.inputAssistantItem.trailingBarButtonGroups = []
        field.isSecureTextEntry = password && modifiers == 0
        field.keyboardType = modifiers == 0 ? .default : .asciiCapable
        field.softwareKeyboard = softwareKeyboard
        field.accessoryModifiers = modifiers
        field.onKey = onKey
        field.onHardwareModifiers = onHardwareModifiers
        field.addTarget(context.coordinator, action: #selector(Coordinator.changed(_:)), for: .editingChanged)
        context.coordinator.field = field
        context.coordinator.observeKeyboard()
        session.finishCompositionHandler = { [weak coordinator = context.coordinator] in coordinator?.commitComposition() }
        session.discardCompositionHandler = { [weak coordinator = context.coordinator] in coordinator?.discardComposition() }
        field.becomeFirstResponder()
        return field
    }

    func updateUIView(_ uiView: KeyboardCaptureField, context: Context) {
        context.coordinator.parent = self
        uiView.accessoryModifiers = modifiers
        uiView.onKey = onKey
        uiView.onHardwareModifiers = onHardwareModifiers
        var reload = false
        // 修飾キーを選んでいる間はショートカットとして扱うため、パスワード欄の入力方法にしない。
        if uiView.isSecureTextEntry != (password && modifiers == 0) {
            uiView.isSecureTextEntry = password && modifiers == 0
            reload = true
        }
        // 修飾キーを選んでいる間は、ショートカットに使う英数字を入力しやすいキーボードにする。
        let keyboardType: UIKeyboardType = modifiers == 0 ? .default : .asciiCapable
        if uiView.keyboardType != keyboardType {
            uiView.keyboardType = keyboardType
            reload = true
        }
        if uiView.softwareKeyboard != softwareKeyboard {
            uiView.softwareKeyboard = softwareKeyboard
            reload = true
        }
        if reload { uiView.reloadInputViews() }
        if !uiView.isFirstResponder { uiView.becomeFirstResponder() }
    }

    static func dismantleUIView(_ uiView: KeyboardCaptureField, coordinator: Coordinator) {
        coordinator.parent.session.finishCompositionHandler = nil
        coordinator.parent.session.discardCompositionHandler = nil
        uiView.stopRepeat()
    }

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    final class Coordinator: NSObject, UITextFieldDelegate {
        var parent: KeyboardInputField
        weak var field: KeyboardCaptureField?
        private var updating = false
        nonisolated(unsafe) private var observer: NSObjectProtocol?

        init(parent: KeyboardInputField) { self.parent = parent }

        deinit {
            if let observer { NotificationCenter.default.removeObserver(observer) }
        }

        func observeKeyboard() {
            observer = NotificationCenter.default.addObserver(forName: UIResponder.keyboardDidHideNotification, object: nil,
                                                              queue: .main) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self, self.field?.softwareKeyboard == true else { return }
                    self.parent.onKeyboardHidden()
                }
            }
        }

        @objc func changed(_ field: UITextField) {
            guard !updating else { return }
            if field.markedTextRange != nil {
                parent.onPreview(field.text)
            } else if let text = field.text, !text.isEmpty {
                updating = true
                field.text = ""
                updating = false
                if parent.modifiers == 0 {
                    parent.onText(text)
                } else {
                    sendShortcut(text)
                }
                parent.onPreview(nil)
            }
        }

        // クリックやキーの前に、変換中の文字を確定して送る。
        func commitComposition() {
            guard let field, field.markedTextRange != nil else {
                parent.onPreview(nil)
                return
            }
            let text = field.text ?? ""
            updating = true
            field.unmarkText()
            field.text = ""
            updating = false
            if !text.isEmpty { parent.onText(text) }
            parent.onPreview(nil)
        }

        func discardComposition() {
            guard let field else { return }
            updating = true
            field.text = ""
            updating = false
        }

        func textField(_ textField: UITextField, shouldChangeCharactersIn range: NSRange, replacementString string: String) -> Bool {
            if string == "\n" {
                if textField.markedTextRange == nil { parent.onKey(.enter, parent.modifiers) } else { parent.onText("\n") }
                return false
            }
            if parent.modifiers != 0, textField.markedTextRange == nil, !string.isEmpty {
                sendShortcut(string)
                return false
            }
            return true
        }

        // 一括確定や貼り付けを、複数のショートカットとして実行しない。
        private func sendShortcut(_ text: String) {
            guard text.count == 1, let character = text.first else { return }
            if character == "\t" {
                parent.onKey(.tab, parent.modifiers)
                return
            }
            guard let (key, shift) = SessionViewKey.chord(for: character) else { return }
            parent.onKey(key, parent.modifiers | (shift ? 8 : 0))
        }
    }
}

private final class KeyboardCaptureField: UITextField {
    var accessoryModifiers: UInt8 = 0
    var softwareKeyboard = false
    var onKey: ((KeyboardKey.Key, UInt8) -> Void)?
    var onHardwareModifiers: ((UInt8) -> Void)?
    private var hardwareModifiers: UInt8 = 0
    private let hiddenKeyboard = UIView(frame: .zero)
    private var repeating: (code: UIKeyboardHIDUsage, key: KeyboardKey.Key, modifiers: UInt8)?
    private var repeatTimer: Timer?

    override var inputView: UIView? {
        get { softwareKeyboard ? nil : hiddenKeyboard }
        set { super.inputView = newValue }
    }

    override var keyCommands: [UIKeyCommand]? {
        Self.shortcutCommands
    }

    override func deleteBackward() {
        if markedTextRange == nil {
            onKey?(.backspace, accessoryModifiers | hardwareModifiers)
        } else {
            super.deleteBackward()
        }
    }

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        updateHardwareModifiers(presses, down: true)
        // 変換中のキーは候補の選択や確定に使うため、IMEに渡す。
        if markedTextRange != nil {
            super.pressesBegan(presses, with: event)
            return
        }
        var handled = false
        for press in presses {
            guard let key = press.key else { continue }
            if Self.modifierBit(key.keyCode) != nil { continue }
            let bits = accessoryModifiers | hardwareModifiers | Self.bits(key.modifierFlags)
            if let mapped = HardwareKeyMapper.key(from: key, shortcut: bits & 0b0111 != 0 || accessoryModifiers != 0) {
                onKey?(mapped, bits)
                startRepeat(code: key.keyCode, key: mapped, modifiers: bits)
                handled = true
            }
        }
        if !handled { super.pressesBegan(presses, with: event) }
    }

    override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        updateHardwareModifiers(presses, down: false)
        endRepeat(presses)
        super.pressesEnded(presses, with: event)
    }

    override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        updateHardwareModifiers(presses, down: false)
        endRepeat(presses)
        super.pressesCancelled(presses, with: event)
    }

    override func resignFirstResponder() -> Bool {
        stopRepeat()
        if hardwareModifiers != 0 {
            hardwareModifiers = 0
            onHardwareModifiers?(0)
        }
        return super.resignFirstResponder()
    }

    // 押し続けたキーは、Macのキーリピートと同じように繰り返し送る。
    private func startRepeat(code: UIKeyboardHIDUsage, key: KeyboardKey.Key, modifiers: UInt8) {
        stopRepeat()
        repeating = (code, key, modifiers)
        repeatTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: false) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.repeatTimer = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak self] _ in
                    MainActor.assumeIsolated {
                        guard let self, let repeating = self.repeating else { return }
                        self.onKey?(repeating.key, repeating.modifiers)
                    }
                }
            }
        }
    }

    private func endRepeat(_ presses: Set<UIPress>) {
        if let repeating, presses.contains(where: { $0.key?.keyCode == repeating.code }) { stopRepeat() }
    }

    func stopRepeat() {
        repeatTimer?.invalidate()
        repeatTimer = nil
        repeating = nil
    }

    @objc private func handleShortcut(_ command: UIKeyCommand) {
        // 変換中のキーは候補の選択や確定に使うため、Macへ送らない。
        guard markedTextRange == nil, let input = command.input else { return }
        let bits = accessoryModifiers | hardwareModifiers | Self.bits(command.modifierFlags)
        if let key = HardwareKeyMapper.key(forCommand: input) {
            onKey?(key, bits)
        }
    }

    private func updateHardwareModifiers(_ presses: Set<UIPress>, down: Bool) {
        for press in presses {
            guard let key = press.key, let bit = Self.modifierBit(key.keyCode) else { continue }
            if down { hardwareModifiers |= bit } else { hardwareModifiers &= ~bit }
        }
        onHardwareModifiers?(hardwareModifiers)
    }

    private static func modifierBit(_ code: UIKeyboardHIDUsage) -> UInt8? {
        switch code {
        case .keyboardLeftGUI, .keyboardRightGUI: 1
        case .keyboardLeftAlt, .keyboardRightAlt: 2
        case .keyboardLeftControl, .keyboardRightControl: 4
        case .keyboardLeftShift, .keyboardRightShift: 8
        default: nil
        }
    }

    private static func bits(_ flags: UIKeyModifierFlags) -> UInt8 {
        var bits: UInt8 = 0
        if flags.contains(.command) { bits |= 1 }
        if flags.contains(.alternate) { bits |= 2 }
        if flags.contains(.control) { bits |= 4 }
        if flags.contains(.shift) { bits |= 8 }
        return bits
    }

    private static let shortcutCommands: [UIKeyCommand] = {
        let inputs = Array("abcdefghijklmnopqrstuvwxyz0123456789-=[]\\;',.`/").map(String.init) + [
            " ", "\t", "\r", UIKeyCommand.inputEscape, UIKeyCommand.inputLeftArrow, UIKeyCommand.inputRightArrow,
            UIKeyCommand.inputUpArrow, UIKeyCommand.inputDownArrow, UIKeyCommand.inputHome, UIKeyCommand.inputEnd,
            UIKeyCommand.inputPageUp, UIKeyCommand.inputPageDown
        ]
        let flags: [UIKeyModifierFlags] = [
            .command, .alternate, .control, [.command, .shift], [.alternate, .shift], [.control, .shift],
            [.command, .alternate], [.command, .control], [.alternate, .control],
            [.command, .alternate, .shift], [.command, .control, .shift], [.alternate, .control, .shift],
            [.command, .alternate, .control], [.command, .alternate, .control, .shift]
        ]
        return inputs.flatMap { input in
            flags.map { flag in
                let command = UIKeyCommand(input: input, modifierFlags: flag, action: #selector(handleShortcut(_:)))
                command.wantsPriorityOverSystemBehavior = true
                return command
            }
        }
    }()
}

@MainActor
enum HardwareKeyMapper {
    static func key(from key: UIKey, shortcut: Bool) -> KeyboardKey.Key? {
        switch key.keyCode {
        case .keyboardEscape: return .escape
        case .keyboardTab: return .tab
        case .keyboardReturnOrEnter: return .enter
        case .keypadEnter: return .keypadenter
        case .keyboardDeleteOrBackspace: return .backspace
        case .keyboardDeleteForward: return .delete
        case .keyboardLeftArrow: return .left
        case .keyboardRightArrow: return .right
        case .keyboardUpArrow: return .up
        case .keyboardDownArrow: return .down
        case .keyboardHome: return .home
        case .keyboardEnd: return .end
        case .keyboardPageUp: return .pageup
        case .keyboardPageDown: return .pagedown
        case .keyboardF1: return .f1
        case .keyboardF2: return .f2
        case .keyboardF3: return .f3
        case .keyboardF4: return .f4
        case .keyboardF5: return .f5
        case .keyboardF6: return .f6
        case .keyboardF7: return .f7
        case .keyboardF8: return .f8
        case .keyboardF9: return .f9
        case .keyboardF10: return .f10
        case .keyboardF11: return .f11
        case .keyboardF12: return .f12
        default:
            guard shortcut else { return nil }
            // 入力ソースに関係なく、キーの位置で英字配列のキーとして送る。
            return positionalKey(key.keyCode) ?? SessionViewKey.key(for: key.charactersIgnoringModifiers)
        }
    }

    private static func positionalKey(_ code: UIKeyboardHIDUsage) -> KeyboardKey.Key? {
        let raw = code.rawValue
        let letterA = UIKeyboardHIDUsage.keyboardA.rawValue
        if (letterA...UIKeyboardHIDUsage.keyboardZ.rawValue).contains(raw),
           let scalar = UnicodeScalar(UInt32(97 + raw - letterA)) {
            return KeyboardKey.Key(rawValue: String(Character(scalar)))
        }
        if (UIKeyboardHIDUsage.keyboard1.rawValue...UIKeyboardHIDUsage.keyboard9.rawValue).contains(raw) {
            return KeyboardKey.Key(rawValue: "digit\(raw - UIKeyboardHIDUsage.keyboard1.rawValue + 1)")
        }
        switch code {
        case .keyboard0: return .digit0
        case .keyboardSpacebar: return .space
        case .keyboardHyphen: return .minus
        case .keyboardEqualSign: return .equal
        case .keyboardOpenBracket: return .leftbracket
        case .keyboardCloseBracket: return .rightbracket
        case .keyboardBackslash: return .backslash
        case .keyboardSemicolon: return .semicolon
        case .keyboardQuote: return .apostrophe
        case .keyboardGraveAccentAndTilde: return .grave
        case .keyboardComma: return .comma
        case .keyboardPeriod: return .period
        case .keyboardSlash: return .slash
        default: return nil
        }
    }

    static func key(forCommand input: String) -> KeyboardKey.Key? {
        switch input {
        case "\t": return .tab
        case "\r": return .enter
        case UIKeyCommand.inputEscape: return .escape
        case UIKeyCommand.inputLeftArrow: return .left
        case UIKeyCommand.inputRightArrow: return .right
        case UIKeyCommand.inputUpArrow: return .up
        case UIKeyCommand.inputDownArrow: return .down
        case UIKeyCommand.inputHome: return .home
        case UIKeyCommand.inputEnd: return .end
        case UIKeyCommand.inputPageUp: return .pageup
        case UIKeyCommand.inputPageDown: return .pagedown
        default: return SessionViewKey.key(for: input)
        }
    }
}

private enum SessionViewKey {
    // 英字配列でShiftを押して入力する記号は、元のキーとShiftの組み合わせとして送る。
    static func chord(for character: Character) -> (KeyboardKey.Key, Bool)? {
        let shifted: [Character: Character] = [
            "!": "1", "@": "2", "#": "3", "$": "4", "%": "5", "^": "6", "&": "7", "*": "8", "(": "9", ")": "0",
            "_": "-", "+": "=", "{": "[", "}": "]", "|": "\\", ":": ";", "\"": "'", "<": ",", ">": ".", "?": "/", "~": "`"
        ]
        if let base = shifted[character], let key = key(for: String(base)) { return (key, true) }
        if character.isUppercase, let key = key(for: String(character)) { return (key, true) }
        return key(for: String(character)).map { ($0, false) }
    }

    static func key(for text: String) -> KeyboardKey.Key? {
        guard let character = text.lowercased().first else { return nil }
        if character.isLetter { return KeyboardKey.Key(rawValue: String(character)) }
        if character.isNumber { return KeyboardKey.Key(rawValue: "digit\(character)") }
        switch character {
        case " ": return .space
        case "-": return .minus
        case "=": return .equal
        case "[": return .leftbracket
        case "]": return .rightbracket
        case "\\": return .backslash
        case ";": return .semicolon
        case "'": return .apostrophe
        case "`": return .grave
        case ",": return .comma
        case ".": return .period
        case "/": return .slash
        default: return nil
        }
    }
}
